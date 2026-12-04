package com.otscup.otsmail.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.otscup.otsmail.ui.MailSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 离线发件箱的一封邮件。
 *
 * 状态机：pending（待发送）→ sending（发送中）→ 成功删除 / failed（失败，可手动重试）。
 * 网络类失败保持 pending，交给 WorkManager 在网络恢复后自动重试；业务类失败直接 failed。
 * 附件不进状态索引：每个附件单独加密落文件，索引只存 [OutboxAttachment.file] 引用，
 * 避免大 base64 撑大每次状态读写。
 */
data class OutboxMail(
    val id: String,
    val accountId: Long,
    val extId: Long = 0L,
    val extAddress: String = "",
    val to: List<String>,
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val subject: String,
    val text: String,
    val html: String,
    val attachments: List<OutboxAttachment> = emptyList(),
    val draftId: String? = null,
    val status: String = STATUS_PENDING,
    val error: String = "",
    val attempts: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("accountId", accountId)
        .put("extId", extId)
        .put("extAddress", extAddress)
        .put("to", JSONArray(to))
        .put("cc", JSONArray(cc))
        .put("bcc", JSONArray(bcc))
        .put("subject", subject)
        .put("text", text)
        .put("html", html)
        .put("attachments", JSONArray().also { arr -> attachments.forEach { arr.put(it.toJson()) } })
        .put("draftId", draftId.orEmpty())
        .put("status", status)
        .put("error", error)
        .put("attempts", attempts)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_SENDING = "sending"
        const val STATUS_FAILED = "failed"

        private fun JSONArray?.strList(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

        fun fromJson(o: JSONObject): OutboxMail? {
            val id = o.optString("id").ifBlank { return null }
            val atts = o.optJSONArray("attachments")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let(OutboxAttachment::fromJson)
                }
            }.orEmpty()
            return OutboxMail(
                id = id,
                accountId = o.optLong("accountId"),
                extId = o.optLong("extId"),
                extAddress = o.optString("extAddress"),
                to = o.optJSONArray("to").strList(),
                cc = o.optJSONArray("cc").strList(),
                bcc = o.optJSONArray("bcc").strList(),
                subject = o.optString("subject"),
                text = o.optString("text"),
                html = o.optString("html"),
                attachments = atts,
                draftId = o.optString("draftId").ifBlank { null },
                status = o.optString("status").ifBlank { STATUS_PENDING },
                error = o.optString("error"),
                attempts = o.optInt("attempts"),
                createdAt = o.optLong("createdAt"),
                updatedAt = o.optLong("updatedAt"),
            )
        }
    }
}

data class OutboxAttachment(
    val file: String,
    val filename: String,
    val contentType: String,
    val size: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("file", file)
        .put("filename", filename)
        .put("contentType", contentType)
        .put("size", size)

    companion object {
        fun fromJson(o: JSONObject): OutboxAttachment? {
            val file = o.optString("file").ifBlank { return null }
            return OutboxAttachment(
                file = file,
                filename = o.optString("filename").ifBlank { "attachment" },
                contentType = o.optString("contentType").ifBlank { "application/octet-stream" },
                size = o.optLong("size"),
            )
        }
    }
}

/**
 * 附件取不回来（文件缺失/解密失败）时抛出，用来中断整封发送。
 * 不发「少几个附件」的降级邮件：用户无从得知内容缺了，风险比发送失败大。
 */
class OutboxAttachmentException(val filenames: List<String>) : Exception(
    "有 ${filenames.size} 个附件无法读取：${filenames.joinToString("、")}。为避免发出缺少附件的邮件，已停止发送；请重试或移除这些附件后重发",
)

/**
 * 发件箱存储：索引 AES-GCM 加密（与草稿/定时发送同一套 Keystore 模式，独立别名），
 * 附件逐条加密成独立文件；所有读写都在 IO 线程，UI 只经 [list]。
 */
object Outbox {
    private const val TAG = "Outbox"
    private const val FILE = "otsmail_outbox.bin"
    private const val ATT_DIR = "outbox_att"
    private const val MAGIC = "OTOB1"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEYSTORE = "AndroidKeyStore"

