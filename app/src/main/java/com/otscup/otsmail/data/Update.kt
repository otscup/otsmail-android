package com.otscup.otsmail.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.otscup.otsmail.BuildConfig
import com.otscup.otsmail.MainActivity
import com.otscup.otsmail.push.PushNotifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 一次可用的更新候选。
 * 只来自「正式 Release + APK 资产」：仓库预发布/草稿/网页端 tag 都不算。
 */
data class UpdateRelease(
    val versionName: String,
    /** 由 tag 按仓库 versionCode 规则换算（major*10000+minor*100+patch） */
    val versionCode: Long,
    val apkUrl: String,
    val notes: String,
    /** GitHub asset.size；0 表示未知，跳过大小校验 */
    val size: Long,
    /** GitHub asset.digest（sha256:xxx）或服务端给出；null 表示拿不到，跳过哈希校验 */
    val sha256: String?,
    val releaseUrl: String,
)

/** 更新流程里的可读失败：界面直接展示 message。 */
class UpdateException(
    message: String,
    val kind: Kind = Kind.OTHER,
) : Exception(message) {
    enum class Kind { NETWORK, VERIFY, INSTALL, OTHER }
}

/**
 * 把底层异常换成界面上能直接展示的中文原因。
 * 网络类异常（断网、DNS 失败、超时）原始 message 是英文技术信息，不能直接给用户看。
 */
fun updateErrorText(e: Throwable, fallback: String): String = when (e) {
    is UpdateException -> e.message.orEmpty().ifEmpty { fallback }
    is java.io.IOException -> "网络连接失败，请检查网络后重试"
    else -> e.message.orEmpty().ifEmpty { fallback }
}

/**
 * 更新检查节流与用户选择（跳过某版本、是否已提示过）。
 * 独立 prefs，退出登录也不清（更新与账号无关）。
 */
object UpdateStore {
    private const val PREF = "ot_update"
    private const val KEY_CHECKED_AT = "checked_at"
    private const val KEY_SKIP_CODE = "skip_code"
    private const val KEY_PROMPTED_CODE = "prompted_code"

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun lastCheckedAt(context: Context): Long = prefs(context).getLong(KEY_CHECKED_AT, 0L)
    fun markChecked(context: Context) {
        prefs(context).edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
    }

    /** 用户点「跳过此版本」后，自动检查与入口都不再提醒这个 versionCode。 */
    fun skippedCode(context: Context): Long = prefs(context).getLong(KEY_SKIP_CODE, 0L)
    fun skip(context: Context, versionCode: Long) {
        prefs(context).edit().putLong(KEY_SKIP_CODE, versionCode).apply()
    }

    /** 一次性弹窗：同一版本只自动提醒一次，用户点「稍后」后不再打扰。 */
    fun promptedCode(context: Context): Long = prefs(context).getLong(KEY_PROMPTED_CODE, 0L)
    fun markPrompted(context: Context, versionCode: Long) {
        prefs(context).edit().putLong(KEY_PROMPTED_CODE, versionCode).apply()
    }
}

/**
 * 版本检查。
 * 来源顺序：
 * 1) 服务端 `/version/latest`（复用现有 update-service 的 GitHub 读取与缓存）——
 *    如果它直接给出 Android APK 资产就用它；否则只把 `latest` 当作「有没有新版本」的提示，
 *    能确认不比当前新就不再请求 GitHub。
 * 2) GitHub Releases API（正式 Release，tag 形如 v0.3.17，资产为 .apk）。
 *
 * 节流：自动检查每天最多一次（成功与失败都记检查时间）；手动检查不受间隔限制。
 * 比较一律用换算后的 versionCode，不比较 versionName 字符串。
 */
object UpdateChecker {
    private const val TAG = "Update"
    /** 自动检查每天最多一次；手动检查不受这个间隔限制。 */
    private const val AUTO_GAP_MS = 24L * 60 * 60 * 1000
    /**
     * 正式 Release 在 Android 仓库（otscup/otsmail-android，tag 形如 v0.3.17）；
     * otscup/otsmail 是网页/Worker 仓库，tag 是 web-v* / android-v*，没有 v* 正式 Release。
     * 之前误查网页仓库，导致回退链永远找不到 APK，最终报「获取版本信息失败」。
     */
    private const val GITHUB_API = "https://api.github.com/repos/otscup/otsmail-android/releases?per_page=30"

    sealed interface Result {
        data class Found(val release: UpdateRelease) : Result
        data class Latest(val versionName: String) : Result
        /** 距上次检查太近，直接返回，不打接口 */
        data object Throttled : Result
    }

