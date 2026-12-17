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
import com.infinity.dailygroupmessenger.bot.BotApiSender
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.model.BotConfig
import com.infinity.dailygroupmessenger.receiver.DailyAlarmReceiver
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler
import com.infinity.dailygroupmessenger.scheduler.ScheduleCalculator
import com.infinity.dailygroupmessenger.tdlib.AccountLocks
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

/**
 * Background worker for Telegram Bot API bots (backend host). Receives a bot id + run day from the
 * alarm receiver and sends the bot's daily message(s) through the Bot API.
 */
class BotWorkerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val botId = intent?.getStringExtra(DailyAlarmReceiver.EXTRA_BOT_ID).orEmpty()
        val runDay = intent?.getStringExtra(DailyAlarmReceiver.EXTRA_RUN_DAY)?.ifBlank { LocalDate.now().toString() }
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
            buildNotification("Sending scheduled bot messages..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        if (botId.isBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        activeJobs.incrementAndGet()
        scope.launch {
            try {
                executeBot(botId, runDay, manual)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ConfigStore(applicationContext).appendLog("System", "Bot sender crashed: ${e.message}", "ERROR")
            } finally {
                if (activeJobs.decrementAndGet() <= 0) {
                    stopSelf(startId)
                }
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun executeBot(botId: String, runDay: String, manual: Boolean) {
        val store = ConfigStore(applicationContext)
        val scheduler = AlarmScheduler(applicationContext)
        val bot = store.loadConfig().bots.firstOrNull { it.id == botId }
        if (bot == null) {
            store.appendLog("System", "Unknown bot: $botId", "ERROR")
            return
        }

        val mutex = AccountLocks.of(botId)
        val deadline = System.currentTimeMillis() + LOCK_WAIT_MS
        var locked = mutex.tryLock()
        while (!locked && System.currentTimeMillis() < deadline) {
            delay(1_000L)
            locked = mutex.tryLock()
        }
        if (!locked) {
            store.appendLog(bot.name, "Bot is busy (previous run in progress).", "WARN")
            if (!manual) scheduler.scheduleRetryBot(botId, runDay, System.currentTimeMillis() + RETRY_DELAY_MS)
            return
        }
        try {
            runBot(store, scheduler, botId, runDay, manual, bot)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun runBot(
        store: ConfigStore,
        scheduler: AlarmScheduler,
        botId: String,
        runDay: String,
        manual: Boolean,
        bot: BotConfig
    ) {
        if (!manual) {
            if (store.loadConfig().paused || !bot.enabled || bot.token.isBlank() || bot.chatIds.isEmpty()) {
                store.appendLog(bot.name, "Skipped: scheduler paused, bot disabled or not configured.")
                scheduler.scheduleNextBot(botId)
                return
            }
            val state = store.loadStates()[botId]
            if (state?.lastSentDay == runDay) {
                store.appendLog(bot.name, "Skipped: already sent for $runDay.")
                scheduler.scheduleNextBot(botId)
                return
            }
        }

        val text = ScheduleCalculator.expandMessageTemplate(bot.message, ZonedDateTime.now())
        // The wake lock must be held while the HTTP requests and inter-chat delays run, not after them.
        val wakeMs = ((bot.chatIds.size * (bot.maxDelayBetweenChatsSec + 15L) + 240L) * 1000L)
            .coerceIn(5 * 60_000L, 3 * 60 * 60_000L)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger::BotWakeLock")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(wakeMs)

        try {
            val sender = BotApiSender()
            val result = sender.sendToChats(
                token = bot.token,
                chatIds = bot.chatIds,
                message = text,
                minDelaySec = bot.minDelayBetweenChatsSec,
                maxDelaySec = bot.maxDelayBetweenChatsSec,
                shuffle = bot.shuffleChats,
                onLog = { level, logText -> store.appendLog(bot.name, logText, level) }
            )
            if (result.delivered > 0) {
                store.updateState(botId) {
                    it.copy(
                        lastSentDay = runDay,
                        lastSentEpochMs = System.currentTimeMillis(),
                        lastSentOk = result.delivered,
                        lastSentFailed = result.failed,
                        retryCount = 0,
                        plannedDay = null,
                        plannedEpochMs = null
                    )
                }
                scheduler.scheduleNextBot(botId)
            } else {
                retryOrGiveUpBot(store, scheduler, botId, bot.name, runDay, "Nothing was delivered", result.failed)
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun retryOrGiveUpBot(
        store: ConfigStore,
        scheduler: AlarmScheduler,
        botId: String,
        botName: String,
        runDay: String,
        reason: String,
        failedCount: Int
    ) {
        val attempt = (store.loadStates()[botId]?.retryCount ?: 0) + 1
        if (attempt <= MAX_RETRIES) {
            store.updateState(botId) { it.copy(retryCount = attempt) }
            scheduler.scheduleRetryBot(botId, runDay, System.currentTimeMillis() + RETRY_DELAY_MS)
            store.appendLog(botName, "$reason; retry $attempt/$MAX_RETRIES in ${RETRY_DELAY_MS / 60_000} min.", "WARN")
        } else {
            // Mark the day as handled so the scheduler does not start another retry cycle inside the same window.
            store.updateState(botId) {
                it.copy(
                    lastSentDay = runDay,
                    lastSentEpochMs = System.currentTimeMillis(),
                    lastSentOk = 0,
                    lastSentFailed = failedCount,
                    retryCount = 0,
                    plannedDay = null,
                    plannedEpochMs = null
                )
            }
            store.appendLog(botName, "$reason; giving up for $runDay.", "ERROR")
            scheduler.scheduleNextBot(botId)
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Daily Group Messenger Runner",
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
        private const val CHANNEL_ID = "daily_messenger_bot_runner"
        private const val NOTIF_ID = 4202
        private const val MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 15 * 60_000L
        private const val LOCK_WAIT_MS = 10 * 60_000L
    }
}
