package com.otscup.otsmail.ui

import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.otscup.otsmail.data.Api
import com.otscup.otsmail.data.AttachmentHttpError
import com.otscup.otsmail.data.AttachmentText
import com.otscup.otsmail.data.AttachmentTooLarge
import com.otscup.otsmail.data.AttachmentUnavailable
import com.otscup.otsmail.data.Attachments
import com.otscup.otsmail.data.ContentTooLargeException
import com.otscup.otsmail.data.friendlyError
import com.otscup.otsmail.data.readContentBytesCapped
import com.otscup.otsmail.ui.theme.OT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 手机端文件柜：邮件附件 + 单独上传合并列表，信息结构与网页端 views/files 对齐。
 * 操作全部收进行尾菜单：分享 / 下载 / 跳转原邮件 / 移除 / 删除并回收原文件。
 *
 * 加载态只显示轻量进度，不用灰色占位块；刷新期间保留旧列表，避免内容跳变。
 */
@Composable
fun FileCabinetScreen(
    onBack: () -> Unit,
    onOpenEmail: (Long) -> Unit,
    onToast: (String) -> Unit,
) {
    val c = OT.colors
    val t = OT.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<Api.CabinetFile>>(emptyList()) }
    var total by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(1) }
    var hasMore by remember { mutableStateOf(false) }
    var firstLoading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("") }
    var usage by remember { mutableStateOf<JSONObject?>(null) }

    var uploading by remember { mutableStateOf(false) }
    var uploadDone by remember { mutableIntStateOf(0) }
    var uploadTotal by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf(false) }

    var menuFor by remember { mutableStateOf<Api.CabinetFile?>(null) }
    var previewFor by remember { mutableStateOf<Api.CabinetFile?>(null) }
    var deleteFor by remember { mutableStateOf<Api.CabinetFile?>(null) }
    var deleteOriginal by remember { mutableStateOf(false) }
    var shareFor by remember { mutableStateOf<Api.CabinetFile?>(null) }

    val listState = rememberLazyListState()

    suspend fun load(reset: Boolean) {
        if (reset) {
            if (items.isEmpty()) firstLoading = true else refreshing = true
        } else {
            if (!hasMore || loadingMore) return
            loadingMore = true
        }
        val target = if (reset) 1 else page + 1
        try {
            val (list, count) = Api.fileList(page = target, source = source)
            items = if (reset) list else items + list
            total = count.toInt()
            page = target
            hasMore = items.size < total
            loadError = ""
        } catch (e: Throwable) {
            loadError = Api.actionError(e)
        } finally {
            firstLoading = false
            refreshing = false
            loadingMore = false
        }
    }

    suspend fun refreshUsage() {
        runCatching { Api.fileUsage() }.onSuccess { usage = it }
    }

    LaunchedEffect(source) {
        load(true)
        refreshUsage()
    }

    suspend fun uploadFiles(uris: List<Uri>) {
        if (uploading || uris.isEmpty()) return
        uploading = true
        uploadTotal = uris.size
        uploadDone = 0
        var ok = 0
        val failed = ArrayList<String>()
        try {
            for ((idx, uri) in uris.withIndex()) {
                uploadDone = idx + 1
                val name = readDisplayName(ctx, uri)
                try {
                    val payload = withContext(Dispatchers.IO) { readShareable(ctx, uri) }
                    if (payload.bytes.size > Api.MAX_FILE_UPLOAD_BYTES) {
                        failed.add("$name 超过 25MB")
                        continue
                    }
                    Api.uploadCabinetFile(
                        filename = payload.name,
                        contentType = payload.mime,
                        base64 = Base64.encodeToString(payload.bytes, Base64.NO_WRAP),
                    )
                    ok += 1
                } catch (e: Throwable) {
                    val reason = if (e is FileTooLargeException) e.message else readError(e)
                    failed.add("$name：$reason")
                }
            }
        } finally {
            uploading = false
            uploadTotal = 0
        }
        if (ok > 0) {
            onToast("已上传 $ok 个文件")
            load(true)
            refreshUsage()
        }
        if (failed.isNotEmpty()) {
            onToast("部分文件未上传：" + failed.joinToString("；").take(180))
        }
    }

    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch { uploadFiles(uris) }
    }

    var pendingDownload by remember { mutableStateOf<Api.CabinetFile?>(null) }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val item = pendingDownload
        pendingDownload = null
        if (item == null) return@rememberLauncherForActivityResult
        if (granted) startCabinetDownload(ctx, item, onToast)
        else onToast("没有存储权限，无法保存到下载目录")
    }

    fun beginDownload(item: Api.CabinetFile) {
        val needPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needPermission) {
            pendingDownload = item
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            startCabinetDownload(ctx, item, onToast)
        }
    }

    Column(
        Modifier.fillMaxSize().background(c.bgGrouped).statusBarsPadding().navigationBarsPadding(),
    ) {
        OTNavBar(title = "文件柜", onLeading = onBack) {
            if (refreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = c.label3,
                    strokeWidth = 2.dp,
                )
            } else {
                Text(
                    "刷新",
                    style = t.footnote,
                    color = c.blue,
                    modifier = Modifier.tapArea { scope.launch { load(true); refreshUsage() } }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                if (uploading) "上传中" else "上传",
                style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                color = if (uploading) c.label3 else c.blue,
                modifier = Modifier
                    .tapArea { if (!uploading) uploadPicker.launch(arrayOf("*/*")) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }

        // 来源筛选（与网页端 source 过滤同一口径）
        Row(
            Modifier.fillMaxWidth().padding(horizontal = OTSpace.s4, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("" to "全部", "email" to "邮件附件", "upload" to "单独上传").forEach { (key, label) ->
                FilterPill(text = label, selected = source == key) { source = key }
            }
            Spacer(Modifier.weight(1f))
            val u = usage
            if (u != null) {
                Text(
                    "${u.optInt("fileCount")} 个 · ${formatFileSize(u.optLong("totalBytes"))}",
                    style = t.caption1,
                    color = c.label2,
                )
            }
        }

        if (uploading && uploadTotal > 0) {
            Column(Modifier.fillMaxWidth().padding(horizontal = OTSpace.s4, vertical = 4.dp)) {
                Text("正在上传 $uploadDone/$uploadTotal…", style = t.caption1, color = c.label2)
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { uploadDone.toFloat() / uploadTotal.toFloat() },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = c.blue,
                    trackColor = c.bgInput,
                )
            }
        }

        if (firstLoading && items.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = c.label3, strokeWidth = 2.dp)
                    Spacer(Modifier.height(12.dp))
                    Text("正在加载文件柜…", style = t.footnote, color = c.label2)
                }
            }
            return@Column
        }

        if (items.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.padding(top = 100.dp, start = 32.dp, end = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.InsertDriveFile,
                        contentDescription = null,
                        tint = c.label4,
                        modifier = Modifier.size(56.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        if (loadError.isNotEmpty()) "加载失败" else "文件柜还是空的",
                        style = t.body.copy(fontWeight = FontWeight.SemiBold),
                        color = c.label,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (loadError.isNotEmpty()) loadError else "上传文件或从邮件同步附件后会出现在这里",
                        style = t.footnote,
                        color = c.label2,
                    )
                    if (loadError.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "重试",
                            style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                            color = c.blue,
                            modifier = Modifier.tapArea { scope.launch { load(true) } }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            return@Column
        }

        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (loadError.isNotEmpty()) {
                item {
                    Text(
                        loadError,
                        style = t.footnote,
                        color = c.red,
                        modifier = Modifier.padding(horizontal = OTSpace.s4, vertical = 8.dp),
                    )
                }
            }
            item {
                OTGroupHeader("共 $total 个文件")
            }
            item {
                OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                    items.forEachIndexed { i, item ->
                        if (i > 0) OTDivider(inset = 16)
                        CabinetRow(
                            item = item,
                            menuOpen = menuFor?.id == item.id,
                            onMenu = { menuFor = item },
                            onCloseMenu = { menuFor = null },
                            onPreview = {
                                menuFor = null
                                previewFor = item
                            },
                            onShare = {
                                menuFor = null
                                shareFor = item
                            },
                            onDownload = {
                                menuFor = null
                                beginDownload(item)
                            },
                            onOpenEmail = {
                                menuFor = null
                                if (item.emailId > 0) onOpenEmail(item.emailId) else onToast("该文件没有关联邮件")
                            },
                            onDelete = { withOriginal ->
                                menuFor = null
                                deleteOriginal = withOriginal
                                deleteFor = item
                            },
                        )
                    }
                }
            }
            item {
                if (hasMore) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (loadingMore) {
                            CircularProgressIndicator(color = c.label3, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        } else {
                            Text(
                                "加载更多",
                                style = t.footnote,
                                color = c.blue,
                                modifier = Modifier.tapArea { scope.launch { load(false) } }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    deleteFor?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!deleting) deleteFor = null },
            title = {
                Text(if (deleteOriginal) "删除并回收原文件？" else "从文件柜移除？")
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(item.filename, style = t.body, color = c.label, maxLines = 2)
                    Spacer(Modifier.height(10.dp))
                    OTSwitchRow(
                        title = "同时删除云端原文件（回收空间，不可恢复）",
                        checked = deleteOriginal,
                        onChange = { deleteOriginal = it },
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (!deleteOriginal) {
                            if (item.source == "email") {
                                "仅从文件柜移除，原邮件和附件都不受影响，之后再次同步附件时会重新出现。"
                            } else {
                                "仅从文件柜移除，云端文件保留。"
                            }
                        } else if (item.source == "email") {
                            "勾选后会删除云端原文件：该附件在原邮件中将无法打开或下载，已生成的分享链接也会立即失效。" +
                                "若同一文件被多封邮件或其他文件柜条目共用，系统会拒绝删除。"
                        } else {
                            "勾选后会删除云端原文件，文件不可恢复；已生成的分享链接也会立即失效。" +
                                "若同一内容仍被邮件附件引用，系统会拒绝删除。"
                        },
                        style = t.footnote,
                        color = c.label2,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        if (deleting) return@TextButton
                        deleting = true
                        val withOriginal = deleteOriginal
                        scope.launch {
                            try {
                                Api.deleteCabinetFile(item, withOriginal)
                                deleteFor = null
                                onToast("已删除")
                                load(true)
                                refreshUsage()
                            } catch (e: Throwable) {
                                onToast(Api.actionError(e))
                            } finally {
                                deleting = false
                            }
                        }
                    },
                ) { Text(if (deleting) "删除中…" else "确认删除", color = c.red) }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = { deleteFor = null }) { Text("取消") }
            },
        )
    }

    shareFor?.let { item ->
        CabinetShareDialog(
            item = item,
            onDismiss = { shareFor = null },
            onCreated = { scope.launch { load(true) } },
            onToast = onToast,
        )
    }

    previewFor?.let { item ->
        CabinetPreviewDialog(
            item = item,
            onDismiss = { previewFor = null },
            onDownload = { beginDownload(item) },
            onOpenExternal = { openCabinetExternally(ctx, item, onToast, scope) },
        )
    }
}

