package com.otscup.otsmail.push

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import com.otscup.otsmail.MainActivity
import com.otscup.otsmail.R
import com.otscup.otsmail.data.VerificationCode

/**
 * 新邮件通知：按「声音 × 震动」预建四条渠道，按发件人分组，
 * 点击带着 emailId 直达详情页，而不是只落到收件箱。
 *
 * 安卓 8 以后渠道的声音/震动由系统保存，App 无法修改已建渠道，
 * 所以只能组合预建，发通知时按当前设置选一条。
 */
object PushNotifications {

    const val CHANNEL_SOUND_VIBRATE = "ot_mail_push_sv"
    const val CHANNEL_SOUND = "ot_mail_push_s"
    const val CHANNEL_VIBRATE = "ot_mail_push_v"
    const val CHANNEL_SILENT = "ot_mail_push_silent"

    /**
     * 旧渠道，启动时删除，避免设置页堆一堆。
     * 注意不能再把 "ot_mail_push" 放进来：它是 manifest 里 FCM 的默认渠道 id，
     * 删掉后服务端一旦改发带 notification 块的消息，通知会落到系统兜底渠道。
     */
    private val LEGACY_CHANNELS = listOf("ot_mail_push_v2")

    private const val TAG = "OtsFcm"

    const val EXTRA_EMAIL_ID = "emailId"
    /** 外部邮箱通知点击带的是本地库 local_id（otsmail_ext.db） */
    const val EXTRA_EXT_LOCAL_ID = "extLocalId"

    /** 通知 action 的 Intent action / extras，Receiver 与这里共用。 */
    const val ACTION_READ = "com.otscup.otsmail.push.READ"
    const val ACTION_DELETE = "com.otscup.otsmail.push.DELETE"
    const val ACTION_REPLY = "com.otscup.otsmail.push.REPLY"
    const val EXTRA_REPLY_TEXT = "replyText"
    const val EXTRA_SENDER = "sender"
    const val EXTRA_SUBJECT = "subject"

    /**
     * 通知能不能真的弹出来。两个条件都要查：
     * 1) `NotificationManager.areNotificationsEnabled()`：用户在设置里的主开关；
     * 2) app-op `POST_NOTIFICATION`：重装会把 app-op 重置为关闭，而部分 ROM（本机三星
     *    Android 12 实测）上 `areNotificationsEnabled()` 仍返回 true，系统却直接 Reject，
     *    表现就是「邮件入库但提醒不弹」。Android 12 及以下没有 POST_NOTIFICATIONS 运行时
     *    权限，通知开关只由 app-op 决定，所以这一项必须查。
     *
     * 用 app-op 字符串 `android:post_notification`（公开 API 没有 OPSTR_POST_NOTIFICATION
     * 常量，只能用它的字符串名；SDK 里 `checkOpNoThrow(int)` 不对普通应用开放）。
     */
    fun enabled(context: Context): Boolean {
        val nmEnabled = context.getSystemService(NotificationManager::class.java)
            ?.areNotificationsEnabled() ?: true
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return nmEnabled
        // 查不到（op 名在当前系统不被识别）时返回 null，按系统 API 的结论走，避免误报
        val mode = runCatching {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow("android:post_notification", Process.myUid(), context.packageName)
        }.getOrNull()
        Log.i(TAG, "通知权限检查：系统开关=$nmEnabled appOp=$mode")
        if (mode == null) return nmEnabled
        return nmEnabled && (mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT)
    }

