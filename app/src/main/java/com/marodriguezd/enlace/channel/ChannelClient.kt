package com.marodriguezd.enlace.channel

import com.marodriguezd.enlace.presence.Heartbeat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

enum class ChannelState {
    UNCONFIGURED,
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    WAITING_TO_RECONNECT,
}

/**
 * The outbound channel: the app connects *out* to Astel's VM over Tailscale
 * and reconnects on its own with [BackoffPolicy] whenever the network drops.
 * The first frame after every connect is the auth frame (pairing token);
 * see docs/PROTOCOL.md. F1 carries heartbeats only — orders arrive in F2.
 */
class ChannelClient(
    private val deviceModel: String,
    private val appVersion: String,
    private val onState: (ChannelState, String) -> Unit,
    private val onMessage: (String) -> Unit,
) {

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var attempt = 0
    private var endpoint: String = ""
    private var tokenProvider: () -> String? = { null }

    fun start(endpoint: String, tokenProvider: () -> String?) {
        this.endpoint = endpoint
        this.tokenProvider = tokenProvider
        if (endpoint.isBlank()) {
            onState(ChannelState.UNCONFIGURED, "Sin endpoint configurado: modo presencia local")
            return
        }
        running = true
        attempt = 0
        connect()
    }

    fun stop() {
        running = false
        socket?.close(1000, "stop")
        socket = null
        onState(ChannelState.DISCONNECTED, "Canal detenido")
    }

    fun shutdown() {
        stop()
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }

    fun send(text: String): Boolean = socket?.send(text) ?: false

    private fun connect() {
        if (!running) return
        onState(ChannelState.CONNECTING, "Conectando con $endpoint")
        val request = Request.Builder().url(endpoint).build()
        socket = http.newWebSocket(request, Listener())
    }

    private fun scheduleReconnect(reason: String) {
        if (!running) return
        val delay = BackoffPolicy.delayMs(attempt)
        attempt += 1
        onState(
            ChannelState.WAITING_TO_RECONNECT,
            "$reason; nuevo intento en ${delay / 1000} s",
        )
        scheduler.schedule({ connect() }, delay, TimeUnit.MILLISECONDS)
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            attempt = 0
            onState(ChannelState.CONNECTED, "Canal conectado")
            val token = tokenProvider()
            if (token.isNullOrBlank()) {
                onState(ChannelState.CONNECTED, "Conectado sin token: el servidor rechazará la sesión")
            } else {
                webSocket.send(Heartbeat.buildAuthJson(token, deviceModel, appVersion))
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            onMessage(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            socket = null
            scheduleReconnect("Fallo de conexión: ${t.message ?: t.javaClass.simpleName}")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            socket = null
            if (code != 1000) {
                scheduleReconnect("Canal cerrado ($code $reason)")
            } else if (running) {
                scheduleReconnect("Canal cerrado")
            }
        }
    }
}