@Composable
private fun CabinetRow(
    item: Api.CabinetFile,
    menuOpen: Boolean,
    onMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    onPreview: () -> Unit,
    onShare: () -> Unit,
    onDownload: () -> Unit,
    onOpenEmail: () -> Unit,
    onDelete: (Boolean) -> Unit,
) {
    val c = OT.colors
    val t = OT.type
    Row(
        Modifier.fillMaxWidth().heightIn(min = 76.dp)
            // 整行（含文件名）点按即预览；行尾更多菜单是独立可点区域，不冲突
            .tapArea(onPreview)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(c.bgInput),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                typeIcon(item.type),
                contentDescription = null,
                tint = typeTint(item.type),
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.filename,
                    style = t.body,
                    color = c.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(if (item.activeShareCount > 0) c.green.copy(alpha = 0.14f) else c.bgPressed)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    Text(
                        if (item.activeShareCount > 0) "已分享" else "未分享",
                        style = t.caption2.copy(fontWeight = FontWeight.Medium),
                        color = if (item.activeShareCount > 0) c.green else c.label2,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                listOf(
                    formatFileSize(item.size),
                    TimeFmt.rowTime(item.createTime),
                    fileTypeLabel(item.type),
                ).filter { it.isNotEmpty() }.joinToString(" · "),
                style = t.caption1,
                color = c.label2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (item.source == "email") {
                    "邮件附件" + (item.subject.takeIf { it.isNotBlank() }?.let { " · 来自：$it" } ?: "")
                } else {
                    "单独上传"
                },
                style = t.caption1,
                color = c.label3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "查看 ${item.viewCount} · 下载 ${item.downloadCount}",
                style = t.caption1,
                color = c.label3,
                maxLines = 1,
            )
        }
        Box {
            Box(
                Modifier.size(40.dp).clip(CircleShape).tapArea(onMenu),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.MoreHoriz, contentDescription = "更多操作", tint = c.label2, modifier = Modifier.size(22.dp))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = onCloseMenu) {
                DropdownMenuItem(
                    text = { Text("创建分享") },
                    leadingIcon = { Icon(Icons.Outlined.Share, null, modifier = Modifier.size(20.dp)) },
                    onClick = onShare,
                )
                DropdownMenuItem(
                    text = { Text("下载") },
                    leadingIcon = { Icon(Icons.Outlined.Download, null, modifier = Modifier.size(20.dp)) },
                    onClick = onDownload,
                )
                if (item.source == "email") {
                    DropdownMenuItem(
                        text = { Text("跳转到对应邮件") },
                        leadingIcon = { Icon(Icons.Outlined.Email, null, modifier = Modifier.size(20.dp)) },
                        onClick = onOpenEmail,
                    )
                }
                DropdownMenuItem(
                    text = { Text("从文件柜移除") },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null, modifier = Modifier.size(20.dp)) },
                    onClick = { onDelete(false) },
                )
                DropdownMenuItem(
                    text = { Text("删除并回收原文件", color = c.red) },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = c.red, modifier = Modifier.size(20.dp)) },
                    onClick = { onDelete(true) },
                )
            }
        }
    }
}