    /**
     * sending 状态超过这个时长视为「进程被杀/worker 被取消」留下的中断记录。
     * 正常发送（含大附件）远达不到这个时长；真正在发的条目还有 [activeSends] 兜底，
     * 不会被界面侧的恢复误伤。
     */
    private const val STALE_SENDING_MS = 10L * 60 * 1000

    private val lock = Any()

    /** 本进程内正在发送的条目：恢复逻辑跳过它们，避免把进行中的发送误判成中断。 */
    private val activeSends = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var cachedKey: SecretKey? = null

    /** 状态变更版本：界面靠它重读列表（worker 在后台改状态时也能刷新） */
    var rev by mutableIntStateOf(0)
        private set

    private fun changed() {
        rev++
    }

    private fun indexFile(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE)
    private fun attDir(ctx: Context): File = File(ctx.applicationContext.filesDir, ATT_DIR).apply { mkdirs() }
    private fun alias(ctx: Context): String = "${ctx.applicationContext.packageName}.outbox"

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 网络/服务器临时故障：保持 pending 交给 WorkManager 重试；其余归为业务失败。 */
    fun isRetryable(e: Throwable): Boolean = when (e) {
        is IOException, is SocketTimeoutException, is UnknownHostException, is ConnectException -> true
        is ApiException -> e.httpCode >= 500 || e.httpCode == 429 || e.httpCode == 408
        is ExtImapException -> e.kind == ExtProbeFailure.TIMEOUT ||
            e.kind == ExtProbeFailure.HOST_UNREACHABLE || e.kind == ExtProbeFailure.TLS_FAILED
        is ExtSmtpException -> e.kind == ExtProbeFailure.TIMEOUT ||
            e.kind == ExtProbeFailure.HOST_UNREACHABLE || e.kind == ExtProbeFailure.TLS_FAILED
        is javax.net.ssl.SSLException, is CertificateException -> true
        else -> false
    }

    fun list(context: Context): List<OutboxMail> = synchronized(lock) { read(context) }

    /**
     * 入队：把附件 base64 写成分文件密文，索引里只留引用。
     * 返回 false 表示附件落盘或索引写入失败，调用方必须提示，不能静默丢。
     */
    fun enqueue(context: Context, mail: OutboxMail, attachments: List<JSONObject>): Boolean =
        synchronized(lock) {
            val app = context.applicationContext
            val id = mail.id.ifBlank { UUID.randomUUID().toString() }
            val refs = ArrayList<OutboxAttachment>(attachments.size)
            try {
                attachments.forEachIndexed { i, o ->
                    val name = validateName(o.optString("filename").ifBlank { "attachment-$i" })
                    // 入队层是最后一道关：content 缺失/为空说明上游组装有问题，
                    // 不能把 0 字节附件当成正常附件存进来并发出去。
                    val content = o.optString("content")
                    require(content.isNotBlank()) { "附件内容为空：$name" }
                    val bytes = Base64.getDecoder().decode(content)
                    val fileName = "${id}_$i.bin"
                    val f = File(attDir(app), fileName)
                    f.writeBytes(encrypt(app, bytes))
                    refs.add(
                        OutboxAttachment(
                            file = fileName,
                            filename = name,
                            contentType = o.optString("contentType").ifBlank { "application/octet-stream" },
                            size = bytes.size.toLong(),
                        ),
                    )
                }
                val item = mail.copy(id = id, attachments = refs, updatedAt = System.currentTimeMillis())
                val next = read(app).filterNot { it.id == id } + item
                write(app, next)
                changed()
                true
            } catch (e: Throwable) {
                Log.w(TAG, "入队失败：${e.message}")
                refs.forEach { runCatching { File(attDir(app), it.file).delete() } }
                false
            }
        }

    fun retry(context: Context, id: String) {
        synchronized(lock) {
            val list = read(context)
            if (list.none { it.id == id && it.status == OutboxMail.STATUS_FAILED }) return
            write(
                context,
                list.map {
                    if (it.id == id) {
                        it.copy(status = OutboxMail.STATUS_PENDING, error = "", updatedAt = System.currentTimeMillis())
                    } else it
                },
            )
            changed()
        }
        OutboxScheduler.schedule(context)
    }

