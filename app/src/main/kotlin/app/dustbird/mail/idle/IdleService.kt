package app.dustbird.mail.idle

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.dustbird.mail.MailApplication
import app.dustbird.mail.MainActivity
import app.dustbird.mail.R
import app.dustbird.mail.core.model.FolderRole
import app.dustbird.mail.core.model.ServerEndpoint
import app.dustbird.mail.core.model.SyncMode
import app.dustbird.mail.core.net.ImapSession
import app.dustbird.mail.core.provider.Providers
import app.dustbird.mail.data.db.AccountEntity
import app.dustbird.mail.data.db.FolderEntity
import app.dustbird.mail.data.db.MailDatabase
import app.dustbird.mail.sync.MissingCredentialException
import app.dustbird.mail.sync.SyncOutcome
import app.dustbird.mail.sync.SyncPolicy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

object IdlePolicy {
    const val HEARTBEAT_INTERVAL_MS = 600_000L
    const val FALLBACK_POLL_MS = 300_000L
    const val INITIAL_BACKOFF_MS = 15_000L
    const val MAX_BACKOFF_MS = 300_000L
    const val NOOP_TIMEOUT_MS = 15_000L
    const val WAKE_LOCK_TIMEOUT_MS = 45_000L
    val SYNC_RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 30_000L)

    fun nextBackoff(current: Long): Long = (current * 2).coerceAtMost(MAX_BACKOFF_MS)

    fun shouldSyncAfterOpen(uidNext: Long, highestKnownUid: Long): Boolean =
        uidNext < 0L || uidNext > highestKnownUid + 1L

    fun nextAlarmDelay(hasFallbackOrExtraFolders: Boolean, soonestWakeDelayMs: Long? = null): Long {
        val base = if (hasFallbackOrExtraFolders) FALLBACK_POLL_MS else HEARTBEAT_INTERVAL_MS
        val bounded = soonestWakeDelayMs?.coerceIn(INITIAL_BACKOFF_MS, base)
        return bounded ?: base
    }
}

class IdleService : Service() {
    private data class ActiveSession(val session: ImapSession, val path: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val activeSessions = ConcurrentHashMap<Long, ActiveSession>()
    private val wakeupSignals = ConcurrentHashMap<Long, Channel<Unit>>()
    private val waitingUntil = ConcurrentHashMap<Long, Long>()
    private val fallbackAccounts = ConcurrentHashMap.newKeySet<Long>()
    private val extraFolderAccounts = ConcurrentHashMap.newKeySet<Long>()
    private val resetBackoff = ConcurrentHashMap.newKeySet<Long>()
    private val syncDirty = ConcurrentHashMap<Long, AtomicBoolean>()
    private val syncJobs = ConcurrentHashMap<Long, Job>()
    private val networkAvailable = AtomicBoolean(true)
    private val lastNetwork = AtomicReference<Network?>(null)
    private var watcher: Job? = null
    private var networkRegistered = false

    @Volatile
    private var kept = 0

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = lastNetwork.getAndSet(network)
            val wasOffline = !networkAvailable.getAndSet(true)
            if (wasOffline || (previous != null && previous != network)) {
                reconnectAll("network-available")
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                val wasOffline = !networkAvailable.getAndSet(true)
                val previous = lastNetwork.getAndSet(network)
                if (wasOffline || (previous != null && previous != network)) {
                    reconnectAll("network-validated")
                }
            }
        }

