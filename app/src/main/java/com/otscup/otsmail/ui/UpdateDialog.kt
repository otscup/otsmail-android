package com.otscup.otsmail.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.otscup.otsmail.BuildConfig
import com.otscup.otsmail.data.UpdateChecker
import com.otscup.otsmail.data.UpdateDownloader
import com.otscup.otsmail.data.UpdateException
import com.otscup.otsmail.data.UpdateNotifications
import com.otscup.otsmail.data.UpdateRelease
import com.otscup.otsmail.data.UpdateStore
import com.otscup.otsmail.data.updateErrorText
import com.otscup.otsmail.ui.theme.OT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * 应用内更新状态：进程级，设置页入口和启动一次性提示共用。
 * 不做后台静默下载——只有用户点「下载并安装」才会请求 APK。
 */
object UpdateUi {
    /** 自动检查节流由 [UpdateChecker] 负责，这里只管「同一版本只自动提醒一次」。 */
    var visible by mutableStateOf(false)
    var checking by mutableStateOf(false)
    var release by mutableStateOf<UpdateRelease?>(null)
    var latest by mutableStateOf(false)
    var downloading by mutableStateOf(false)
    var progress by mutableStateOf(0f)
    var downloadedFile by mutableStateOf<File?>(null)
    var error by mutableStateOf("")
    var needsPermission by mutableStateOf(false)
    /** 应用是否在前台：后台下载完成时用系统通知提示安装，前台直接回到弹窗 */
    var appVisible by mutableStateOf(false)

    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 冷启动静默检查：只在「有新版本 + 没跳过 + 这个版本没提醒过」时弹出一次。 */
    fun autoCheck(context: Context) {
        if (BuildConfig.DEMO) return
        scope.launch {
            val result = runCatching { UpdateChecker.check(context, manual = false) }.getOrElse { return@launch }
            if (result !is UpdateChecker.Result.Found) return@launch
            val r = result.release
            if (r.versionCode == UpdateStore.skippedCode(context)) return@launch
            if (r.versionCode == UpdateStore.promptedCode(context)) return@launch
            UpdateStore.markPrompted(context, r.versionCode)
            release = r
            latest = false
            error = ""
            visible = true
        }
    }

    /** 设置页手动入口：总是打开对话框并在节流允许时重新检查。 */
    fun open(context: Context) {
        visible = true
        latest = false
        error = ""
        needsPermission = false
        if (!downloading && downloadedFile == null) check(context, manual = true)
    }

    fun check(context: Context, manual: Boolean) {
        if (checking || downloading) return
        checking = true
        error = ""
        latest = false
        scope.launch {
            try {
                when (val result = UpdateChecker.check(context, manual)) {
                    is UpdateChecker.Result.Found -> {
                        release = result.release
                        downloadedFile = null
                        needsPermission = false
                    }

                    is UpdateChecker.Result.Latest -> {
                        release = null
                        latest = true
                    }

                    UpdateChecker.Result.Throttled -> {
                        if (manual) error = "刚刚检查过，请稍后再试"
                    }
                }
            } catch (e: Throwable) {
                error = updateErrorText(e, "检查更新失败，请稍后重试")
            } finally {
                checking = false
            }
        }
    }

    fun startDownload(context: Context) {
        val r = release ?: return
        if (downloading) return
        downloading = true
        error = ""
        needsPermission = false
        progress = 0f
        job = scope.launch {
            try {
                downloadedFile = UpdateDownloader.download(context, r) { done, total ->
                    if (total > 0) {
                        val p = (done.toFloat() / total).coerceIn(0f, 1f)
                        // 进度按 1% 粒度更新，避免每 64KB 触发一次重组
                        if ((p * 100).toInt() != (progress * 100).toInt()) progress = p
                    }
                }
                progress = 1f
                // 用户在下载期间关掉弹窗/切到后台也继续下；完成时回到前台自动弹安装确认，
                // 不在前台则发一条系统通知，避免「下完了却没人知道」。
                if (!appVisible) UpdateNotifications.notifyReady(context, r)
                visible = true
            } catch (e: CancellationException) {
                progress = 0f
                error = ""
                throw e
            } catch (e: Throwable) {
                progress = 0f
                error = updateErrorText(e, "下载失败，请重试")
            } finally {
                downloading = false
            }
        }
    }

    fun cancelDownload() {
        job?.cancel()
        job = null
        downloading = false
        progress = 0f
    }

    fun install(context: Context) {
        val file = downloadedFile ?: return
        error = ""
        UpdateNotifications.cancel(context)
        try {
            UpdateDownloader.install(context, file)
        } catch (e: UpdateException) {
            error = e.message.orEmpty()
            if (e.kind == UpdateException.Kind.INSTALL && !UpdateDownloader.canInstallPackages(context)) {
                needsPermission = true
            }
        } catch (e: Throwable) {
            error = updateErrorText(e, "无法调起系统安装器")
        }
    }

