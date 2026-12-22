package com.marodriguezd.enlace.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marodriguezd.enlace.BuildConfig
import com.marodriguezd.enlace.MainActivity
import com.marodriguezd.enlace.R
import com.marodriguezd.enlace.channel.ChannelClient
import com.marodriguezd.enlace.channel.ChannelState
import com.marodriguezd.enlace.channel.LivenessWatchdog
import com.marodriguezd.enlace.config.EnlaceConfig
import com.marodriguezd.enlace.config.TokenStore
import com.marodriguezd.enlace.presence.Heartbeat
import com.marodriguezd.enlace.presence.PresenceProbe
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * F1 foreground service: keeps the outbound channel alive and emits a
 * presence heartbeat every [HEARTBEAT_SECONDS] s. Stopping this service (or
 * revoking Shizuku, in F2) is Miguel's kill switch: it cuts everything.
 */
class EnlaceService : Service() {

    private var channel: ChannelClient? = null
    private var heartbeatExecutor: ScheduledExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceRunState.setShouldRun(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (channel != null) return START_STICKY

        startForegroundCompat(buildNotification("Enlace activo"))
        EnlaceState.state.value = EnlaceState.state.value.copy(running = true)
        EnlaceState.appendLog("Servicio iniciado")

        val config = EnlaceConfig(this)
        val tokenStore = TokenStore(this)
        val probe = PresenceProbe(this)

        if (config.keepAwake) acquireWakeLock()

        val client = ChannelClient(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            appVersion = BuildConfig.VERSION_NAME,
            onState = { state, detail ->
                EnlaceState.state.value = EnlaceState.state.value.copy(
                    channelState = state,
                    channelDetail = detail,
                )
                EnlaceState.appendLog(detail)
                notifyText(detail)
            },
            onMessage = { text ->
                // F1: messages are only recorded. Orders are F2 and will be
                // executed exclusively from the closed operation list.
                EnlaceState.appendLog("Mensaje recibido (F1: sin ejecutor): ${text.take(120)}")
            },
        )
        channel = client
        client.start(config.endpoint) { tokenStore.load() }

        val executor = Executors.newSingleThreadScheduledExecutor()
        heartbeatExecutor = executor
        executor.scheduleWithFixedDelay(
            {
                runCatching {
                    val snapshot = probe.snapshot()
                    val json = Heartbeat.buildJson(
                        snapshot = snapshot,
                        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                        appVersion = BuildConfig.VERSION_NAME,
                        timestampEpochMs = System.currentTimeMillis(),
                    )
                    val sent = client.send(json)
                    val now = System.currentTimeMillis()
                    val wasSilent = EnlaceState.state.value.serverSilent
                    val silent = client.isConnected && LivenessWatchdog.isPeerSilent(
                        lastInboundEpochMs = client.lastInboundEpochMs,
                        connectedSinceEpochMs = client.connectedSinceEpochMs,
                        nowEpochMs = now,
                    )
                    EnlaceState.state.value = EnlaceState.state.value.copy(
                        lastHeartbeatEpochMs = now,
                        lastSnapshot = snapshot,
                        lastInboundEpochMs = client.lastInboundEpochMs,
                        serverSilent = silent,
                    )
                    EnlaceState.appendLog(
                        if (sent) "Latido enviado" else "Latido registrado en local (sin canal)",
                    )
                    // Bidirectional stay-alive: a VM silent beyond the
                    // threshold is presumed stopped — flag it on the device
                    // and force a fresh connection.
                    if (silent) {
                        if (!wasSilent) {
                            EnlaceState.appendLog(
                                "Sin respuesta del servidor desde hace más de 5 min: " +
                                    "se presume parado; forzando reconexión",
                            )
                            notifyText("Servidor en silencio (>5 min): reconectando")
                        }
                        client.forceReconnect()
                    } else if (wasSilent) {
                        EnlaceState.appendLog("El servidor vuelve a responder")
                    }
                }.onFailure { EnlaceState.appendLog("Latido falló: ${it.message}") }
            },
            0,
            HEARTBEAT_SECONDS,
            TimeUnit.SECONDS,
        )
        return START_STICKY
    }

    override fun onDestroy() {
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null
        channel?.shutdown()
        channel = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        EnlaceState.state.value = ServiceState()
        EnlaceState.appendLog("Servicio detenido: todo cortado")
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        EnlaceState.appendLog("Wake lock de pasada activo")
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Enlace", NotificationManager.IMPORTANCE_LOW),
        )
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, EnlaceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_enlace)
            .setContentTitle("Enlace")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(0, "Detener", stop)
            .build()
    }

    private fun notifyText(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: SecurityException) {
            EnlaceState.appendLog("Sin permiso de notificaciones: ${e.message}")
        }
    }

    companion object {
        const val ACTION_START = "com.marodriguezd.enlace.action.START"
        const val ACTION_STOP = "com.marodriguezd.enlace.action.STOP"
        private const val CHANNEL_ID = "enlace_canal"
        private const val NOTIFICATION_ID = 1001
        private const val HEARTBEAT_SECONDS = 30L
        private const val WAKE_LOCK_TAG = "Enlace::PasadaWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        fun start(context: Context) {
            ServiceRunState.setShouldRun(context, true)
            ContextCompat.startForegroundService(
                context,
                Intent(context, EnlaceService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            ServiceRunState.setShouldRun(context, false)
            context.stopService(Intent(context, EnlaceService::class.java))
        }
    }
}
