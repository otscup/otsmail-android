package com.otscup.otsmail.data

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat

/** 系统分享进来的内容：文字 + 一个或多个 content:// 文件。 */
data class SharedPayload(
    val text: String = "",
    val uris: List<String> = emptyList(),
    /** 与 [uris] 一一对应的 MIME；发送方没给时为空串。 */
    val mimeTypes: List<String> = emptyList(),
    /** 每次分享递增；内容完全相同的两次分享也要触发新的目标页。 */
    val postId: Long = 0L,
) {
    val isEmpty: Boolean get() = text.isBlank() && uris.isEmpty()
}

/**
 * 系统分享入口（ACTION_SEND / ACTION_SEND_MULTIPLE / ACTION_PROCESS_TEXT）的待处理内容。
 *
 * 与 [QrScanBus] 同一套思路：MainActivity 收到分享 Intent 后先放这里，OtsApp 再决定去向。
 * 未登录时内容停在 pending，登录成功后再进分享目标页，不丢用户分享过来的文字/图片。
 *
 * content:// 的读权限由系统随 Intent 授予本 Activity，生命周期内有效；这里只保存 URI 字符串，
 * 真正的读取（含权限不足）在分享目标页/写信页进行，失败必须显式提示。
 */
object ShareInbox {

    var pending by mutableStateOf<SharedPayload?>(null)
        private set

    private var seq = 0L

    fun post(payload: SharedPayload?) {
        if (payload == null || payload.isEmpty) return
        seq += 1
        pending = payload.copy(postId = seq)
    }

    fun clear() {
        pending = null
    }

    /** 从分享 Intent 提取内容；不认识的 Action 或空内容返回 null。 */
    fun from(intent: Intent?): SharedPayload? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
                val single = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                build(text, listOfNotNull(single), intent)
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
                val many = IntentCompat.getParcelableArrayListExtra(
                    intent, Intent.EXTRA_STREAM, Uri::class.java,
                ).orEmpty()
                build(text, many, intent)
            }

            // 划词菜单里的「分享到 OtsMail」：文字放在 EXTRA_PROCESS_TEXT
            Intent.ACTION_PROCESS_TEXT ->
                build(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty(), emptyList(), intent)

            else -> null
        }?.takeUnless { it.isEmpty }
    }

    private fun build(text: String, streams: List<Uri>, intent: Intent): SharedPayload {
        val uris = LinkedHashSet<Uri>()
        streams.forEach { uris.add(it) }
        // 部分 App 只往 ClipData 里放文件，EXTRA_STREAM 为空，两者都要读
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
        }
        val list = uris.toList()
        val clip = intent.clipData
        val types = list.map { uri ->
            var type = intent.type.orEmpty()
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    if (clip.getItemAt(i).uri == uri) {
                        // MIME 在 ClipDescription 上，ClipData.Item 本身不带类型
                        val mime = clip.description.getMimeType(i).orEmpty()
                        if (mime.isNotEmpty()) {
                            type = mime
                            break
                        }
                    }
                }
            }
            type
        }
        return SharedPayload(
            text = text.trim(),
            uris = list.map { it.toString() },
            mimeTypes = types,
        )
    }
}

/** 分享文件元信息（只做体积判断，不持有文件内容）。 */
data class ShareFileInfo(val uri: String, val name: String, val size: Long)

data class ShareMailPick(
    val accepted: List<ShareFileInfo>,
    val tooLarge: List<ShareFileInfo>,
    val overTotal: List<ShareFileInfo>,
    val overCount: List<ShareFileInfo>,
) {
    val rejected: List<ShareFileInfo> get() = tooLarge + overTotal + overCount
}

/**
 * 分享转写信时的体积/数量规则：与 ComposeScreen 现有附件限制保持一致
 * （最多 10 个、单文件 5MB、单封累计 10MB）。大小未知（<=0）的条目先放行，
 * 由写信页读取时再明确提示。
 */
object ShareLimits {
    const val MAIL_MAX_FILES: Int = 10
    const val MAIL_MAX_PER_FILE: Long = 5L * 1024L * 1024L
    const val MAIL_MAX_TOTAL: Long = 10L * 1024L * 1024L

    fun pickForMail(files: List<ShareFileInfo>): ShareMailPick {
        val accepted = ArrayList<ShareFileInfo>()
        val tooLarge = ArrayList<ShareFileInfo>()
        val overTotal = ArrayList<ShareFileInfo>()
        val overCount = ArrayList<ShareFileInfo>()
        var used = 0L
        for (f in files) {
            when {
                f.size > 0L && f.size > MAIL_MAX_PER_FILE -> tooLarge.add(f)
                accepted.size >= MAIL_MAX_FILES -> overCount.add(f)
                f.size > 0L && used + f.size > MAIL_MAX_TOTAL -> overTotal.add(f)
                else -> {
                    accepted.add(f)
                    if (f.size > 0L) used += f.size
                }
            }
        }
        return ShareMailPick(accepted, tooLarge, overTotal, overCount)
    }
}