    suspend fun check(context: Context, manual: Boolean): Result = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) return@withContext Result.Latest(BuildConfig.VERSION_NAME)
        if (!manual) {
            val since = System.currentTimeMillis() - UpdateStore.lastCheckedAt(context)
            if (since in 0 until AUTO_GAP_MS) return@withContext Result.Throttled
        }
        try {
            // 服务端提示：拿不到（未登录/服务器不可达）不影响回退 GitHub。
            // 注意 /version/latest 只跟踪网页端的 web-v* 版本，和 App 的 v* 不是同一套号，
            // 因此只认它直接下发的 Android 资产，不用 latest 字段比较版本。
            val serverHint = runCatching { Api.updateLatest() }.getOrNull()
            parseApkRelease(serverHint)?.let { return@withContext decide(it) }

            val release = fetchGithubRelease()
                ?: throw UpdateException("没有找到可用的 Android 安装包，请稍后重试", UpdateException.Kind.NETWORK)
            decide(release)
        } finally {
            // 成功或失败都记一次检查时间：自动检查最多每天一次，失败也不会每次启动都重试。
            UpdateStore.markChecked(context)
        }
    }

    private fun decide(release: UpdateRelease): Result =
        if (release.versionCode > BuildConfig.VERSION_CODE) {
            Result.Found(release)
        } else {
            Result.Latest(BuildConfig.VERSION_NAME)
        }

    /** 服务端如果以后直接下发 Android 资产，这里优先取；现在的 web 版字段会返回 null。 */
    private fun parseApkRelease(data: JSONObject?): UpdateRelease? {
        if (data == null) return null
        val nested = data.optJSONObject("android")
        val url = firstNonEmpty(
            data.optString("apk"),
            data.optString("apkUrl"),
            nested?.optString("apk"),
            nested?.optString("apkUrl"),
        )
        val code = data.optLong("versionCode", 0L).takeIf { it > 0 }
            ?: nested?.optLong("versionCode", 0L)?.takeIf { it > 0 }
            ?: return null
        if (!url.startsWith("https://")) return null
        val name = firstNonEmpty(data.optString("latest"), nested?.optString("version"), "")
        return UpdateRelease(
            versionName = name.ifEmpty { "新版本" },
            versionCode = code,
            apkUrl = url,
            notes = firstNonEmpty(data.optString("notes"), nested?.optString("notes"), ""),
            size = data.optLong("size", 0L).takeIf { it > 0 } ?: nested?.optLong("size", 0L) ?: 0L,
            sha256 = firstNonEmpty(
                data.optString("sha256"),
                nested?.optString("sha256"),
                "",
            ).ifEmpty { null },
            releaseUrl = firstNonEmpty(data.optString("url"), ""),
        )
    }

    private fun fetchGithubRelease(): UpdateRelease? =
        parseGithubReleases(httpGet(GITHUB_API, mapOf("Accept" to "application/vnd.github+json")))

    /**
     * 解析 GitHub Releases 列表，只认正式、非预发布、tag 形如 vX.Y.Z、且带 APK 资产的版本。
     * 单独拆出来便于用真实仓库返回结构（web-v* / android-v* / v* 混排）做单测。
     */
    internal fun parseGithubReleases(body: String): UpdateRelease? {
        val arr = JSONArray(body)
        var best: UpdateRelease? = null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optBoolean("draft") || item.optBoolean("prerelease")) continue
            val tag = item.optString("tag_name")
            val code = versionCodeOfTag(tag) ?: continue
            val asset = pickApkAsset(item.optJSONArray("assets")) ?: continue
            val url = asset.optString("browser_download_url")
            if (!url.startsWith("https://")) continue
            val candidate = UpdateRelease(
                versionName = tag.removePrefix("v"),
                versionCode = code,
                apkUrl = url,
                notes = item.optString("body").take(4000),
                size = asset.optLong("size", 0L),
                sha256 = asset.optString("digest").removePrefix("sha256:").ifEmpty { null },
                releaseUrl = item.optString("html_url"),
            )
            if (best == null || candidate.versionCode > best.versionCode) best = candidate
        }
        return best
    }

    /** 只看 APK 资产；同名多份时优先名字里带 release 的。 */
    private fun pickApkAsset(assets: JSONArray?): JSONObject? {
        if (assets == null) return null
        var fallback: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").lowercase()
            if (!name.endsWith(".apk")) continue
            if (name.contains("release")) return a
            if (fallback == null) fallback = a
        }
        return fallback
    }

    /** v0.3.17 → 317；不匹配正式 tag 返回 null（web-vX、dev 后缀都不认）。 */
    fun versionCodeOfTag(tag: String): Long? {
        val m = Regex("^v(\\d+)\\.(\\d+)\\.(\\d+)$").find(tag.trim()) ?: return null
        val (major, minor, patch) = m.destructured
        return major.toLong() * 10000 + minor.toLong() * 100 + patch.toLong()
    }

    private fun httpGet(url: String, headers: Map<String, String>): String {
        require(url.startsWith("https://")) { "只允许 https" }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "otsmail-android/${BuildConfig.VERSION_NAME}")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val reason = when (code) {
                    403, 429 -> "请求过于频繁，请稍后再试"
                    404 -> "未找到可用的发布版本"
                    else -> "版本服务暂时不可用（HTTP $code），请稍后重试"
                }
                throw UpdateException(reason, UpdateException.Kind.NETWORK)
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun firstNonEmpty(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }.orEmpty()
}

/**
 * 下载与校验。
 * - 只允许 https；
 * - 大小、sha256（有就校验）；
 * - 包名、versionCode 必须与 Release 一致；
 * - 签名证书集合必须与当前已安装应用完全一致，不一致直接拒绝安装。
 */
