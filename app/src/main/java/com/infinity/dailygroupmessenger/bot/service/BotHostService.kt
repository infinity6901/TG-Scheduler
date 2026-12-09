package com.infinity.dailygroupmessenger.bot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import com.infinity.dailygroupmessenger.bot.runtime.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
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
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        networkMonitor = NetworkMonitor(applicationContext)
        networkMonitor.start { BotManager.notifyNetworkAvailable() }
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
        startBots()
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

    private fun startBots() {
        val store = BotStore(applicationContext)
        store.loadBots()
            .filter { it.enabled }
            .forEach { bot -> BotManager.start(applicationContext, bot) }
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
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "bot_host_channel"
        const val NOTIF_ID = 4302
        const val ACTION_STOP_ALL = "com.infinity.dailygroupmessenger.ACTION_STOP_ALL"
        const val STOP_ALL_REQUEST_CODE = 43021
        const val ACTION_START = "com.infinity.dailygroupmessenger.ACTION_START_BOT_HOST"

        fun start(context: android.content.Context) {
            val intent = Intent(context, BotHostService::class.java).apply { action = ACTION_START }
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
