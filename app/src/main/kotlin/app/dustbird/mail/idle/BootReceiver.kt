package app.dustbird.mail.idle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.dustbird.mail.MailApplication
import app.dustbird.mail.core.model.SyncMode
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val container = (context.applicationContext as MailApplication).container
        val pending = goAsync()
        container.scope.launch {
            try {
                val accounts = container.db.accounts().getAll()
                val periodic = accounts.any { it.syncMode != SyncMode.MANUAL }
                container.scheduler.applyPeriodic(periodic)
                container.scheduler.applyUpdateCheck()
                container.send.nextDue()?.let { container.scheduler.enqueueQueueAt(it) }
                val wantsIdle = accounts.any { it.syncMode == SyncMode.IDLE && !it.needsReauth }
                if (wantsIdle) {
                    val started = container.idle.apply(true)
                    if (!started) {
                        container.scheduler.enqueueImmediateSync()
                        container.notifier.idleRestartNeeded()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