/** 文件柜预览能力：图片/PDF 复用 Attachments，纯文本本地展示，其余格式降级为下载或外部应用打开。 */
private enum class CabinetPreviewKind { IMAGE, PDF, TEXT, UNSUPPORTED }

private fun cabinetPreviewKind(filename: String, mime: String): CabinetPreviewKind {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/", true) ||
            ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "jfif", "avif", "heic", "heif") ->
            CabinetPreviewKind.IMAGE
        mime.equals("application/pdf", true) || ext == "pdf" -> CabinetPreviewKind.PDF
        mime.startsWith("text/", true) ||
            ext in setOf(
                "txt", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yml", "yaml",
                "ini", "conf", "properties", "html", "htm", "css", "js", "ts", "kt", "java",
                "py", "sh", "bat", "sql",
            ) -> CabinetPreviewKind.TEXT
        else -> CabinetPreviewKind.UNSUPPORTED
    }
}

/**
 * 文件柜文件预览：全屏弹层，复用附件缓存与解码能力。
 *
 * 预览地址与下载同源（/file/list 返回的签名 url），不额外开服务端接口；
 * 加载态只在当前页面居中转圈，不铺灰色占位块，避免和已有列表叠出黑灰底。
 */
@Composable
private fun CabinetPreviewDialog(
    item: Api.CabinetFile,
    onDismiss: () -> Unit,
    onDownload: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val c = OT.colors
    val t = OT.type
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val maxPx = with(density) { maxOf(config.screenWidthDp, config.screenHeightDp).dp.roundToPx() }
    val url = remember(item.url) { Api.attachmentUrl(item.url) }
    val kind = remember(item.filename, item.mimeType) { cabinetPreviewKind(item.filename, item.mimeType) }
    // 超过附件预览上限（10MB）不再尝试下载解码，直接给下载入口，避免长时间等待后失败
    val tooLarge = item.size > Attachments.MAX_BYTES

    var retry by remember(item.url) { mutableIntStateOf(0) }
    var loading by remember(item.url) { mutableStateOf(true) }
    var error by remember(item.url) { mutableStateOf("") }
    var bitmap by remember(item.url) { mutableStateOf<Bitmap?>(null) }
    var text by remember(item.url) { mutableStateOf<AttachmentText?>(null) }

    LaunchedEffect(url, kind, tooLarge, retry) {
        bitmap = null
        text = null
        error = ""
        if (url.isEmpty()) {
            loading = false
            error = "附件地址不可用，请刷新文件柜后重试"
            return@LaunchedEffect
        }
        if (tooLarge || kind == CabinetPreviewKind.UNSUPPORTED) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        runCatching {
            when (kind) {
                CabinetPreviewKind.IMAGE -> {
                    val bmp = Attachments.image(context, url, maxPx)
                    if (bmp == null) error = "图片解码失败，请下载查看" else bitmap = bmp
                }
                CabinetPreviewKind.PDF -> {
                    val bmp = Attachments.pdfPage(context, url, maxPx)
                    if (bmp == null) error = "PDF 解析失败，请下载查看" else bitmap = bmp
                }
                CabinetPreviewKind.TEXT -> text = Attachments.text(context, url)
                CabinetPreviewKind.UNSUPPORTED -> Unit
            }
        }.onFailure { error = previewErrorText(it) }
        loading = false
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(c.bgGrouped).statusBarsPadding().navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "关闭",
                    style = t.body.copy(fontWeight = FontWeight.Medium),
                    color = c.blue,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).tapArea(onDismiss).padding(6.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    item.filename,
                    style = t.subhead,
                    color = c.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "下载",
                    style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                    color = c.blue,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).tapArea(onDownload).padding(6.dp),
                )
            }
            OTDivider()

            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val bmp = bitmap
                val txt = text
                when {
                    tooLarge -> PreviewFallback(
                        message = "文件较大（${formatFileSize(item.size)}），超过 10MB 在线预览上限",
                        hint = "请下载后查看",
                        onDownload = onDownload,
                        onOpenExternal = null,
                    )
                    kind == CabinetPreviewKind.UNSUPPORTED -> PreviewFallback(
                        message = "此格式暂不支持在应用内预览",
                        hint = "可下载保存，或用其他应用打开",
                        onDownload = onDownload,
                        onOpenExternal = onOpenExternal,
                    )
                    loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = c.label3, strokeWidth = 2.dp)
                        Spacer(Modifier.height(12.dp))
                        Text("正在加载预览…", style = t.footnote, color = c.label2)
                    }
                    error.isNotEmpty() -> Column(
                        Modifier.padding(horizontal = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(error, style = t.body, color = c.red, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PreviewActionButton("重试", primary = false) { retry++ }
                            PreviewActionButton("下载", primary = true, onClick = onDownload)
                        }
                    }
                    bmp != null -> Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.filename,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                    txt != null -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                txt.text.ifEmpty { "（空文件）" },
                                style = t.footnote.copy(fontFamily = FontFamily.Monospace),
                                color = c.label,
                            )
                        }
                        if (txt.truncated) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "文件较大，仅显示前 512KB，完整内容请下载查看",
                                style = t.caption1,
                                color = c.label2,
                            )
                        }
                    }
                    else -> Text("暂无可预览内容，请下载查看", style = t.footnote, color = c.label2)
                }
            }

            if (kind == CabinetPreviewKind.PDF && bitmap != null) {
                Text(
                    "仅预览首页，完整内容请下载查看",
                    style = t.caption1,
                    color = c.label2,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** 无法内联预览时的降级提示：明确原因 + 下载 / 用其他应用打开。 */
@Composable
private fun PreviewFallback(
    message: String,
    hint: String,
    onDownload: () -> Unit,
    onOpenExternal: (() -> Unit)?,
) {
    val c = OT.colors
    val t = OT.type
    Column(Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(
            Icons.AutoMirrored.Outlined.InsertDriveFile,
            contentDescription = null,
            tint = c.label4,
            modifier = Modifier.size(52.dp),
        )
        Spacer(Modifier.height(14.dp))
        Text(message, style = t.body.copy(fontWeight = FontWeight.SemiBold), color = c.label, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(hint, style = t.footnote, color = c.label2, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PreviewActionButton("下载", primary = true, onClick = onDownload)
            if (onOpenExternal != null) {
                PreviewActionButton("用其他应用打开", primary = false, onClick = onOpenExternal)
            }
        }
    }
}

@Composable
private fun PreviewActionButton(text: String, primary: Boolean, onClick: () -> Unit) {
    val c = OT.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (primary) c.blue else c.bgCard)
            .tapArea(onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text,
            style = OT.type.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = if (primary) Color.White else c.label,
        )
    }
}

/** 预览失败文案：登录失效、签名过期、超限、地址缺失都要说清楚，不能只留「预览失败」。 */
private fun previewErrorText(e: Throwable): String = when (e) {
    is AttachmentTooLarge -> "文件超过 10MB，请下载查看"
    is AttachmentUnavailable -> "附件地址不可用，请刷新文件柜后重试"
    is AttachmentHttpError ->
        if (e.code == 401) "登录已失效，请重新登录后重试" else "文件链接已过期，请刷新文件柜后重试"
    else -> "预览失败：${e.message ?: "网络异常，请稍后重试"}"
}

/** 下载到 cache/preview 后交给系统「用其他应用打开」，整个过程失败都给明确提示。 */
private fun openCabinetExternally(
    context: Context,
    item: Api.CabinetFile,
    onToast: (String) -> Unit,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val url = Api.attachmentUrl(item.url)
    if (url.isEmpty()) {
        onToast("附件地址不可用，请刷新文件柜后重试")
        return
    }
    if (item.size > Attachments.MAX_BYTES) {
        onToast("文件超过 10MB，请下载后打开")
        return
    }
    onToast("正在准备文件…")
    scope.launch {
        val msg = runCatching {
            val file = Attachments.exportForOpen(context, url, item.filename)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val mime = item.mimeType.ifBlank { guessMimeType(item.filename) }
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(Intent.createChooser(intent, "用其他应用打开").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ""
        }.getOrElse {
            if (it is ActivityNotFoundException) "没有可打开此文件的应用" else previewErrorText(it)
        }
        if (msg.isNotEmpty()) withContext(Dispatchers.Main) { onToast(msg) }
    }
}

private fun guessMimeType(filename: String): String {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

/** 分享创建弹窗：字段与服务端 share/create 对齐（有效期 / 链接或取件码 / 是否允许下载 / 访问密码）。 */
@Composable
private fun CabinetShareDialog(
    item: Api.CabinetFile,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
    onToast: (String) -> Unit,
) {
    val c = OT.colors
    val t = OT.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var expireDays by remember { mutableIntStateOf(7) }
    var mode by remember { mutableStateOf("link") }
    var allowDownload by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<JSONObject?>(null) }

    fun copyText(text: String, label: String) {
        if (text.isBlank()) return
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        onToast("已复制$label")
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (result == null) "创建分享" else "分享已创建") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(item.filename, style = t.body, color = c.label, maxLines = 2)
                Spacer(Modifier.height(12.dp))
                val r = result
                if (r == null) {
                    Text("有效期", style = t.footnote, color = c.label2)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1 to "1天", 7 to "7天", 30 to "30天", 0 to "永久").forEach { (days, label) ->
                            FilterPill(text = label, selected = expireDays == days) { expireDays = days }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text("分享方式", style = t.footnote, color = c.label2)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterPill(text = "链接", selected = mode == "link") { mode = "link" }
                        FilterPill(text = "取件码", selected = mode == "code") { mode = "code" }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (mode == "code") "生成 6 位取件码，对方在取件页输入后访问" else "拿到链接的人即可访问（可另设密码）",
                        style = t.caption1,
                        color = c.label3,
                    )
                    Spacer(Modifier.height(10.dp))
                    OTSwitchRow(
                        title = "允许下载",
                        subtitle = "关闭后对方只能在线查看",
                        checked = allowDownload,
                        onChange = { allowDownload = it },
                    )
                    OTFieldRow(
                        label = "访问密码（可选）",
                        value = password,
                        onValueChange = { password = it },
                        hint = "4-64 位，留空表示不需要密码",
                        secret = true,
                    )
                    if (error.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(error, style = t.footnote, color = c.red)
                    }
                } else {
                    val code = r.optString("code")
                    if (code.isNotEmpty()) {
                        Text("取件码", style = t.footnote, color = c.label2)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                code,
                                style = t.title2.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 4.sp),
                                color = c.blue,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "复制",
                                style = t.footnote,
                                color = c.blue,
                                modifier = Modifier.tapArea { copyText(code, "取件码") }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Text("分享链接", style = t.footnote, color = c.label2)
                    Text(
                        r.optString("url"),
                        style = t.subhead,
                        color = c.blue,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "复制",
                        style = t.footnote,
                        color = c.blue,
                        modifier = Modifier.tapArea { copyText(r.optString("url"), "链接") }
                            .padding(vertical = 6.dp, horizontal = 2.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    val expire = r.optString("expireTime")
                    Text(
                        listOf(
                            if (expire.isBlank()) "永久有效" else "到期：$expire",
                            if (r.optBoolean("allowDownload", true)) "允许下载" else "仅查看",
                            if (r.optBoolean("hasPassword")) "有访问密码" else "",
                            if (code.isNotEmpty()) "可在 ${Api.webOrigin()}/pick 输入取件码" else "",
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        style = t.caption1,
                        color = c.label2,
                    )
                }
            }
        },
        confirmButton = {
            if (result == null) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (password.isNotEmpty() && password.length !in 4..64) {
                            error = "访问密码长度需在 4-64 位之间"
                            return@TextButton
                        }
                        error = ""
                        busy = true
                        val kind = if (item.source == "email") 1 else 2
                        val attId = if (kind == 1) item.attId else 0
                        val fileId = if (kind == 2) item.fileId else 0
                        val emailId = if (kind == 1) item.emailId else 0
                        scope.launch {
                            try {
                                val res = Api.createShare(
                                    kind = kind,
                                    expireDays = expireDays,
                                    mode = mode,
                                    allowDownload = allowDownload,
                                    password = password,
                                    emailId = emailId,
                                    attId = attId,
                                    fileId = fileId,
                                )
                                result = res
                                onCreated()
                            } catch (e: Throwable) {
                                error = Api.actionError(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "创建中…" else "创建分享") }
            } else {
                TextButton(onClick = onDismiss) { Text("完成") }
            }
        },
        dismissButton = if (result == null) {
            { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } }
        } else {
            null
        },
    )
}