        override fun onLost(network: Network) {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val active = connectivity.activeNetwork
            val caps = active?.let(connectivity::getNetworkCapabilities)
            val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            networkAvailable.set(online)
            if (online && active != lastNetwork.get()) {
                lastNetwork.set(active)
                reconnectAll("network-switched")
            } else if (!online) {
                lastNetwork.set(null)
                closeAllSessions()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeService = this
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val active = connectivity.activeNetwork
        lastNetwork.set(active)
        val caps = active?.let(connectivity::getNetworkCapabilities)
        networkAvailable.set(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
        try {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            networkRegistered = true
        } catch (_: Exception) {
            networkRegistered = false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enterForeground(kept)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val container = (application as MailApplication).container
        container.notifier.clearIdleRestartNeeded()
        if (watcher?.isActive != true) {
            watcher = scope.launch {
                container.accounts.accounts
                    .map { list -> list.filter { it.syncMode == SyncMode.IDLE && !it.needsReauth }.map { it.id }.toSet() }
                    .distinctUntilChanged()
                    .collect { ids ->
                        jobs.keys.filter { it !in ids }.forEach { id ->
                            jobs.remove(id)?.cancel()
                            cleanupAccount(id)
                        }
                        ids.forEach { id ->
                            if (jobs[id]?.isActive != true) {
                                jobs[id] = launch { keepAlive(id) }
                            }
                        }
                        kept = ids.size
                        if (ids.isEmpty() || !enterForeground(ids.size)) {
                            cancelAlarm()
                            stopSelf()
                        } else {
                            scheduleNextAlarm()
                        }
                    }
            }
        }
        if (intent?.action == ACTION_HEARTBEAT) {
            onHeartbeat()
        } else {
            scheduleNextAlarm()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (kept > 0) {
            (application as MailApplication).container.scheduler.enqueueImmediateSync()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        cancelAlarm()
        if (networkRegistered) {
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
            networkRegistered = false
        }
        closeAllSessions()
        scope.cancel()
        super.onDestroy()
    }

    internal fun onHeartbeat() {
        val lock = acquireWakeLock(IdlePolicy.WAKE_LOCK_TIMEOUT_MS)
        scope.launch {
            try {
                val container = (application as MailApplication).container
                val now = SystemClock.elapsedRealtime()
                waitingUntil.entries.forEach { (id, wakeAt) ->
                    if (now >= wakeAt - 5_000L) wakeupSignals[id]?.trySend(Unit)
                }
                val sessions = activeSessions.entries.toList()
                coroutineScope {
                    sessions.forEach { (accountId, active) ->
                        launch(Dispatchers.IO) {
                            try {
                                withTimeout(IdlePolicy.NOOP_TIMEOUT_MS) {
                                    active.session.noop(active.path)
                                }
                            } catch (_: Exception) {
                                Log.i(LOG_TAG, "IDLE heartbeat failed for account $accountId; resetting socket")
                                runCatching { active.session.close() }
                            }
                        }
                    }
                }
                sessions.forEach { (accountId, active) ->
                    container.db.accounts().get(accountId)?.let { account ->
                        updateExtraFolderTracking(container.db, account, active.path)
                    }
                }
                extraFolderAccounts.toList().forEach { accountId ->
                    if (jobs.containsKey(accountId)) triggerSync(accountId)
                }
                scheduleNextAlarm()
            } finally {
                releaseWakeLock(lock)
            }
        }
    }

    private fun reconnectAll(reason: String) {
        Log.i(LOG_TAG, "Reconnecting IDLE accounts: $reason")
        jobs.keys.forEach { id ->
            resetBackoff.add(id)
            wakeupSignals[id]?.trySend(Unit)
        }
        closeAllSessions()
    }

    private fun closeAllSessions() {
        activeSessions.values.forEach { runCatching { it.session.close() } }
    }

    private fun cleanupAccount(accountId: Long) {
        activeSessions.remove(accountId)?.let { runCatching { it.session.close() } }
        wakeupSignals.remove(accountId)?.close()
        waitingUntil.remove(accountId)
        fallbackAccounts.remove(accountId)
        extraFolderAccounts.remove(accountId)
        resetBackoff.remove(accountId)
        syncJobs.remove(accountId)?.cancel()
        syncDirty.remove(accountId)
    }

    private suspend fun keepAlive(accountId: Long) {
        val container = (application as MailApplication).container
        var backoff = IdlePolicy.INITIAL_BACKOFF_MS
        try {
            while (currentCoroutineContext().isActive) {
                if (resetBackoff.remove(accountId)) backoff = IdlePolicy.INITIAL_BACKOFF_MS
                if (!networkAvailable.get()) {
                    awaitWakeup(accountId, IdlePolicy.MAX_BACKOFF_MS)
                    continue
                }
                try {
                    val outcome = withWakeLock(IdlePolicy.WAKE_LOCK_TIMEOUT_MS) {
                        container.sync.syncAccount(accountId)
                    }
                    if (outcome == SyncOutcome.NeedsReauth) return
                    val account = container.db.accounts().get(accountId) ?: return
                    val credentials = container.accounts.credentialsFor(accountId) ?: throw MissingCredentialException(accountId)
                    val watchFolder = watchFolderFor(container.db, account)
                    val watchPath = watchFolder?.path ?: "INBOX"
                    val known = watchFolder?.highestUid ?: 0L
                    updateExtraFolderTracking(container.db, account, watchPath)
                    val endpoint = ServerEndpoint(account.imapHost, account.imapPort, account.imapSecurity)
                    val session = withContext(Dispatchers.IO) { container.connector.connect(endpoint, credentials) }
                    try {
                        val pushed = withContext(Dispatchers.IO) { session.capabilities().contains("IDLE") }
                        Log.i(LOG_TAG, "Real-time for account $accountId: server IDLE support = $pushed, folder = $watchPath")
                        if (!pushed) {
                            fallbackAccounts.add(accountId)
                            backoff = IdlePolicy.INITIAL_BACKOFF_MS
                            scheduleNextAlarm()
                            awaitWakeup(accountId, IdlePolicy.FALLBACK_POLL_MS)
                        } else {
                            fallbackAccounts.remove(accountId)
                            backoff = IdlePolicy.INITIAL_BACKOFF_MS
                            activeSessions[accountId] = ActiveSession(session, watchPath)
                            scheduleNextAlarm()
                            coroutineScope {
                                val waiting = async(Dispatchers.IO) {
                                    val status = session.open(watchPath)
                                    if (IdlePolicy.shouldSyncAfterOpen(status.uidNext, known)) {
                                        triggerSync(accountId)
                                    }
                                    session.idle(watchPath, heartbeatMillis = 0L) {
                                        triggerSync(accountId)
                                    }
                                }
                                try {
                                    waiting.await()
                                } catch (error: CancellationException) {
                                    runCatching { session.close() }
                                    throw error
                                }
                            }
                        }
                    } finally {
                        activeSessions.remove(accountId)
                        runCatching { session.close() }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: MissingCredentialException) {
                    container.sync.markMissingCredentials(accountId)
                    return
                } catch (_: Exception) {
                    if (resetBackoff.remove(accountId)) {
                        backoff = IdlePolicy.INITIAL_BACKOFF_MS
                        continue
                    }
                    awaitWakeup(accountId, backoff)
                    backoff = IdlePolicy.nextBackoff(backoff)
                }
            }
        } finally {
            cleanupAccount(accountId)
            val current = currentCoroutineContext()[Job]
            if (current != null) jobs.remove(accountId, current)
        }
    }

    private suspend fun watchFolderFor(db: MailDatabase, account: AccountEntity): FolderEntity? {
        val multi = Providers.byId(account.providerId).multiFolderVisibility
        if (multi) {
            db.folders().byRole(account.id, FolderRole.ALL)?.let { return it }
        }
        return db.folders().byRole(account.id, FolderRole.INBOX)
    }

    private suspend fun updateExtraFolderTracking(db: MailDatabase, account: AccountEntity, watchPath: String) {
        val multi = Providers.byId(account.providerId).multiFolderVisibility
        val notifiable = SyncPolicy.notifiableFolders(db.folders().forAccount(account.id), multi)
        val hasExtra = notifiable.any { it.path != watchPath && (!multi || it.role != FolderRole.INBOX) }
        if (hasExtra) extraFolderAccounts.add(account.id) else extraFolderAccounts.remove(account.id)
    }

    private fun triggerSync(accountId: Long) {
        val dirty = syncDirty.getOrPut(accountId) { AtomicBoolean(false) }
        dirty.set(true)
        if (syncJobs[accountId]?.isActive == true) return
        val initialLock = acquireWakeLock(IdlePolicy.WAKE_LOCK_TIMEOUT_MS)
        val container = (application as MailApplication).container
        syncJobs[accountId] = scope.launch {
            var lock: PowerManager.WakeLock? = initialLock
            try {
                while (dirty.getAndSet(false) && isActive) {
                    val activeLock = lock ?: acquireWakeLock(IdlePolicy.WAKE_LOCK_TIMEOUT_MS)
                    lock = null
                    var outcome = try {
                        container.sync.syncFast(accountId)
                    } finally {
                        releaseWakeLock(activeLock)
                    }
                    if (outcome is SyncOutcome.Failed) {
                        for (wait in IdlePolicy.SYNC_RETRY_DELAYS_MS) {
                            if (!isActive || !networkAvailable.get()) break
                            delay(wait)
                            outcome = withWakeLock(IdlePolicy.WAKE_LOCK_TIMEOUT_MS) {
                                container.sync.syncFast(accountId)
                            }
                            if (outcome !is SyncOutcome.Failed) break
                        }
                        if (outcome is SyncOutcome.Failed) {
                            container.scheduler.enqueueImmediateSync()
                        }
                    }
                }
            } finally {
                lock?.let(::releaseWakeLock)
            }
        }
    }

    private suspend fun awaitWakeup(accountId: Long, delayMs: Long) {
        val signal = wakeupSignals.getOrPut(accountId) { Channel(Channel.CONFLATED) }
        while (signal.tryReceive().isSuccess) {
        }
        val wakeAt = SystemClock.elapsedRealtime() + delayMs
        waitingUntil[accountId] = wakeAt
        scheduleNextAlarm()
        try {
            withTimeoutOrNull(delayMs) { signal.receive() }
        } finally {
            waitingUntil.remove(accountId)
        }
    }

    private fun scheduleNextAlarm() {
        val now = SystemClock.elapsedRealtime()
        val soonest = waitingUntil.values.minOfOrNull { (it - now).coerceAtLeast(IdlePolicy.INITIAL_BACKOFF_MS) }
        val delayMs = IdlePolicy.nextAlarmDelay(
            hasFallbackOrExtraFolders = fallbackAccounts.isNotEmpty() || extraFolderAccounts.isNotEmpty(),
            soonestWakeDelayMs = soonest,
        )
        val alarmManager = getSystemService(AlarmManager::class.java)
        val triggerAt = now + delayMs
        val pending = alarmPendingIntent()
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
        }
    }

    private fun cancelAlarm() {
        getSystemService(AlarmManager::class.java).cancel(alarmPendingIntent())
    }

    private fun alarmPendingIntent(): PendingIntent {
        val intent = Intent(this, IdleAlarmReceiver::class.java).setAction(ACTION_HEARTBEAT)
        return PendingIntent.getBroadcast(this, ALARM_REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun acquireWakeLock(timeoutMs: Long): PowerManager.WakeLock {
        val power = getSystemService(PowerManager::class.java)
        return power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            runCatching { acquire(timeoutMs) }
        }
    }

    private fun releaseWakeLock(lock: PowerManager.WakeLock) {
        runCatching { if (lock.isHeld) lock.release() }
    }

    private suspend fun <T> withWakeLock(timeoutMs: Long, block: suspend () -> T): T {
        val lock = acquireWakeLock(timeoutMs)
        return try {
            block()
        } finally {
            releaseWakeLock(lock)
        }
    }

    private fun enterForeground(accounts: Int): Boolean = try {
        startForeground(accounts)
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun startForeground(accounts: Int) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notify_channel_idle), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notify_idle_title))
            .setContentText(getString(R.string.notify_idle_text, accounts))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    companion object {
        @Volatile
        internal var activeService: IdleService? = null

        const val ACTION_HEARTBEAT = "app.dustbird.mail.action.IDLE_HEARTBEAT"
        private const val CHANNEL = "idle"
        private const val NOTIFICATION_ID = 7001
        private const val ALARM_REQUEST_CODE = 7101
        private const val WAKE_LOCK_TAG = "dustbird:idle"
        private const val LOG_TAG = "Dustbird"
    }
}

class IdleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != IdleService.ACTION_HEARTBEAT) return
        val active = IdleService.activeService
        if (active != null) {
            active.onHeartbeat()
            return
        }
        val started = IdleController(context).apply(true, IdleService.ACTION_HEARTBEAT)
        if (!started) {
            (context.applicationContext as MailApplication).container.scheduler.enqueueImmediateSync()
        }
    }
}

class IdleController(private val context: Context) {
    fun apply(enabled: Boolean, action: String? = null): Boolean {
        val intent = Intent(context, IdleService::class.java).apply {
            if (action != null) this.action = action
        }
        if (!enabled) {
            context.stopService(intent)
            return true
        }
        return try {
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