    fun retryAllFailed(context: Context) {
        synchronized(lock) {
            val list = read(context)
            if (list.none { it.status == OutboxMail.STATUS_FAILED }) return
            write(
                context,
                list.map {
                    if (it.status == OutboxMail.STATUS_FAILED) {
                        it.copy(status = OutboxMail.STATUS_PENDING, error = "", updatedAt = System.currentTimeMillis())
                    } else it
                },
            )
            changed()
        }
        OutboxScheduler.schedule(context)
    }

    /**
     * 删除条目。
     * sending 状态下发送已经可能在进行/已完成，直接删除会让用户误以为「已取消」，
     * 所以默认拒绝（返回 false），必须由界面二次确认后传 force=true。
     */
    fun remove(context: Context, id: String, force: Boolean = false): Boolean = synchronized(lock) {
        val list = read(context)
        val target = list.firstOrNull { it.id == id } ?: return true
        if (target.status == OutboxMail.STATUS_SENDING && !force) return false
        target.attachments.forEach { runCatching { File(attDir(context), it.file).delete() } }
        write(context, list.filterNot { it.id == id })
        changed()
        true
    }

    /** 发送成功：删除索引与附件文件（草稿由调用方删）。 */
    fun complete(context: Context, id: String) {
        remove(context, id, force = true)
    }

    fun markSending(context: Context, id: String): Boolean = synchronized(lock) {
        val list = read(context)
        val target = list.firstOrNull { it.id == id } ?: return false
        if (target.status != OutboxMail.STATUS_PENDING) return false
        write(
            context,
            list.map {
                if (it.id == id) it.copy(status = OutboxMail.STATUS_SENDING, error = "", updatedAt = System.currentTimeMillis()) else it
            },
        )
        changed()
        true
    }

    fun markPending(context: Context, id: String, error: String) {
        synchronized(lock) {
            val list = read(context)
            write(
                context,
                list.map {
                    if (it.id == id) {
                        it.copy(
                            status = OutboxMail.STATUS_PENDING,
                            error = error.take(300),
                            attempts = it.attempts + 1,
                            updatedAt = System.currentTimeMillis(),
                        )
                    } else it
                },
            )
            changed()
        }
    }

    fun markFailed(context: Context, id: String, error: String) {
        synchronized(lock) {
            val list = read(context)
            write(
                context,
                list.map {
                    if (it.id == id) {
                        it.copy(
                            status = OutboxMail.STATUS_FAILED,
                            error = error.take(300),
                            attempts = it.attempts + 1,
                            updatedAt = System.currentTimeMillis(),
                        )
                    } else it
                },
            )
            changed()
        }
    }

