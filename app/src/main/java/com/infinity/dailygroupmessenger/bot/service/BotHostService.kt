package com.infinity.dailygroupmessenger.bot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.infinity.dailygroupmessenger.bot.data.BotHostSettings
import com.infinity.dailygroupmessenger.bot.data.BotHostSettingsStore
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.data.windowAllows
import com.infinity.dailygroupmessenger.bot.data.HeartbeatMode
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import com.infinity.dailygroupmessenger.bot.runtime.NetworkMonitor
import com.infinity.dailygroupmessenger.bot.runtime.WakeLockPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * One shared foreground service hosting every active bot (Python + native) under a single silent
 * notification. Uses the `specialUse` foreground-service type so Android 15+ never applies the
 * 6-hour `dataSync` cap to a 24/7 personal bot host.
 */
class BotHostService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var networkMonitor: NetworkMonitor
    private var observer: Job? = null
    private var policyJob: Job? = null
    private var foregroundStarted = false

    // Doze resilience: optional CPU wake-lock + keep-alive heartbeat alarm.
    private var wakeLock: PowerManager.WakeLock? = null
    private val charging = MutableStateFlow(false)
    private var powerReceiver: BroadcastReceiver? = null
    private var scheduledHeartbeat: HeartbeatMode? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        networkMonitor = NetworkMonitor(applicationContext)
        networkMonitor.start { BotManager.notifyNetworkAvailable() }
        registerPowerReceiver()
        val settingsFlow = BotHostSettingsStore.get(applicationContext).settings
        policyJob = scope.launch {
            combine(BotManager.runningCount, settingsFlow, charging) { count, settings, plugged ->
                Triple(count, settings, plugged)
            }.collect { (count, settings, plugged) -> applyPolicy(count, settings, plugged) }
        }
        observer = scope.launch {
            BotManager.runningCount.collect { count ->
                if (!foregroundStarted) return@collect
                if (count <= 0) {
                    stopSelf()
                } else {
                    updateNotification()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            BotManager.stopAll()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundInternal()
        // Only the bots this start was requested for (single start, window edge, boot). A null intent
        // (sticky recreation) or a bare resume tap restores just the boot-eligible bots; it never
        // starts "every enabled bot".
        startBots(intent?.getStringArrayExtra(EXTRA_BOT_IDS))
        if (BotManager.runningCount.value <= 0) {
            stopSelf()
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        // Defensive: if the OS ever applies a foreground-service timeout, stop cleanly instead of
        // letting RemoteServiceException crash the app.
        BotManager.stopAll()
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        stopSelf(startId)
    }

    private fun startBots(requestedIds: Array<String>?) {
        val bots = BotStore(applicationContext).loadBots()
        val toStart = if (!requestedIds.isNullOrEmpty()) {
            val wanted = requestedIds.toSet()
            bots.filter { it.id in wanted && it.enabled }
        } else {
            bots.filter { bootEligible(it) }
        }
        toStart.forEach { bot -> BotManager.start(applicationContext, bot) }
    }

    private fun foregroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

    private fun startForegroundInternal() {
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(),
            foregroundServiceType()
        )
        foregroundStarted = true
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(),
            foregroundServiceType()
        )
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            STOP_ALL_REQUEST_CODE,
            Intent(this, BotHostService::class.java).apply { action = ACTION_STOP_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Bot Host Active")
            .setContentText(BotManager.statusSummary())
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_dialog_email, "Stop All", stopIntent)
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Bot Host",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        networkMonitor.stop()
        observer?.cancel()
        policyJob?.cancel()
        // Always give back the CPU lock and the alarm, whatever the reason we are going away.
        releaseWakeLock()
        cancelHeartbeat()
        powerReceiver?.let { runCatching { unregisterReceiver(it) } }
        powerReceiver = null
        scope.cancel()
        super.onDestroy()
    }

    /** Re-evaluates the heartbeat alarm and wake-lock from the current bot count, settings and power state. */
    private fun applyPolicy(count: Int, settings: BotHostSettings, plugged: Boolean) {
        if (WakeLockPolicy.shouldHold(settings.wakeLock, plugged, count)) acquireWakeLock() else releaseWakeLock()

        val wanted = if (count > 0 && settings.heartbeat != HeartbeatMode.OFF) settings.heartbeat else null
        if (wanted == null) {
            cancelHeartbeat()
        } else if (wanted != scheduledHeartbeat) {
            BotHeartbeat.schedule(applicationContext, wanted)
            scheduledHeartbeat = wanted
        }
    }

    private fun cancelHeartbeat() {
        runCatching { BotHeartbeat.cancel(applicationContext) }
        scheduledHeartbeat = null
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger:BotHost")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (!lock.isHeld) lock.acquire()
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) runCatching { lock.release() }
    }

    private fun registerPowerReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> charging.value = true
                    Intent.ACTION_POWER_DISCONNECTED -> charging.value = false
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        // Sticky battery broadcast gives the initial plugged state without waiting for a change.
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        charging.value = WakeLockPolicy.isPlugged(sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        powerReceiver = receiver
    }

    companion object {
        const val CHANNEL_ID = "bot_host_channel"
        const val NOTIF_ID = 4302
        const val ACTION_STOP_ALL = "com.infinity.dailygroupmessenger.ACTION_STOP_ALL"
        const val STOP_ALL_REQUEST_CODE = 43021
        const val ACTION_START = "com.infinity.dailygroupmessenger.ACTION_START_BOT_HOST"

        const val EXTRA_BOT_IDS = "com.infinity.dailygroupmessenger.EXTRA_BOT_IDS"

        /** Boot / resume policy: a windowed bot runs inside its window, the others follow auto-start. */
        fun bootEligible(bot: com.infinity.dailygroupmessenger.bot.model.BotConfig): Boolean =
            bot.enabled && (if (bot.window != null) bot.windowAllows() else bot.autoStartOnBoot)

        /**
         * Starts the host service for [botIds] only (empty = boot-eligible bots). Returns false, after
         * logging, when Android refuses the foreground start.
         */
        fun start(context: android.content.Context, botIds: List<String> = emptyList()): Boolean {
            val intent = Intent(context, BotHostService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BOT_IDS, botIds.toTypedArray())
            }
            return try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                android.util.Log.w("BotHostService", "Could not start the bot host: ${e.javaClass.simpleName}")
                false
            }
        }
    }
}