    /** 跳到系统的本应用通知设置页；个别 ROM 没有该页面时退回应用详情页 */
    fun openSystemSettings(context: Context) {
        val ok = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }.isSuccess
        if (!ok) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
    }

    /** 四条渠道要在发通知前建好；MainActivity 与 MessagingService 都会调（幂等）。 */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        LEGACY_CHANNELS.forEach { runCatching { nm.deleteNotificationChannel(it) } }
        createChannel(
            nm, CHANNEL_SOUND_VIBRATE, "OTSMail 新邮件（有声震动）", "响铃并震动（默认）",
            sound = true, vibrate = true, lowImportance = false,
        )
        createChannel(
            nm, CHANNEL_SOUND, "OTSMail 新邮件（有声）", "只响铃，不震动",
            sound = true, vibrate = false, lowImportance = false,
        )
        createChannel(
            nm, CHANNEL_VIBRATE, "OTSMail 新邮件（静音震动）", "不响铃，只震动",
            sound = false, vibrate = true, lowImportance = false,
        )
        createChannel(
            nm, CHANNEL_SILENT, "OTSMail 新邮件（静音）", "不响铃也不震动",
            sound = false, vibrate = false, lowImportance = true,
        )
    }

    private fun createChannel(
        nm: NotificationManager,
        id: String,
        name: String,
        description: String,
        sound: Boolean,
        vibrate: Boolean,
        lowImportance: Boolean,
    ) {
        if (nm.getNotificationChannel(id) != null) return
        // 渠道一旦创建，声音/震动就归用户掌握；这里只在首次创建时写入默认值。
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            id,
            name,
            if (lowImportance) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            this.description = description
            if (sound) setSound(Settings.System.DEFAULT_NOTIFICATION_URI, attrs) else setSound(null, null)
            enableVibration(vibrate)
            if (vibrate) vibrationPattern = longArrayOf(0, 250, 200, 250)
            enableLights(false)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(channel)
    }

    /** 同一封邮件重复推送时用同一个 id，更新而不是堆叠。 */
    fun notificationId(emailId: Long): Int = (emailId xor (emailId ushr 32)).toInt()

    /** action 成功后收起这条通知；失败时保留，避免用户以为操作成功、通知却不见了。 */
    fun cancel(context: Context, emailId: Long) {
        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId(emailId))
    }

    /**
     * 三个 action 的广播 PendingIntent。
     * 已读/删除用 FLAG_IMMUTABLE；快速回复必须带 RemoteInput，系统要把输入结果写进 Intent，
     * Android 12+ 只有 mutable 才能收到回复文本，所以只有这一个用 FLAG_MUTABLE。
     */
    private fun actionIntent(
        context: Context,
        emailId: Long,
        action: String,
        mutable: Boolean,
        from: String = "",
        subject: String = "",
    ): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = action
            // data 参与 PendingIntent 匹配，保证三个 action 各是各的，不会互相覆盖 extras
            data = Uri.parse("otsmail://push/$emailId/${action.substringAfterLast('.')}")
            putExtra(EXTRA_EMAIL_ID, emailId)
            if (from.isNotEmpty()) putExtra(EXTRA_SENDER, from)
            if (subject.isNotEmpty()) putExtra(EXTRA_SUBJECT, subject)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, notificationId(emailId), intent, flags)
    }

    /**
     * 「复制验证码」action：拉起透明 [CopyCodeActivity]。
     * Android 10+ 后台进程直接写剪贴板会被系统拒绝且不报错，所以必须由一个前台 Activity 完成。
     */
    private fun copyCodeAction(
        context: Context,
        id: Long,
        code: String,
        ext: Boolean = false,
    ): Notification.Action {
        val intent = Intent(context, CopyCodeActivity::class.java).apply {
            // data 参与 PendingIntent 匹配，site / ext 两套 id 不会互相覆盖
            data = Uri.parse("otsmail://copy-code/${if (ext) "ext" else "site"}/$id")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(CopyCodeActivity.EXTRA_CODE, code)
        }
        val pending = PendingIntent.getActivity(
            context,
            notificationId(id) xor 0x5A5A,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(0, "复制验证码", pending).build()
    }

    fun showMail(
        context: Context,
        emailId: Long,
        from: String,
        name: String,
        subject: String,
        snippet: String,
    ) {
        if (emailId <= 0L) return
        ensureChannel(context)

        // 「要不要发」在进入通知构建前就拦掉，列表/未读仍照常由 MailSync 刷新，
        // 不靠静音渠道假装关闭，避免角标与通知对不上。
        val blocked = blockedReason(context, from, ext = false)
        if (blocked != null) {
            Log.i(TAG, "通知被设置拦截 emailId=$emailId reason=$blocked")
            return
        }

        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val who = name.trim().ifEmpty { from.trim() }.ifEmpty { "新邮件" }
        val senderLine = if (from.isNotBlank() && who != from.trim()) "$who <$from>" else who
        val title = subject.trim().ifEmpty { "（无主题）" }
        val body = snippet.trim().replace('\n', ' ')
        // 通知正文里直接标出识别到的验证码；复制走透明 Activity，后台写剪贴板会被系统拒绝
        val code = VerificationCode.find("$subject\n$snippet")?.code
        val bigText = buildString {
            append(if (body.isEmpty()) title else "$title\n$body")
            if (code != null) append("\n验证码：$code")
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_EMAIL_ID, emailId)
        }
        val pending = PendingIntent.getActivity(
            context,
            notificationId(emailId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val group = "sender:" + from.trim().lowercase().ifEmpty { "unknown" }

        // 三个快捷操作：已读、删除、快速回复（RemoteInput 允许在通知栏直接输入）
        val readPending = actionIntent(context, emailId, ACTION_READ, mutable = false)
        val deletePending = actionIntent(context, emailId, ACTION_DELETE, mutable = false)
        val replyPending = actionIntent(
            context, emailId, ACTION_REPLY, mutable = true, from = from.trim(), subject = subject,
        )
        val replyInput = RemoteInput.Builder(EXTRA_REPLY_TEXT).setLabel("回复…").build()
        val readAction = Notification.Action.Builder(0, "标记已读", readPending).build()
        val deleteAction = Notification.Action.Builder(0, "删除", deletePending).build()
        val replyAction = Notification.Action.Builder(0, "快速回复", replyPending)
            .addRemoteInput(replyInput)
            .setAllowGeneratedReplies(true)
            .build()
        // 通知最多只渲染 3 个 action，第 4 个会被 SystemUI 直接丢弃。
        // 有验证码时用「复制验证码」占掉删除的位置（删除仍可在详情页「更多」里做）；
        // 静音入口改放邮件详情与设置页，避免按钮存在但点不到。
        val copyAction = code?.let { copyCodeAction(context, emailId, it) }
        val builder = Notification.Builder(context, PushSettings.channelId(context))
            .setSmallIcon(R.drawable.ic_notif_at)
            .setColor(0xFF2F6FED.toInt())
            .setContentTitle(senderLine)
            .setContentText(title)
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setAutoCancel(true)
            .setGroup(group)
            .setCategory(Notification.CATEGORY_EMAIL)
            .setShowWhen(true)
            .setContentIntent(pending)
            .addAction(readAction)
        if (copyAction != null) builder.addAction(copyAction) else builder.addAction(deleteAction)
        builder.addAction(replyAction)

        runCatching { nm.notify(notificationId(emailId), builder.build()) }
        updateGroupSummary(context, nm, group, senderLine)
    }

    /**
     * 同发件人一组合并：Android 只有发过 setGroupSummary 的组才会折叠。
     * 组内只剩 1 条时取消 summary，避免留下“1 封来自 xx”的僵尸条目。
     */
    private fun updateGroupSummary(
        context: Context,
        nm: NotificationManager,
        group: String,
        label: String,
        tag: String? = null,
    ) {
        val active = nm.activeNotifications.count {
            it.tag == tag && it.notification.group == group &&
                (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        }
        val summaryTag = "${tag.orEmpty()}|summary|$group"
        if (active <= 1) {
            runCatching { nm.cancel(summaryTag, SUMMARY_ID) }
            return
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            summaryTag.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = Notification.Builder(context, PushSettings.channelId(context))
            .setSmallIcon(R.drawable.ic_notif_at)
            .setColor(0xFF2F6FED.toInt())
            .setContentTitle("$active 封来自 $label")
            .setContentText("点击查看收件箱")
            .setGroup(group)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            // 摘要只做折叠容器，提醒交给组内子通知
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setShowWhen(false)
            .setContentIntent(pending)
            .build()
        runCatching { nm.notify(summaryTag, SUMMARY_ID, summary) }
    }

    private const val SUMMARY_ID = 1

    /** 设置层面的拦截原因；null = 可以发。外部邮箱多一道自己的开关。 */
    private fun blockedReason(context: Context, from: String, ext: Boolean): String? = when {
        !PushSettings.enabled(context) -> "总开关关闭"
        ext && !PushSettings.extEnabled(context) -> "外部邮箱通知关闭"
        PushSettings.isMuted(context, from) -> "发件人已静音"
        PushSettings.inDnd(context) -> "免打扰时段"
        else -> null
    }

    /**
     * 外部邮箱新邮件通知：复用 [showMail] 的渠道/分组/样式，但**不带任何 action**。
     * 第三方邮件是只读的（客户端不往对方 IMAP 写标记/删除，也没有可用回复凭据），
     * 「标记已读 / 删除 / 快速回复」放上去只会点了失败或假装成功。
     * 用 tag 隔离通知槽位，避免 local_id 与 otsmail 的 emailId 撞号覆盖。
     */
    fun showExtMail(
        context: Context,
        localId: Long,
        from: String,
        name: String,
        subject: String,
        snippet: String,
    ) {
        if (localId <= 0L) return
        ensureChannel(context)
        val blocked = blockedReason(context, from, ext = true)
        if (blocked != null) {
            Log.i(TAG, "外部邮箱通知被设置拦截 localId=$localId reason=$blocked")
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val who = name.trim().ifEmpty { from.trim() }.ifEmpty { "新邮件" }
        val senderLine = if (from.isNotBlank() && who != from.trim()) "$who <${from.trim()}>" else who
        val title = subject.trim().ifEmpty { "（无主题）" }
        val body = snippet.trim().replace('\n', ' ')
        val code = VerificationCode.find("$subject\n$snippet")?.code
        val bigText = buildString {
            append(if (body.isEmpty()) title else "$title\n$body")
            if (code != null) append("\n验证码：$code")
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // data 让 PendingIntent 与 otsmail 邮件的点击互不覆盖
            data = Uri.parse("otsmail://ext/$localId")
            putExtra(EXTRA_EXT_LOCAL_ID, localId)
        }
        val pending = PendingIntent.getActivity(
            context,
            notificationId(localId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val group = "ext:" + from.trim().lowercase().ifEmpty { "unknown" }
        val builder = Notification.Builder(context, PushSettings.channelId(context))
            .setSmallIcon(R.drawable.ic_notif_at)
            .setColor(0xFF2F6FED.toInt())
            .setContentTitle(senderLine)
            .setContentText(title)
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setAutoCancel(true)
            .setGroup(group)
            .setCategory(Notification.CATEGORY_EMAIL)
            .setShowWhen(true)
            .setContentIntent(pending)
        // 外部邮箱通知本来没有 action，验证码命中时加一个「复制验证码」不挤占其它按钮
        code?.let { builder.addAction(copyCodeAction(context, localId, it, ext = true)) }

        runCatching { nm.notify(EXT_TAG, notificationId(localId), builder.build()) }
        updateGroupSummary(context, nm, group, senderLine, tag = EXT_TAG)
    }

    /** 外部邮箱通知的 tag：槽位与 otsmail 邮件分开 */
    private const val EXT_TAG = "extMail"
}
