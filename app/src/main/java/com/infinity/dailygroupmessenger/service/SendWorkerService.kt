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
import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.model.AccountState
import com.infinity.dailygroupmessenger.model.AppConfig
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

    private data class SendPlan(
        val apiId: Int,
        val apiHash: String,
        val groups: List<String>,
        val message: String
    )

    private data class RunRequest(
        val store: ConfigStore,
        val scheduler: AlarmScheduler,
        val accountId: String,
        val runDay: String,
        val manual: Boolean,
        val config: AppConfig,
        val account: AccountConfig,
        val previousState: AccountState?
    )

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

        // Bridge the gap between the alarm and the job's own wake lock (config load, waiting for the
        // account lock, TDLib start). Timed, so it can never leak.
        (getSystemService(android.content.Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger::StartupWakeLock")
            .acquire(660_000L)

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
                    // startId: a start that arrived meanwhile keeps the service alive.
                    stopSelf(startId)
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
        val request = RunRequest(store, scheduler, accountId, runDay, manual, cfg, acc, store.loadStates()[accountId])

        if (skipScheduledRun(request)) return
        val plan = createSendPlan(request) ?: return
        val groups = plan.groups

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
                apiId = plan.apiId,
                apiHash = plan.apiHash,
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
                message = plan.message,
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

    private fun skipScheduledRun(request: RunRequest): Boolean {
        if (request.manual) return false
        val reason = when {
            request.config.paused || !request.account.enabled || !request.account.authorized ->
                "Skipped: scheduler paused, account disabled or logged out."
            request.previousState?.lastSentDay == request.runDay -> "Skipped: already sent for ${request.runDay}."
            else -> return false
        }
        request.store.appendLog(request.account.name, reason)
        request.scheduler.scheduleNextForAccount(request.accountId)
        return true
    }

    private fun createSendPlan(request: RunRequest): SendPlan? {
        val store = request.store
        val scheduler = request.scheduler
        val account = request.account
        val apiId = account.apiId.takeIf { it != 0 } ?: request.config.defaultApiId
        val apiHash = account.apiHash.ifBlank { request.config.defaultApiHash }
        val rawMessage = account.messageOverride?.takeIf { it.isNotBlank() } ?: request.config.message
        val baseGroups = account.groupsOverride?.takeIf { it.isNotEmpty() } ?: request.config.groups
        val shouldShuffle = account.shuffleGroupsOverride ?: request.config.shuffleGroups
        val groups = if (shouldShuffle) baseGroups.shuffled() else baseGroups
        val invalidReason = when {
            apiId == 0 || apiHash.isBlank() -> "Missing API ID or API Hash; skipping ${request.runDay}."
            rawMessage.isBlank() || groups.isEmpty() -> "No message or groups configured; skipping ${request.runDay}."
            else -> null
        }
        if (invalidReason != null) {
            store.appendLog(account.name, invalidReason, if (apiId == 0 || apiHash.isBlank()) "ERROR" else "WARN")
            if (!request.manual) markDayDone(store, request.accountId, request.runDay, ok = 0, failed = 0)
            scheduler.scheduleNextForAccount(request.accountId)
            return null
        }
        val message = ScheduleCalculator.expandMessageTemplate(rawMessage, ZonedDateTime.now())
        return SendPlan(apiId, apiHash, groups, message)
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
