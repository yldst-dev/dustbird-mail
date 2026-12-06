package app.dustbird.mail.notify

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.dustbird.mail.MainActivity
import app.dustbird.mail.R
import app.dustbird.mail.core.model.MailAccount
import app.dustbird.mail.data.SettingsRepository
import app.dustbird.mail.sync.MailNotifier
import app.dustbird.mail.sync.NewMail
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class AndroidNotifier(
    private val context: Context,
    private val settings: SettingsRepository,
) : MailNotifier {
    private val compat = NotificationManagerCompat.from(context)
    private val system = context.getSystemService(NotificationManager::class.java)

    override fun notifyNew(account: MailAccount, mails: List<NewMail>) {
        if (!compat.areNotificationsEnabled()) return
        ensureAccountChannel(account)
        val hide = runBlocking { settings.hideLockScreenContent.first() }
        val accountName = account.label.ifBlank { account.displayName }
        val publicVersion = NotificationCompat.Builder(context, accountChannelId(account.id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_public_title))
            .setContentText(context.getString(R.string.notify_public_text, accountName))
            .build()
        mails.forEach { mail ->
            val title = mail.sender.ifBlank { context.getString(R.string.notify_unknown_sender) }
            val subject = mail.subject.ifBlank { context.getString(R.string.notify_no_subject) }
            val notification = NotificationCompat.Builder(context, accountChannelId(account.id))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(subject)
                .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(subject, mail.preview).filter { it.isNotBlank() }.joinToString("\n")))
                .setSubText(mail.identityLabel?.let { context.getString(R.string.notify_subtext, accountName, it) } ?: accountName)
                .setContentIntent(openMessage(mail.messageRowId))
                .addAction(0, context.getString(R.string.notify_action_read), action(MailActionReceiver.ACTION_READ, account.id, mail.messageRowId, 0))
                .addAction(0, context.getString(R.string.notify_action_archive), action(MailActionReceiver.ACTION_ARCHIVE, account.id, mail.messageRowId, 1))
                .addAction(0, context.getString(R.string.notify_action_delete), action(MailActionReceiver.ACTION_DELETE, account.id, mail.messageRowId, 2))
                .setAutoCancel(true)
                .setGroup(groupKey(account.id))
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setWhen(mail.receivedAt.takeIf { it > 0L } ?: System.currentTimeMillis())
                .setShowWhen(true)
                .setCategory(NotificationCompat.CATEGORY_EMAIL)
                .setVisibility(if (hide) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
                .setPublicVersion(publicVersion)
                .build()
            post(tag(account.id), mail.messageRowId.toInt(), notification)
        }
        val shown = system.activeNotifications
            .filter { it.tag == tag(account.id) && it.id != summaryId(account.id) && it.id != reauthId(account.id) }
            .map { it.id } + mails.map { it.messageRowId.toInt() }
        val summary = NotificationCompat.Builder(context, accountChannelId(account.id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_summary_title, accountName))
            .setContentText(context.getString(R.string.notify_summary_text, shown.toSet().size))
            .setGroup(groupKey(account.id))
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setSilent(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        post(tag(account.id), summaryId(account.id), summary)
    }

    override fun reauthRequired(account: MailAccount) {
        if (!compat.areNotificationsEnabled()) return
        ensureReauthChannel()
        val accountName = account.label.ifBlank { account.displayName }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_ACCOUNT_ID, account.id)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(context, reauthId(account.id), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, REAUTH_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_reauth_title, accountName))
            .setContentText(context.getString(R.string.notify_reauth_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.notify_reauth_text)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        post(tag(account.id), reauthId(account.id), notification)
    }

    override fun reauthResolved(accountId: Long) = system.cancel(tag(accountId), reauthId(accountId))

    override fun sendFailed(outboxId: Long, subject: String, watched: Boolean) {
        if (!compat.areNotificationsEnabled() || (watched && appVisible())) return
        system.createNotificationChannel(NotificationChannel(SEND_CHANNEL, context.getString(R.string.notify_channel_send), NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_OUTBOX, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(context, SEND_REQUEST, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = subject.ifBlank { context.getString(R.string.notify_no_subject) }
        val notification = NotificationCompat.Builder(context, SEND_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_send_failed_title))
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.notify_send_failed_text, title)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        post(SEND_TAG, outboxId.toInt(), notification)
    }

    override suspend fun sweep(accountId: Long, stillUnread: suspend (List<Long>) -> Set<Long>) {
        val shown = system.activeNotifications
            .filter { it.tag == tag(accountId) && it.id != summaryId(accountId) && it.id != reauthId(accountId) }
            .map { it.id.toLong() }
        if (shown.isEmpty()) return
        val keep = stillUnread(shown)
        shown.filter { it !in keep }.forEach { cancelMessage(context, accountId, it) }
    }

    private fun appVisible(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    fun agentReport(title: String, text: String, sessionId: Long) {
        if (!compat.areNotificationsEnabled()) return
        system.createNotificationChannel(NotificationChannel(AGENT_CHANNEL, context.getString(R.string.agent_notification_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_AGENT_SESSION, sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(context, AGENT_REQUEST + sessionId.toInt(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, AGENT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        post(AGENT_TAG, sessionId.toInt(), notification)
    }

    override fun idleRestartNeeded() {
        if (!compat.areNotificationsEnabled()) return
        system.createNotificationChannel(NotificationChannel(RESTART_CHANNEL, context.getString(R.string.notify_channel_restart), NotificationManager.IMPORTANCE_HIGH))
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(context, RESTART_ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = context.getString(R.string.notify_idle_restart_text)
        val notification = NotificationCompat.Builder(context, RESTART_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_idle_restart_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        post(RESTART_TAG, RESTART_ID, notification)
    }

    override fun clearIdleRestartNeeded() = system.cancel(RESTART_TAG, RESTART_ID)

    override fun updateAvailable(version: String) {
        if (!compat.areNotificationsEnabled()) return
        system.createNotificationChannel(NotificationChannel(UPDATE_CHANNEL, context.getString(R.string.notify_channel_update), NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(context, UPDATE_ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = context.getString(R.string.notify_update_text)
        val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notify_update_title, version))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        post(UPDATE_TAG, UPDATE_ID, notification)
    }

    override fun clearUpdateAvailable() = system.cancel(UPDATE_TAG, UPDATE_ID)

    override fun cancel(accountId: Long) {
        system.activeNotifications.filter { it.tag == tag(accountId) }.forEach { system.cancel(it.tag, it.id) }
    }

    override fun prune(existingAccountIds: Set<Long>) {
        system.notificationChannels.forEach { channel ->
            val id = channel.id
            val staleLegacy = id.startsWith(LEGACY_ACCOUNT_CHANNEL_PREFIX) && !id.startsWith(ACCOUNT_CHANNEL_PREFIX)
            val staleCurrent = id.startsWith(ACCOUNT_CHANNEL_PREFIX) && id.removePrefix(ACCOUNT_CHANNEL_PREFIX).toLongOrNull() !in existingAccountIds
            if (staleLegacy || staleCurrent) system.deleteNotificationChannel(id)
        }
    }

    private fun post(tag: String, id: Int, notification: android.app.Notification) {
        try {
            compat.notify(tag, id, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun ensureAccountChannel(account: MailAccount) {
        system.createNotificationChannelGroup(NotificationChannelGroup(ACCOUNT_GROUP, context.getString(R.string.notify_group_accounts)))
        val legacyId = "$LEGACY_ACCOUNT_CHANNEL_PREFIX${account.id}"
        if (system.getNotificationChannel(legacyId) != null) system.deleteNotificationChannel(legacyId)
        val channel = NotificationChannel(accountChannelId(account.id), account.displayName.ifBlank { account.label }, NotificationManager.IMPORTANCE_HIGH).apply {
            group = ACCOUNT_GROUP
            enableVibration(true)
        }
        system.createNotificationChannel(channel)
    }

    private fun ensureReauthChannel() {
        system.createNotificationChannel(NotificationChannel(REAUTH_CHANNEL, context.getString(R.string.notify_channel_reauth), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openMessage(messageRowId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_MESSAGE_ID, messageRowId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, messageRowId.toInt(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun action(name: String, accountId: Long, messageRowId: Long, slot: Int): PendingIntent {
        val intent = Intent(context, MailActionReceiver::class.java)
            .setAction(name)
            .putExtra(MailActionReceiver.EXTRA_ACCOUNT, accountId)
            .putExtra(MailActionReceiver.EXTRA_MESSAGE, messageRowId)
        return PendingIntent.getBroadcast(context, messageRowId.toInt() * 3 + slot, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun groupKey(accountId: Long) = "account_$accountId"

    companion object {
        fun accountChannelId(accountId: Long) = "$ACCOUNT_CHANNEL_PREFIX$accountId"

        fun mutedAccountChannels(context: Context, accountIds: Collection<Long>): List<Long> {
            val system = context.getSystemService(NotificationManager::class.java)
            return accountIds.filter { id ->
                val channel = system.getNotificationChannel(accountChannelId(id)) ?: return@filter false
                channel.importance < NotificationManager.IMPORTANCE_DEFAULT
            }
        }

        fun openChannelSettings(context: Context, channelId: String) {
            val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }

        private fun tag(accountId: Long) = "account_$accountId"

        private fun summaryId(accountId: Long) = -(accountId.toInt() + 1)

        private fun reauthId(accountId: Long) = 1_000_000 + accountId.toInt()

        fun cancelMessage(context: Context, accountId: Long, messageRowId: Long) {
            val system = context.getSystemService(NotificationManager::class.java)
            val own = messageRowId.toInt()
            system.cancel(tag(accountId), own)
            val others = system.activeNotifications.count { it.tag == tag(accountId) && it.id != own && it.id != summaryId(accountId) && it.id != reauthId(accountId) }
            if (others == 0) system.cancel(tag(accountId), summaryId(accountId))
        }
        const val LEGACY_ACCOUNT_CHANNEL_PREFIX = "mail_account_"
        const val ACCOUNT_CHANNEL_PREFIX = "mail_account_v2_"
        const val REAUTH_CHANNEL = "reauth"
        const val RESTART_CHANNEL = "idle_restart"
        const val RESTART_TAG = "idle_restart"
        const val RESTART_ID = 7002
        const val UPDATE_CHANNEL = "app_update"
        const val UPDATE_TAG = "app_update"
        const val UPDATE_ID = 7003
        const val ACCOUNT_GROUP = "accounts"
        const val AGENT_CHANNEL = "agent"
        const val AGENT_TAG = "agent"
        const val AGENT_REQUEST = 2_000_000
        const val SEND_CHANNEL = "send"
        const val SEND_TAG = "send"
        const val SEND_REQUEST = 3_000_000
    }
}