object UpdateDownloader {
    private const val TAG = "Update"
    private const val DIR = "updates"

    private fun dir(context: Context) = File(context.cacheDir, DIR).apply { mkdirs() }

    suspend fun download(
        context: Context,
        release: UpdateRelease,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (!release.apkUrl.startsWith("https://")) {
            throw UpdateException("下载地址不是 https，已拒绝", UpdateException.Kind.VERIFY)
        }
        val dir = dir(context)
        // 只保留一份待安装包，避免旧包占空间
        dir.listFiles()?.forEach { if (it.isFile && it.name != "update.apk") it.delete() }
        val tmp = File(dir, "update.apk.part")
        val target = File(dir, "update.apk")
        tmp.delete()
        target.delete()

        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "otsmail-android/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw UpdateException("下载失败 HTTP $code", UpdateException.Kind.NETWORK)
            // 跟随跳转后仍必须是 https
            if (!conn.url.toString().startsWith("https://")) {
                throw UpdateException("下载地址跳转到了非 https，已拒绝", UpdateException.Kind.VERIFY)
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.size
            var downloaded = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            verify(context, target, release)
            target
        } catch (e: Throwable) {
            // verify() 在 rename 之后才失败时，坏包已经叫 update.apk；两个都要清掉
            tmp.delete()
            target.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun verify(context: Context, file: File, release: UpdateRelease) {
        if (!file.exists() || file.length() <= 0) {
            throw UpdateException("安装包下载不完整", UpdateException.Kind.VERIFY)
        }
        if (release.size > 0 && file.length() != release.size) {
            throw UpdateException("安装包大小不一致（期望 ${release.size}，实际 ${file.length()}）", UpdateException.Kind.VERIFY)
        }
        release.sha256?.let { expected ->
            // 安装包可能有几十 MB：流式计算，不能整包读进内存（低端机直接 OOM）
            val actual = sha256(file)
            if (!actual.equals(expected.trim(), ignoreCase = true)) {
                throw UpdateException("安装包校验失败（sha256 不一致），已拒绝安装", UpdateException.Kind.VERIFY)
            }
        }
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw UpdateException("安装包无法解析，可能已损坏", UpdateException.Kind.VERIFY)
        if (archive.packageName != context.packageName) {
            throw UpdateException("安装包包名不一致，已拒绝安装", UpdateException.Kind.VERIFY)
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archive.versionCode.toLong()
        }
        if (archiveCode != release.versionCode) {
            throw UpdateException("安装包 versionCode 与版本信息不一致，已拒绝安装", UpdateException.Kind.VERIFY)
        }
        val mine = certDigests(context, archive = false, path = null, flags = flags)
        val theirs = certDigests(context, archive = true, path = file.absolutePath, flags = flags)
        if (mine.isEmpty() || theirs.isEmpty() || mine != theirs) {
            throw UpdateException("安装包签名与当前应用不一致，已拒绝安装", UpdateException.Kind.VERIFY)
        }
    }

    /** 已安装应用 / APK 文件的签名证书 SHA-256 集合（兼容 API 26-27 的旧接口）。 */
    private fun certDigests(
        context: Context,
        archive: Boolean,
        path: String?,
        flags: Int,
    ): Set<String> {
        val pm = context.packageManager
        val info = if (archive) {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path!!, flags)
        } else {
            pm.getPackageInfo(context.packageName, flags)
        } ?: return emptySet()
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: return emptySet()
        }
        return signatures.map { sha256(it.toByteArray()) }.toSet()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 流式 SHA-256：用于几十 MB 的安装包，避免整包读入内存。 */
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** 「安装未知应用」未开启时跳系统开关页；个别 ROM 没有该页面就退回应用详情。 */
    fun openInstallPermissionSettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val ok = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!ok) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    /** 交给系统安装器；不自动静默安装。 */
    fun install(context: Context, file: File) {
        if (!canInstallPackages(context)) {
            throw UpdateException(
                "系统未允许本应用安装应用，请先在设置里开启「安装未知应用」",
                UpdateException.Kind.INSTALL,
            )
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "没有可用的系统安装器", e)
            throw UpdateException("没有可用的系统安装器，请到文件管理器手动打开安装包", UpdateException.Kind.INSTALL)
        }
    }
}

/**
 * 后台下载完成的系统通知：只在应用不在前台时发，点通知回到应用继续安装。
 * 不新增 manifest 权限/声明，复用应用已有通知能力；用户没开通知权限时静默跳过。
 */
object UpdateNotifications {
    private const val TAG = "Update"
    private const val CHANNEL = "ot_update_ready"
    private const val NOTIFICATION_ID = 0x0751

    fun notifyReady(context: Context, release: UpdateRelease) {
        if (!PushNotifications.enabled(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "应用更新", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "更新包下载完成提醒"
                        setShowBadge(false)
                    },
                )
            }
            val pending = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("更新包已下载")
                .setContentText("v${release.versionName} 已就绪，点击安装")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "发送更新完成通知失败：${it.message}") }
    }

    fun cancel(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}