    /**
     * 恢复被中断的发送。
     * - 不再用「本进程只恢复一次」的标记：worker 被取消后条目会永远卡在 sending，
     *   重启进程也不会再处理。
     * - 改为按条目状态 + 时间判断：sending 且超过 [STALE_SENDING_MS] 才算中断，
     *   本进程正在发送的条目（[activeSends]）一律跳过。
     * - 转 failed 而不是 pending：无法确认中断前是否已经发出，交给用户确认后重试。
     */
    fun recoverInterrupted(context: Context) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val list = read(context)
            val stale = list.filter {
                it.status == OutboxMail.STATUS_SENDING &&
                    it.id !in activeSends &&
                    now - it.updatedAt >= STALE_SENDING_MS
            }
            if (stale.isEmpty()) return
            val staleIds = stale.map { it.id }.toSet()
            write(
                context,
                list.map {
                    if (it.id in staleIds) {
                        it.copy(
                            status = OutboxMail.STATUS_FAILED,
                            error = "上次发送被中断，请先到原邮箱确认是否已发出，再决定是否重试",
                            updatedAt = now,
                        )
                    } else it
                },
            )
            changed()
        }
    }

    /** 标记条目开始在本进程发送；配合 [recoverInterrupted] 防止误判进行中的发送。 */
    fun beginSending(id: String) {
        activeSends.add(id)
    }

    fun endSending(id: String) {
        activeSends.remove(id)
    }

    /**
     * 把附件引用还原成发送接口需要的 base64 JSON。
     * 任一附件文件缺失或解密失败都抛 [OutboxAttachmentException]，
     * 由调用方中断整封发送——不再静默跳过、降级成无附件发送。
     */
    fun attachmentObjects(context: Context, mail: OutboxMail): List<JSONObject> {
        if (mail.attachments.isEmpty()) return emptyList()
        val failed = ArrayList<String>()
        val out = ArrayList<JSONObject>(mail.attachments.size)
        mail.attachments.forEach { a ->
            val bytes = runCatching {
                val f = File(attDir(context), a.file)
                if (f.exists()) decrypt(context, f.readBytes()) else null
            }.getOrNull()
            if (bytes == null) {
                failed.add(a.filename)
                return@forEach
            }
            out.add(
                JSONObject()
                    .put("filename", a.filename)
                    .put("contentType", a.contentType)
                    .put("size", bytes.size)
                    .put("content", Base64.getEncoder().encodeToString(bytes)),
            )
        }
        if (failed.isNotEmpty()) throw OutboxAttachmentException(failed)
        return out
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            val app = context.applicationContext
            runCatching { indexFile(app).delete() }
            // 退出登录即上一个账号的数据整体清理：损坏副本也不留给下一个账号看到
            runCatching { File(app.filesDir, "$FILE.corrupt").delete() }
            runCatching { attDir(app).deleteRecursively() }
            changed()
        }
    }

    private fun validateName(name: String): String = name.replace(Regex("[/\\\\\\u0000]"), "_").take(180)

    private fun read(ctx: Context): List<OutboxMail> {
        val f = indexFile(ctx)
        if (!f.exists()) return emptyList()
        val raw = runCatching { f.readBytes() }.getOrElse {
            Log.w(TAG, "读取发件箱失败：${it.message}")
            return quarantine(ctx, f)
        }
        val plain = decrypt(ctx, raw) ?: return quarantine(ctx, f)
        val arr = runCatching { JSONArray(String(plain, Charsets.UTF_8)) }.getOrElse {
            Log.w(TAG, "解析发件箱索引失败：${it.message}")
            return quarantine(ctx, f)
        }
        return (0 until arr.length()).mapNotNull {
            OutboxMail.fromJson(arr.optJSONObject(it) ?: return@mapNotNull null)
        }
    }

    /**
     * 索引损坏/密钥对不上时把现场挪到 [FILE].corrupt 再返回空列表（与 Drafts 同一套模式）。
     * 不隔离的话，下一次 enqueue 会把索引整体覆盖成只含新邮件，之前排队的邮件永久消失。
     */
    private fun quarantine(ctx: Context, f: File): List<OutboxMail> {
        val bad = File(f.parentFile, "$FILE.corrupt")
        runCatching {
            if (bad.exists()) bad.delete()
            if (!f.renameTo(bad)) {
                f.copyTo(bad, overwrite = true)
                f.delete()
            }
        }.onFailure { Log.w(TAG, "隔离损坏的发件箱索引失败", it) }
        Log.w(TAG, "发件箱索引不可读，已保留副本 ${bad.name}")
        return emptyList()
    }

    /** 是否存在损坏备份；界面据此给出明确提示，而不是把发件箱显示成空的。 */
    fun corruptBackup(context: Context): File? =
        File(context.applicationContext.filesDir, "$FILE.corrupt").takeIf { it.exists() }

    private fun write(ctx: Context, list: List<OutboxMail>) {
        val payload = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
        val packed = encrypt(ctx, payload.toByteArray(Charsets.UTF_8))
        val f = indexFile(ctx)
        val tmp = File(f.parentFile, "$FILE.tmp")
        tmp.writeBytes(packed)
        if (!tmp.renameTo(f)) {
            f.writeBytes(packed)
            tmp.delete()
        }
    }

    @Synchronized
    private fun key(ctx: Context): SecretKey {
        cachedKey?.let { return it }
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(alias(ctx), null) as? KeyStore.SecretKeyEntry)?.secretKey?.let {
            cachedKey = it
            return it
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(alias(ctx), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return gen.generateKey().also { cachedKey = it }
    }

    private fun encrypt(ctx: Context, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(ctx))
        val body = cipher.doFinal(plain)
        return ByteArrayOutputStream().apply {
            write(MAGIC.toByteArray(Charsets.US_ASCII))
            write(cipher.iv)
            write(body)
        }.toByteArray()
    }

    private fun decrypt(ctx: Context, packed: ByteArray): ByteArray? {
        if (packed.size < MAGIC.length + IV_BYTES + 16) return null
        if (String(packed, 0, MAGIC.length, Charsets.US_ASCII) != MAGIC) return null
        return runCatching {
            val iv = packed.copyOfRange(MAGIC.length, MAGIC.length + IV_BYTES)
            val body = packed.copyOfRange(MAGIC.length + IV_BYTES, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(ctx), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(body)
        }.getOrNull()
    }
}

