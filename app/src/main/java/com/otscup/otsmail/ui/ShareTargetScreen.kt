package com.otscup.otsmail.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.otscup.otsmail.data.Api
import com.otscup.otsmail.data.ApiException
import com.otscup.otsmail.data.ContentTooLargeException
import com.otscup.otsmail.data.ShareFileInfo
import com.otscup.otsmail.data.ShareLimits
import com.otscup.otsmail.data.SharedPayload
import com.otscup.otsmail.data.readContentBytesCapped
import com.otscup.otsmail.ui.theme.OT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class SharedEntry(
    val uri: String,
    val name: String,
    val size: Long,
    val mime: String,
)

private class ShareFileTooLargeException(override val message: String) : Exception(message)

/**
 * 系统分享目标页：先展示分享进来的文字/文件，再让用户选择
 * 「作为附件发送」（进写信页）或「存入文件柜」（走 /file/upload）。
 *
 * 所有失败路径都必须显式提示：登录失效、文件过大、content:// 读取权限不足、上传失败，
 * 都不能静默丢掉用户分享的内容。
 */
@Composable
fun ShareTargetScreen(
    payload: SharedPayload,
    onBack: () -> Unit,
    onSendMail: (text: String, uris: List<String>) -> Unit,
    onOpenFiles: () -> Unit,
    onLogin: () -> Unit,
    onToast: (String) -> Unit,
) {
    val c = OT.colors
    val t = OT.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var entries by remember(payload) { mutableStateOf<List<SharedEntry>>(emptyList()) }
    var resolving by remember(payload) { mutableStateOf(payload.uris.isNotEmpty()) }

    var uploading by remember { mutableStateOf(false) }
    var uploadDone by remember { mutableIntStateOf(0) }
    var uploadTotal by remember { mutableIntStateOf(0) }
    var successCount by remember { mutableIntStateOf(0) }
    var failures by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var failedEntries by remember { mutableStateOf<List<SharedEntry>>(emptyList()) }
    var needLogin by remember { mutableStateOf(false) }
    var confirmMail by remember { mutableStateOf(false) }

    LaunchedEffect(payload) {
        if (payload.uris.isEmpty()) {
            resolving = false
            return@LaunchedEffect
        }
        entries = withContext(Dispatchers.IO) {
            payload.uris.mapIndexed { i, raw ->
                resolveEntry(ctx, raw, payload.mimeTypes.getOrNull(i).orEmpty())
            }
        }
        resolving = false
    }

    val pick = ShareLimits.pickForMail(entries.map { ShareFileInfo(it.uri, it.name, it.size) })
    val acceptedUris = pick.accepted.map { it.uri }
    val hasText = payload.text.isNotBlank()
    val canSend = !resolving && !uploading && (hasText || acceptedUris.isNotEmpty())
    val canStore = !resolving && !uploading && (hasText || entries.isNotEmpty())

    suspend fun upload(targets: List<SharedEntry>, textOnly: Boolean) {
        if (uploading) return
        uploading = true
        uploadDone = 0
        uploadTotal = if (textOnly) 1 else targets.size
        successCount = 0
        failures = emptyList()
        failedEntries = emptyList()
        needLogin = false
        var ok = 0
        val failed = ArrayList<Pair<String, String>>()
        val failedItems = ArrayList<SharedEntry>()
        try {
            if (textOnly) {
                val name = "分享文字-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"
                try {
                    Api.uploadCabinetFile(
                        filename = name,
                        contentType = "text/plain",
                        base64 = Base64.encodeToString(payload.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
                    )
                    ok = 1
                } catch (e: Throwable) {
                    failed.add(name to shareError(e))
                    if (e is ApiException && e.httpCode == 401) needLogin = true
                }
                uploadDone = 1
            } else {
                for ((idx, entry) in targets.withIndex()) {
                    uploadDone = idx + 1
                    try {
                        val data = withContext(Dispatchers.IO) { readSharedBytes(ctx, entry) }
                        Api.uploadCabinetFile(
                            filename = data.name,
                            contentType = data.mime,
                            base64 = Base64.encodeToString(data.bytes, Base64.NO_WRAP),
                        )
                        ok += 1
                    } catch (e: Throwable) {
                        failed.add(entry.name to shareError(e))
                        failedItems.add(entry)
                        if (e is ApiException && e.httpCode == 401) needLogin = true
                    }
                }
            }
        } finally {
            uploading = false
            uploadTotal = 0
        }
        successCount = ok
        failures = failed
        failedEntries = failedItems
        if (ok > 0) onToast("已存入文件柜 $ok 个文件")
    }

    Column(
        Modifier.fillMaxSize().background(c.bgGrouped).statusBarsPadding().navigationBarsPadding(),
    ) {
        OTNavBar(title = "分享到 OtsMail", onLeading = onBack)

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 8.dp),
        ) {
            OTGroupHeader("分享内容")
            OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                if (hasText) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text("文字", style = t.footnote, color = c.label2)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            payload.text,
                            style = t.body,
                            color = c.label,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (hasText && (entries.isNotEmpty() || resolving)) OTDivider(inset = 16)
                when {
                    resolving -> Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(color = c.label3, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("正在读取分享的文件…", style = t.footnote, color = c.label2)
                    }

                    entries.isNotEmpty() -> entries.forEachIndexed { i, entry ->
                        if (i > 0) OTDivider(inset = 16)
                        SharedEntryRow(entry)
                    }

                    !hasText -> Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) { Text("没有可用的分享内容", style = t.footnote, color = c.label2) }
                }
            }

            Text(
                "作为邮件附件：最多 ${ShareLimits.MAIL_MAX_FILES} 个，单文件 ≤5MB、累计 ≤10MB。" +
                    "存入文件柜：单文件 ≤25MB。",
                style = t.caption1,
                color = c.label3,
                modifier = Modifier.padding(horizontal = OTSpace.s4 + 4.dp, vertical = 10.dp),
            )

            val cabinetTooLarge = entries.filter { it.size > Api.MAX_FILE_UPLOAD_BYTES }
            if (cabinetTooLarge.isNotEmpty()) {
                OTGroupHeader("以下文件不能存入文件柜")
                OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                    cabinetTooLarge.forEach { f ->
                        Text(
                            "${f.name}：超过 25MB，无法存入文件柜",
                            style = t.footnote,
                            color = c.red,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            val tooLarge = pick.tooLarge
            val overTotal = pick.overTotal
            val overCount = pick.overCount
            if (tooLarge.isNotEmpty() || overTotal.isNotEmpty() || overCount.isNotEmpty()) {
                OTGroupHeader("以下文件不能作为邮件附件")
                OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                    tooLarge.forEach { f ->
                        Text(
                            "${f.name}：超过 5MB，可改用「存入文件柜」",
                            style = t.footnote,
                            color = c.orange,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                    overTotal.forEach { f ->
                        Text(
                            "${f.name}：超出单封 10MB 累计上限，可改用「存入文件柜」",
                            style = t.footnote,
                            color = c.orange,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                    overCount.forEach { f ->
                        Text(
                            "${f.name}：超出单封 ${ShareLimits.MAIL_MAX_FILES} 个附件上限，可改用「存入文件柜」",
                            style = t.footnote,
                            color = c.orange,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            if (uploading) {
                OTGroupHeader("存入文件柜")
                OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            "正在上传 $uploadDone/$uploadTotal…",
                            style = t.footnote,
                            color = c.label2,
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = {
                                if (uploadTotal <= 0) 0f else uploadDone.toFloat() / uploadTotal.toFloat()
                            },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = c.blue,
                            trackColor = c.bgInput,
                        )
                    }
                }
            }

            if (!uploading && (successCount > 0 || failures.isNotEmpty())) {
                OTGroupHeader("存入文件柜")
                OTGroup(Modifier.padding(horizontal = OTSpace.s4)) {
                    if (successCount > 0) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("已存入 $successCount 个文件", style = t.body, color = c.green, modifier = Modifier.weight(1f))
                            Text(
                                "查看文件柜",
                                style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                                color = c.blue,
                                modifier = Modifier.tapArea { onOpenFiles() }.padding(8.dp),
                            )
                        }
                    }
                    failures.forEachIndexed { i, (name, reason) ->
                        if (i > 0 || successCount > 0) OTDivider(inset = 16)
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(name, style = t.subhead, color = c.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(reason, style = t.footnote, color = c.red)
                        }
                    }
                    if (failures.isNotEmpty()) {
                        if (successCount > 0) OTDivider(inset = 16)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "重试失败项",
                                style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                                color = c.blue,
                                modifier = Modifier.tapArea {
                                    scope.launch { upload(failedEntries, payload.uris.isEmpty()) }
                                }.padding(vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            if (needLogin) {
                Text(
                    "登录已失效，分享内容还在这里，重新登录后可继续。",
                    style = t.footnote,
                    color = c.red,
                    modifier = Modifier.padding(horizontal = OTSpace.s4 + 4.dp, vertical = 8.dp),
                )
                Text(
                    "去登录",
                    style = t.footnote.copy(fontWeight = FontWeight.SemiBold),
                    color = c.blue,
                    modifier = Modifier.tapArea { onLogin() }.padding(horizontal = OTSpace.s4 + 4.dp, vertical = 6.dp),
                )
            }
        }

        Column(
            Modifier.fillMaxWidth().background(c.bgBar).padding(horizontal = OTSpace.s4, vertical = 12.dp),
        ) {
            OTPrimaryButton(
                text = if (entries.isEmpty()) "作为正文发送" else "作为附件发送",
                enabled = canSend,
                onClick = {
                    if (entries.isEmpty()) {
                        onSendMail(payload.text, emptyList())
                    } else if (pick.rejected.isNotEmpty()) {
                        confirmMail = true
                    } else {
                        onSendMail(payload.text, acceptedUris)
                    }
                },
            )
            Spacer(Modifier.height(8.dp))
            ShareSecondaryButton(
                text = "存入文件柜",
                enabled = canStore,
                onClick = {
                    scope.launch {
                        upload(if (payload.uris.isEmpty()) emptyList() else entries, payload.uris.isEmpty())
                    }
                },
            )
        }
    }

    if (confirmMail) {
        val rejectedLines = buildList {
            pick.tooLarge.forEach { add("${it.name}：超过 5MB") }
            pick.overTotal.forEach { add("${it.name}：超出单封 10MB 累计上限") }
            pick.overCount.forEach { add("${it.name}：超出单封 ${ShareLimits.MAIL_MAX_FILES} 个附件上限") }
        }
        AlertDialog(
            onDismissRequest = { confirmMail = false },
            title = { Text("部分文件无法添加") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("以下文件不会出现在邮件附件里：", style = t.subhead, color = c.label)
                    Spacer(Modifier.height(6.dp))
                    rejectedLines.forEach {
                        Text("· $it", style = t.footnote, color = c.orange)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (acceptedUris.isEmpty()) {
                            "继续将只发送正文（不含附件）。"
                        } else {
                            "继续将只添加 ${acceptedUris.size} 个可用的附件。"
                        },
                        style = t.footnote,
                        color = c.label2,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmMail = false
                    onSendMail(payload.text, acceptedUris)
                }) { Text("继续") }
            },
            dismissButton = {
                TextButton(onClick = { confirmMail = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SharedEntryRow(entry: SharedEntry) {
    val c = OT.colors
    val t = OT.type
    val type = fileTypeOf(entry.name, entry.mime)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(c.bgInput),
            contentAlignment = Alignment.Center,
        ) {
            Icon(typeIcon(type), contentDescription = null, tint = typeTint(type), modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.name, style = t.body, color = c.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(
                listOf(
                    if (entry.size > 0) formatFileSize(entry.size) else "大小未知",
                    fileTypeLabel(type),
                    entry.mime,
                ).filter { it.isNotBlank() }.joinToString(" · "),
                style = t.caption1,
                color = c.label2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ShareSecondaryButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    val c = OT.colors
    val t = OT.type
    Box(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(OT.dimens.rMd.dp))
            .background(if (enabled) c.bgCard else c.bgInput)
            .then(if (enabled) Modifier.tapArea(onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = t.body.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) c.blue else c.label3,
        )
    }
}

private fun resolveEntry(ctx: Context, raw: String, hintMime: String): SharedEntry {
    val uri = Uri.parse(raw)
    var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    var size = -1L
    runCatching {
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
    }
    val concrete = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
    val mime = concrete?.takeIf { it.isNotBlank() }
        ?: hintMime.takeIf { it.isNotBlank() && it != "*/*" }
        ?: "application/octet-stream"
    return SharedEntry(
        uri = raw,
        name = name.ifBlank { "未命名文件" },
        size = size,
        mime = mime,
    )
}

private data class SharedBytes(val name: String, val mime: String, val bytes: ByteArray)

private fun readSharedBytes(ctx: Context, entry: SharedEntry): SharedBytes {
    // 先用查询到的大小挡掉明显超限的文件；大小不可信时靠读取上限兜底，避免整个读进内存
    if (entry.size > Api.MAX_FILE_UPLOAD_BYTES) throw ShareFileTooLargeException("超过 25MB")
    val bytes = try {
        readContentBytesCapped(ctx, Uri.parse(entry.uri), Api.MAX_FILE_UPLOAD_BYTES)
    } catch (e: ContentTooLargeException) {
        throw ShareFileTooLargeException("超过 25MB")
    }
    return SharedBytes(entry.name, entry.mime, bytes)
}

private fun shareError(e: Throwable): String = when (e) {
    is ShareFileTooLargeException -> "超过 25MB，无法存入文件柜"
    is SecurityException -> "读取失败（权限不足，可能分享方未授权）"
    is FileNotFoundException -> "文件已被移动或不可用"
    is ApiException -> if (e.httpCode == 401) "登录已失效，请重新登录后重试" else Api.actionError(e)
    else -> Api.actionError(e)
}
