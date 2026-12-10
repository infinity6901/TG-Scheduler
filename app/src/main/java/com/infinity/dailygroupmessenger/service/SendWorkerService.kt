package com.infinity.dailygroupmessenger.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.receiver.DailyAlarmReceiver
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler
import com.infinity.dailygroupmessenger.scheduler.ScheduleCalculator
import com.infinity.dailygroupmessenger.tdlib.AccountLocks
import com.infinity.dailygroupmessenger.tdlib.TdAccountSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger

class SendWorkerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val accountId = intent?.getStringExtra(DailyAlarmReceiver.EXTRA_ACCOUNT_ID)
        val runDay = intent?.getStringExtra(DailyAlarmReceiver.EXTRA_RUN_DAY)
            ?.ifBlank { LocalDate.now().toString() }
            ?: LocalDate.now().toString()
        val manual = intent?.getBooleanExtra(DailyAlarmReceiver.EXTRA_MANUAL, false) ?: false

        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification("Sending scheduled daily messages..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        if (accountId.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        activeJobs.incrementAndGet()
        scope.launch {
            try {
                executeForAccount(accountId, runDay, manual)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ConfigStore(applicationContext).appendLog("System", "Sender crashed: ${e.message}", "ERROR")
            } finally {
                if (activeJobs.decrementAndGet() <= 0) {
                    stopSelf()
                }
            }
        }

        return START_NOT_STICKY
    }

    /** Serializes on the per-account lock so login/logout and sends never share a TDLib directory. */
    private suspend fun executeForAccount(accountId: String, runDay: String, manual: Boolean) {
        val store = ConfigStore(applicationContext)
        val scheduler = AlarmScheduler(applicationContext)
        val name = store.loadConfig().accounts.firstOrNull { it.id == accountId }?.name ?: return

        val mutex = AccountLocks.of(accountId)
        // Ask a running channel forwarder to close its client and hand the account over.
        AccountLocks.requestYield(accountId)
        try {
            val deadline = System.currentTimeMillis() + LOCK_WAIT_MS
            var locked = mutex.tryLock()
            while (!locked && System.currentTimeMillis() < deadline) {
                delay(1_000L)
                locked = mutex.tryLock()
            }
            if (!locked) {
                store.appendLog(name, "Account is busy (login in progress).", "WARN")
                if (!manual) retryOrGiveUp(store, scheduler, accountId, name, runDay, "Account busy", failedCount = 0)
                return
            }
            try {
                runLocked(store, scheduler, accountId, runDay, manual)
            } finally {
                mutex.unlock()
            }
        } finally {
            AccountLocks.releaseYield(accountId)
        }
    }

    private suspend fun runLocked(
        store: ConfigStore,
        scheduler: AlarmScheduler,
        accountId: String,
        runDay: String,
        manual: Boolean
    ) {
        val cfg = store.loadConfig()
        val acc = cfg.accounts.firstOrNull { it.id == accountId } ?: return
        val state = store.loadStates()[accountId]

        if (!manual) {
            if (cfg.paused || !acc.enabled || !acc.authorized) {
                store.appendLog(acc.name, "Skipped: scheduler paused, account disabled or logged out.")
                scheduler.scheduleNextForAccount(accountId)
                return
            }
            if (state?.lastSentDay == runDay) {
                store.appendLog(acc.name, "Skipped: already sent for $runDay.")
                scheduler.scheduleNextForAccount(accountId)
                return
            }
        }

        val apiId = if (acc.apiId != 0) acc.apiId else cfg.defaultApiId
        val apiHash = acc.apiHash.ifBlank { cfg.defaultApiHash }
        val rawMessage = acc.messageOverride?.takeIf { it.isNotBlank() } ?: cfg.message
        val baseGroups = acc.groupsOverride?.takeIf { it.isNotEmpty() } ?: cfg.groups
        val shuffle = acc.shuffleGroupsOverride ?: cfg.shuffleGroups
        val groups = if (shuffle) baseGroups.shuffled() else baseGroups

        if (apiId == 0 || apiHash.isBlank()) {
            store.appendLog(acc.name, "Missing API ID or API Hash; skipping $runDay.", "ERROR")
            if (!manual) markDayDone(store, accountId, runDay, ok = 0, failed = 0)
            scheduler.scheduleNextForAccount(accountId)
            return
        }
        if (rawMessage.isBlank() || groups.isEmpty()) {
            store.appendLog(acc.name, "No message or groups configured; skipping $runDay.", "WARN")
            if (!manual) markDayDone(store, accountId, runDay, ok = 0, failed = 0)
            scheduler.scheduleNextForAccount(accountId)
            return
        }

        val message = ScheduleCalculator.expandMessageTemplate(rawMessage, ZonedDateTime.now())

        // Wake lock sized to the run: per-group delay + confirmation wait + connect/close slack.
        val wakeMs = ((groups.size * (cfg.maxDelayBetweenGroupsSec + 15L) + 240L) * 1000L)
            .coerceIn(5 * 60_000L, 3 * 60 * 60_000L)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger::SendWakeLock")
        wakeLock.acquire(wakeMs)

        var retryReason: String? = null
        var failedCount = 0
        var session: TdAccountSession? = null
        try {
            // Created inside the try so a Keystore/IO failure is retried instead of ending the daily chain.
            val s = TdAccountSession(
                baseDir = store.tdlibDirFor(acc.id),
                apiId = apiId,
                apiHash = apiHash,
                dbEncryptionKey = store.getOrCreateDbKey(acc.id, acc.name)
            )
            session = s
            s.start()
            if (!s.waitUntilReady()) {
                if (s.needsLogin()) {
                    store.updateConfig { c ->
                        c.copy(accounts = c.accounts.map {
                            if (it.id == accountId) it.copy(authorized = false, displayUser = "") else it
                        })
                    }
                    store.appendLog(acc.name, "Telegram session is no longer valid; please log in again.", "ERROR")
                } else {
                    retryReason = "Could not connect to Telegram"
                }
                return
            }

            val summary = s.sendToGroups(
                groups = groups,
                message = message,
                minDelaySec = cfg.minDelayBetweenGroupsSec,
                maxDelaySec = cfg.maxDelayBetweenGroupsSec,
                onLog = { level, text -> store.appendLog(acc.name, text, level) }
            )
            failedCount = summary.failed

            val anySent = summary.delivered + summary.unconfirmed > 0
            store.appendLog(
                acc.name,
                "Run finished: delivered=${summary.delivered}, failed=${summary.failed}, unconfirmed=${summary.unconfirmed}"
            )
            if (anySent) {
                markDayDone(store, accountId, runDay, ok = summary.delivered, failed = summary.failed)
            } else {
                retryReason = "Nothing was delivered"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.appendLog(acc.name, "Run failed: ${e.message}", "ERROR")
            retryReason = "Unexpected error"
        } finally {
            withContext(NonCancellable) {
                runCatching { session?.close() }
                if (wakeLock.isHeld) wakeLock.release()
            }
            val reason = retryReason
            if (reason != null && !manual) {
                retryOrGiveUp(store, scheduler, accountId, acc.name, runDay, reason, failedCount)
            } else {
                scheduler.scheduleNextForAccount(accountId)
            }
        }
    }

    /** A day only counts as "sent" when at least one message went out; otherwise retry a few times. */
    private fun retryOrGiveUp(
        store: ConfigStore,
        scheduler: AlarmScheduler,
        accountId: String,
        accountName: String,
        runDay: String,
        reason: String,
        failedCount: Int
    ) {
        val attempt = (store.loadStates()[accountId]?.retryCount ?: 0) + 1
        if (attempt <= MAX_RETRIES) {
            store.updateState(accountId) { it.copy(retryCount = attempt) }
            scheduler.scheduleRetry(accountId, runDay, System.currentTimeMillis() + RETRY_DELAY_MS)
            store.appendLog(
                accountName,
                "$reason; retry $attempt/$MAX_RETRIES in ${RETRY_DELAY_MS / 60_000} min.",
                "WARN"
            )
        } else {
            markDayDone(store, accountId, runDay, ok = 0, failed = failedCount)
            store.appendLog(accountName, "$reason; giving up for $runDay.", "ERROR")
            scheduler.scheduleNextForAccount(accountId)
        }
    }

    private fun markDayDone(store: ConfigStore, accountId: String, runDay: String, ok: Int, failed: Int) {
        store.updateState(accountId) {
            it.copy(
                lastSentDay = runDay,
                lastSentEpochMs = System.currentTimeMillis(),
                lastSentOk = ok,
                lastSentFailed = failed,
                retryCount = 0,
                plannedDay = null,
                plannedEpochMs = null
            )
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Daily Messenger Runner",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Daily Group Messenger")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "daily_messenger_runner"
        private const val NOTIF_ID = 4101
        private const val MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 15 * 60_000L
        private const val LOCK_WAIT_MS = 10 * 60_000L
    }
}
