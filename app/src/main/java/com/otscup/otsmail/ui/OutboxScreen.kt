package com.otscup.otsmail.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.otscup.otsmail.data.Outbox
import com.otscup.otsmail.data.OutboxMail
import com.otscup.otsmail.ui.theme.OT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * 发件箱：离线/发送失败待重试的邮件。
 * 状态由 Outbox 的加密队列维护；本页只读索引，附件字节不发往界面。
 */
@Composable
fun OutboxScreen(onBack: () -> Unit, onToast: (String) -> Unit) {
    val c = OT.colors
    val t = OT.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ver by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<List<OutboxMail>>(emptyList()) }
    /** 索引损坏被隔离后保留的副本：存在时明确提示，避免把发件箱当成「本来就是空的」 */
    var corruptBackup by remember { mutableStateOf(false) }
    // 发送中的条目删除前要二次确认：发送可能已经完成，删除只是本机记录消失
    var confirmDelete by remember { mutableStateOf<OutboxMail?>(null) }
    // Outbox.rev 在 worker 改状态时也会 +1，回到前台/重试后列表能自动刷新
    LaunchedEffect(ver, Outbox.rev) {
        val loaded = withContext(Dispatchers.IO) {
            Outbox.recoverInterrupted(ctx)
            Outbox.list(ctx) to (Outbox.corruptBackup(ctx) != null)
        }
        list = loaded.first
        corruptBackup = loaded.second
    }

    Column(Modifier.fillMaxSize().background(c.bgGrouped).statusBarsPadding().navigationBarsPadding()) {
        OTNavBar(title = "发件箱（${list.size}）", onLeading = onBack)

        if (corruptBackup) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = OTSpace.s4, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "发件箱数据损坏，已保留副本（otsmail_outbox.bin.corrupt）。之前的待发邮件需要重新发送。",
                    style = t.footnote,
                    color = c.red,
                )
            }
        }

        if (list.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(top = 120.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.AutoMirrored.Outlined.Send, null, tint = c.label3, modifier = Modifier.size(48.dp))
                Spacer(Modifier.heightIn(min = 12.dp))
                Text("发件箱是空的", style = t.body, color = c.label)
                Spacer(Modifier.heightIn(min = 4.dp))
                Text("离线写信会自动排在这里，联网后自动发送", style = t.subhead, color = c.label2)
            }
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (list.any { it.status == OutboxMail.STATUS_FAILED }) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = OTSpace.s4, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("有 ${list.count { it.status == OutboxMail.STATUS_FAILED }} 封发送失败", style = t.footnote, color = c.label2)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "全部重试",
                        style = t.footnote.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                        color = c.blue,
                        modifier = Modifier.tapArea {
                            scope.launch {
                                withContext(Dispatchers.IO) { Outbox.retryAllFailed(ctx) }
                                ver += 1
                            }
                        }.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            }
            OTGroup(Modifier.padding(horizontal = OTSpace.s4, vertical = OTSpace.cardGap)) {
                list.forEachIndexed { i, item ->
                    if (i > 0) OTDivider(inset = 16)
                    OutboxRow(
                        item = item,
                        onRetry = {
                            scope.launch {
                                withContext(Dispatchers.IO) { Outbox.retry(ctx, item.id) }
                                ver += 1
                                onToast("已重新排队")
                            }
                        },
                        onDelete = {
                            if (item.status == OutboxMail.STATUS_SENDING) {
                                // 发送中不能静默删除：先二次确认，说明可能已经发出
                                confirmDelete = item
                            } else {
                                scope.launch {
                                    // 点击后状态可能刚好变成 sending：这时也补一次确认
                                    val ok = withContext(Dispatchers.IO) { Outbox.remove(ctx, item.id) }
                                    if (ok) ver += 1 else confirmDelete = item
                                }
                            }
                        },
                    )
                }
            }
            Spacer(Modifier.heightIn(min = 24.dp))
        }
        }
    }

    confirmDelete?.let { mail ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除正在发送的邮件？") },
            text = {
                Text(
                    "这封邮件正在发送，删除只会移除本机记录，不能撤回可能已经发出的邮件。" +
                        "如果不确定是否已发出，建议到原邮箱的「已发送」里确认后再删除。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = mail.id
                    confirmDelete = null
                    scope.launch {
                        withContext(Dispatchers.IO) { Outbox.remove(ctx, id, force = true) }
                        ver += 1
                    }
                }) { Text("仍然删除", color = c.red) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun OutboxRow(item: OutboxMail, onRetry: () -> Unit, onDelete: () -> Unit) {
    val c = OT.colors
    val t = OT.type
    val (label, color) = when (item.status) {
        OutboxMail.STATUS_PENDING -> "待发送" to c.label2
        OutboxMail.STATUS_SENDING -> "发送中" to c.blue
        else -> "发送失败" to c.red
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.subject.ifEmpty { "（无主题）" }, style = t.body, color = c.label, maxLines = 1)
            Row {
                Text(
                    item.to.joinToString(", ").ifEmpty { "（无收件人）" },
                    style = t.caption1, color = c.label2, maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    TimeFmt.rowTime(Instant.ofEpochMilli(item.updatedAt).toString()),
                    style = t.caption1, color = c.label3, maxLines = 1,
                )
            }
            Row(Modifier.padding(top = 2.dp)) {
                Text(label, style = t.footnote, color = color)
                if (item.error.isNotBlank()) {
                    Spacer(Modifier.size(6.dp))
                    Text(item.error, style = t.footnote, color = c.label2, maxLines = 1)
                }
            }
        }
        if (item.status == OutboxMail.STATUS_FAILED) {
            Text(
                "重试",
                style = t.footnote.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                color = c.blue,
                modifier = Modifier.tapArea(onRetry).padding(horizontal = 8.dp, vertical = 8.dp),
            )
        }
        // 发送中也能删，但点下去要先确认：可能已经发出
        Text(
            "删除",
            style = t.footnote,
            color = c.red,
            modifier = Modifier.tapArea(onDelete).padding(horizontal = 8.dp, vertical = 8.dp),
        )
    }
}