    fun openInstallSettings(context: Context) {
        UpdateDownloader.openInstallPermissionSettings(context)
    }

    fun skip(context: Context) {
        release?.let { UpdateStore.skip(context, it.versionCode) }
        dismiss()
    }

    fun dismiss() {
        // 只关界面，不取消下载：下载继续在后台跑，完成后自动回到弹窗/发通知提示安装。
        // 用户想真正中止下载时点弹窗里的「取消下载」。
        visible = false
    }
}

/**
 * 更新对话框：检查 / 版本说明 / 下载进度 / 取消 / 重试 / 安装。
 * 只在用户点击后下载；下载与校验失败都给可读原因，不静默降级。
 */
@Composable
fun UpdateDialog() {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> UpdateUi.appVisible = true
                Lifecycle.Event.ON_STOP -> UpdateUi.appVisible = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (!UpdateUi.visible) return
    val context = LocalContext.current
    val c = OT.colors
    val t = OT.type
    val release = UpdateUi.release

    AlertDialog(
        onDismissRequest = { UpdateUi.dismiss() },
        title = {
            Text(
                if (release != null && UpdateUi.downloadedFile == null && !UpdateUi.latest) {
                    "发现新版本 v${release.versionName}"
                } else {
                    "检查更新"
                },
                style = t.title3.copy(fontWeight = FontWeight.SemiBold),
                color = c.label,
            )
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                when {
                    UpdateUi.checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.blue)
                        Spacer(Modifier.width(10.dp))
                        Text("正在检查更新…", style = t.subhead, color = c.label2)
                    }

                    UpdateUi.downloading -> {
                        val pct = (UpdateUi.progress * 100).toInt()
                        Text(
                            "正在下载${release?.let { " v${it.versionName}" } ?: ""} · $pct%",
                            style = t.subhead,
                            color = c.label,
                        )
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { UpdateUi.progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = c.blue,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "关闭弹窗或在后台时下载会继续，完成后会提示安装。",
                            style = t.footnote,
                            color = c.label2,
                        )
                    }

                    UpdateUi.downloadedFile != null -> {
                        Text("下载完成，签名与版本号校验通过。", style = t.subhead, color = c.label)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "点击「安装」交给系统安装器；系统仍会弹出安装确认，不会静默安装。",
                            style = t.footnote,
                            color = c.label2,
                        )
                    }

                    release != null -> {
                        Text(
                            "当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）" +
                                " · 新版本 ${release.versionName}（${release.versionCode}）",
                            style = t.footnote,
                            color = c.label2,
                        )
                        if (release.size > 0) {
                            Spacer(Modifier.height(2.dp))
                            Text("安装包 ${formatSize(release.size)}", style = t.footnote, color = c.label2)
                        }
                        if (release.notes.isNotBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Text(release.notes, style = t.footnote, color = c.label)
                            }
                        }
                    }

                    UpdateUi.latest -> Text(
                        "已是最新版本 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                        style = t.subhead,
                        color = c.label,
                    )

                    else -> Text("检查更新会读取正式 Release 的版本信息。", style = t.footnote, color = c.label2)
                }

                if (UpdateUi.needsPermission) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "系统未允许本应用安装应用。请先到设置里允许「安装未知应用」，再返回点「安装」。",
                        style = t.footnote,
                        color = c.red,
                    )
                }
                if (UpdateUi.error.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(UpdateUi.error, style = t.footnote, color = c.red)
                }
            }
        },
        confirmButton = {
            when {
                UpdateUi.needsPermission -> TextButton(onClick = { UpdateUi.openInstallSettings(context) }) {
                    Text("去设置", color = c.blue)
                }

                UpdateUi.downloading -> TextButton(onClick = { UpdateUi.cancelDownload() }) {
                    Text("取消下载", color = c.red)
                }

                UpdateUi.downloadedFile != null -> TextButton(onClick = { UpdateUi.install(context) }) {
                    Text("安装", color = c.blue)
                }

                release != null -> TextButton(onClick = { UpdateUi.startDownload(context) }) {
                    Text("下载并安装", color = c.blue)
                }

                else -> TextButton(onClick = { UpdateUi.dismiss() }) { Text("关闭", color = c.blue) }
            }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (release != null && UpdateUi.downloadedFile == null && !UpdateUi.downloading) {
                    TextButton(onClick = { UpdateUi.skip(context) }) { Text("跳过此版本", color = c.label2) }
                }
                TextButton(onClick = { UpdateUi.dismiss() }) { Text("稍后", color = c.label2) }
            }
        },
    )
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024f / 1024f)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024f)
    else -> "$bytes B"
}