private data class ShareableBytes(val name: String, val mime: String, val bytes: ByteArray)

private class FileTooLargeException(override val message: String) : Exception(message)

/** 读取 content:// 文件；权限不足/文件不存在由调用方统一转成明确提示。 */
private fun readShareable(ctx: Context, uri: Uri): ShareableBytes {
    var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    var size = -1L
    ctx.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null, null, null,
    )?.use { cur ->
        if (cur.moveToFirst()) {
            val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni)
            val si = cur.getColumnIndex(OpenableColumns.SIZE)
            if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
        }
    }
    // 先看元数据里的体积；元数据不可信时靠读取上限兜底，避免整份读进内存
    if (size > Api.MAX_FILE_UPLOAD_BYTES) throw FileTooLargeException("超过 25MB")
    val bytes = try {
        readContentBytesCapped(ctx, uri, Api.MAX_FILE_UPLOAD_BYTES)
    } catch (e: ContentTooLargeException) {
        throw FileTooLargeException("超过 25MB")
    }
    val mime = ctx.contentResolver.getType(uri).orEmpty().ifEmpty { "application/octet-stream" }
    return ShareableBytes(name.ifBlank { "未命名文件" }, mime, bytes)
}

private fun readDisplayName(ctx: Context, uri: Uri): String = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
        if (cur.moveToFirst()) {
            val idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && !cur.isNull(idx)) cur.getString(idx) else null
        } else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }
    ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    ?: "未命名文件"

