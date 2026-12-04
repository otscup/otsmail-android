package com.otscup.otsmail

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.otscup.otsmail.data.OAuthCallbackBus
import com.otscup.otsmail.data.OAuthTiming
import com.otscup.otsmail.data.QrScanBus
import com.otscup.otsmail.data.ShareInbox
import com.otscup.otsmail.push.PushDedupe
import com.otscup.otsmail.push.PushNotifications
import com.otscup.otsmail.push.PushRouter
import com.otscup.otsmail.ui.OtsApp

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_SNOOZE_OPEN = "snooze_open_id"
        const val EXTRA_SNOOZE_MAIL = "snooze_mail_id"
        const val EXTRA_SNOOZE_SOURCE = "snooze_source"
        const val EXTRA_SNOOZE_LIST = "snooze_open_list"
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PushNotifications.ensureChannel(this)
        // 冷启动点通知：把 emailId 交给路由，等 Compose 起来后跳详情
        PushRouter.open(intent)
        handleSnoozeIntent(intent)
        // 冷启动由 Custom Tabs 回调拉起：otsmail://oauth/callback?code&state
        handleOAuthIntent(intent)
        // 长按图标「扫一扫」/外部唤起：otsmail://qr
        handleQrIntent(intent)
        // 其他应用分享照片/文字：交给 OtsApp 决定去写信还是存文件柜
        handleShareIntent(intent)
        enableEdgeToEdge()
        setContent { OtsApp() }
        maybeRunPushDedupeSelfTest(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // App 在运行中点通知：singleTop 会走到这里
        PushRouter.open(intent)
        handleSnoozeIntent(intent)
        handleOAuthIntent(intent)
        handleQrIntent(intent)
        handleShareIntent(intent)
        maybeRunPushDedupeSelfTest(intent)
    }

    /** 只认 otsmail://oauth/callback，push 深链走 extras，两者互不干扰。 */
    private fun handleOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "otsmail" && data.host == "oauth") {
            OAuthTiming.mark(this, "intent-received")
            OAuthCallbackBus.post(data.toString())
        }
    }

    /** 扫码入口：otsmail://qr（静态快捷方式或外部唤起）；未登录由 OtsApp 先引导登录。 */
    private fun handleQrIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "otsmail" && data.host == "qr") QrScanBus.post()
    }

    /**
     * 系统分享（ACTION_SEND / ACTION_SEND_MULTIPLE / ACTION_PROCESS_TEXT）。
     * 处理后把 Action 和内容从 Intent 上移除：屏幕旋转/Activity 重建时同一个 Intent 不会再
     * 二次弹出分享页，也不会覆盖用户已经完成的操作。
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE &&
            action != Intent.ACTION_PROCESS_TEXT
        ) return
        val payload = ShareInbox.from(intent)
        // 分享方若声明了可持久授权，顺手固化读权限：登录/切换页面后才读文件也不会失效
        if (payload != null && intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            payload.uris.forEach { raw ->
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        android.net.Uri.parse(raw),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
        }
        ShareInbox.post(payload)
        runCatching {
            intent.action = Intent.ACTION_MAIN
            intent.removeExtra(Intent.EXTRA_TEXT)
            intent.removeExtra(Intent.EXTRA_STREAM)
            intent.removeExtra(Intent.EXTRA_PROCESS_TEXT)
            intent.clipData = null
        }
    }

    private fun handleSnoozeIntent(intent: Intent?) {
        if (intent == null) return
        val openList = intent.getBooleanExtra(EXTRA_SNOOZE_LIST, false)
        val openId = intent.getStringExtra(EXTRA_SNOOZE_OPEN)
        val mailId = intent.getStringExtra(EXTRA_SNOOZE_MAIL)
        val source = intent.getStringExtra(EXTRA_SNOOZE_SOURCE)
        if (openList || !openId.isNullOrBlank() || !mailId.isNullOrBlank()) {
            com.otscup.otsmail.schedule.SnoozeRouter.open(openId, mailId, source, openList)
        }
    }

    /**
     * 通知去重自测入口（服务端当前是 data-only，正常收信不会触发去重分支）：
     * adb shell am start -n com.otscup.otsmail/.MainActivity --ez ots_push_selftest true
     */
    private fun maybeRunPushDedupeSelfTest(intent: Intent?) {
        if (intent?.getBooleanExtra("ots_push_selftest", false) != true) return
        val result = PushDedupe.selfTest(this)
        Log.i("PushDedupe", "selfTest -> $result")
        Toast.makeText(this, "通知去重自测：$result", Toast.LENGTH_LONG).show()
    }
}