/** 发件箱发送：与写信页共用同一套 Api.send / ExtSend 分支。 */
object OutboxSender {
    suspend fun send(context: Context, mail: OutboxMail): Unit = withContext(Dispatchers.IO) {
        val attachments = Outbox.attachmentObjects(context, mail)
        if (mail.extId > 0) {
            ExtSend.send(
                context,
                extId = mail.extId,
                from = mail.extAddress,
                to = mail.to,
                cc = mail.cc,
                bcc = mail.bcc,
                subject = mail.subject,
                text = mail.text,
                html = mail.html,
                attachments = attachments,
            )
        } else {
            Api.send(
                mail.accountId,
                mail.to,
                mail.subject,
                mail.text,
                mail.html,
                attachments,
                cc = mail.cc,
                bcc = mail.bcc,
            )
        }
    }
}

object OutboxScheduler {
    private const val WORK = "otsmail-outbox-send"

    fun schedule(context: Context) {
        val app = context.applicationContext
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        runCatching {
            // KEEP 会直接丢弃「worker 正在跑时」新入队的请求，邮件会滞留到下次触发。
            // APPEND_OR_REPLACE 把新请求排在当前任务之后补跑一次，且不会取消正在发送的条目；
            // 同一条目不会重复发送：markSending 在锁内做 pending → sending 的原子切换。
            WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }

    fun cancel(context: Context) {
        runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK) }
    }
}

class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        runCatching { Session(app).apply() }
        MailCache.init(app)
        Outbox.recoverInterrupted(app)
        if (Api.token.isEmpty() || Api.base.isEmpty()) return Result.success()
        if (!Outbox.isNetworkAvailable(app)) return Result.retry()

        var retry = false
        // 发送过程中可能又有新邮件入队：每轮结束重读一次，直到没有 pending 为止，
        // 避免「本轮快照之后入队」的邮件只能等下一次外部触发。
        var round = 0
        while (round++ < 20 && !retry) {
            val pending = Outbox.list(app).filter { it.status == OutboxMail.STATUS_PENDING }
            if (pending.isEmpty()) break
            var progressed = false
            for (mail in pending) {
                if (!Outbox.markSending(app, mail.id)) continue
                progressed = true
                Outbox.beginSending(mail.id)
                try {
                    OutboxSender.send(app, mail)
                    Outbox.complete(app, mail.id)
                    mail.draftId?.let { id -> runCatching { Drafts.delete(app, id) } }
                    MailSync.changed()
                    if (mail.extId > 0) ExtSync.changed()
                } catch (e: CancellationException) {
                    // WorkManager 取消（约束丢失/系统回收）：保持 sending，之后按时间阈值恢复
                    throw e
                } catch (e: OutboxAttachmentException) {
                    // 附件取不回来：整封不发送，直接转失败并给出具体是哪些附件
                    Outbox.markFailed(app, mail.id, e.message.orEmpty())
                } catch (e: Throwable) {
                    val reason = friendlyError(e).ifEmpty { e.message.orEmpty().ifEmpty { "发送失败" } }
                    if (Outbox.isRetryable(e)) {
                        Outbox.markPending(app, mail.id, reason)
                        retry = true
                        // 网络类失败通常所有邮件都会失败：本轮到此为止，交给退避后的下一次
                        break
                    } else {
                        Outbox.markFailed(app, mail.id, reason)
                    }
                } finally {
                    Outbox.endSending(mail.id)
                }
            }
            // 一轮下来没有任何条目进入发送（都被并发改过状态）：退出，交给后续调度
            if (!progressed) break
        }
        return if (retry) Result.retry() else Result.success()
    }
}