internal fun readError(e: Throwable): String = when (e) {
    is SecurityException -> "读取失败（权限不足）"
    is java.io.FileNotFoundException -> "文件已被移动或不可用"
    else -> Api.actionError(e)
}

/** Android 10 起公共下载目录由 DownloadManager 直接写入，不再需要存储权限。 */
private fun startCabinetDownload(ctx: Context, item: Api.CabinetFile, onToast: (String) -> Unit) {
    val url = Api.attachmentUrl(item.url)
    if (!url.startsWith("https://", ignoreCase = true)) {
        onToast("下载地址不可用，请刷新后重试")
        return
    }
    val safeName = item.filename
        .replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_")
        .take(120)
        .ifBlank { "otsmail-file" }
    try {
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(item.filename)
            .setDescription("来自 OtsMail 文件柜")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
            .setMimeType(item.mimeType.ifEmpty { "application/octet-stream" })
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        onToast("已开始下载：$safeName")
    } catch (e: Throwable) {
        onToast("下载失败：${e.message ?: friendlyError(e)}")
    }
}

@Composable
internal fun FilterPill(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = OT.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) c.blue else c.bgCard)
            .tapArea(onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            style = OT.type.caption1.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = if (selected) Color.White else c.label2,
        )
    }
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val kb = 1024.0
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / kb)
        bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (kb * 1024))
        else -> String.format("%.2f GB", bytes / (kb * 1024 * 1024))
    }
}

internal fun fileTypeLabel(type: String): String = when (type) {
    "image" -> "图片"
    "pdf" -> "PDF"
    "doc" -> "文档"
    "sheet" -> "表格"
    "slide" -> "演示文稿"
    "archive" -> "压缩包"
    else -> "文件"
}

/** 分享入口只有文件名与 MIME，按扩展名/MIME 归类到与服务端一致的类型。 */
internal fun fileTypeOf(name: String, mime: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/", true) ||
            ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "jfif", "avif", "heic") -> "image"
        mime.equals("application/pdf", true) || ext == "pdf" -> "pdf"
        ext in setOf("doc", "docx", "odt", "rtf", "txt", "md", "log") -> "doc"
        ext in setOf("xls", "xlsx", "ods", "csv") -> "sheet"
        ext in setOf("ppt", "pptx", "odp") -> "slide"
        ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz") -> "archive"
        else -> "other"
    }
}

internal fun typeIcon(type: String): ImageVector = when (type) {
    "image" -> Icons.Outlined.Image
    "pdf" -> Icons.Outlined.PictureAsPdf
    "doc" -> Icons.Outlined.Description
    "sheet" -> Icons.Outlined.TableChart
    "slide" -> Icons.Outlined.Slideshow
    "archive" -> Icons.Outlined.FolderZip
    else -> Icons.AutoMirrored.Outlined.InsertDriveFile
}

@Composable
internal fun typeTint(type: String): Color = when (type) {
    "image" -> OT.colors.green
    "pdf" -> OT.colors.red
    "doc" -> OT.colors.blue
    "sheet" -> OT.colors.green
    "slide" -> OT.colors.orange
    "archive" -> OT.colors.purple
    else -> OT.colors.gray
}
