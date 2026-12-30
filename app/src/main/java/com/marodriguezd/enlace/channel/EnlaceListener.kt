package com.marodriguezd.enlace.channel

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** Listener lifecycle, for the status UI. */
enum class ListenerState {
    STOPPED,
    NO_TAILNET,
    LISTENING,
}

/**
 * The inverted channel (docs/PROTOCOL.md): the app is the server. This
 * listener wraps [MiniWsServer] with the protocol rules — the first
 * frame of a connection must authenticate with a per-counterpart token,
 * presence is pushed to authenticated sessions, and a
 * `presence_request` is answered on the spot. It binds only to the
 * address it is told (the phone's Tailscale address, discovered by the
 * service; never 0.0.0.0).
 */
class EnlaceListener(
    private val counterpartTokens: () -> Map<String, String>,
    private val onEvent: (String) -> Unit,
    private val onPresenceRequest: (Session) -> Unit,
    private val onOrder: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onUpload: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onUploadBinary: (Session, ByteArray) -> Unit = { _, _ -> },
    private val onDownload: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onFetch: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onBatch: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onBatchStatus: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onSyncHistory: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onBridge: (Session, org.json.JSONObject) -> Unit = { _, _ -> },
    private val onSessionClosed: (Session) -> Unit = {},
) {

    class Session internal constructor(val conn: MiniWsServer.Connection) {
        @Volatile var counterpart: String? = null
        val connectedAtMs: Long = System.currentTimeMillis()

        @Volatile var lastInboundMs: Long = 0L

        fun send(text: String) = conn.send(text)

        fun sendBinary(payload: ByteArray) = conn.sendBinary(payload)

        /** Liveness probe (S1): the service pings quiet sessions. */
        fun sendPing() = conn.sendPing()
    }

    private val sessions = ConcurrentHashMap<MiniWsServer.Connection, Session>()
    private val server = MiniWsServer(expectedPath = WS_PATH, handler = Handler())

    @Volatile var boundAddress: String? = null
        private set

    val isRunning: Boolean get() = server.isRunning

    /** Starts on [address]:[port] (the service uses the protocol port). */
    fun start(address: String, port: Int = PORT): Int {
        val actualPort = server.start(InetAddress.getByName(address), port)
        boundAddress = address
        onEvent("Oyente activo en ws://$address:$actualPort$WS_PATH (solo Tailscale)")
        return actualPort
    }

    fun stop() {
        server.stop()
        sessions.clear()
        boundAddress = null
    }

    fun authenticatedSessions(): List<Session> =
        sessions.values.filter { it.counterpart != null }

    fun connectedCounterparts(): List<String> =
        authenticatedSessions().mapNotNull { it.counterpart }.distinct().sorted()

    /** Pushes [json] to every authenticated session; returns how many got it. */
    fun broadcastPresence(json: String): Int {
        val targets = authenticatedSessions()
        targets.forEach { it.send(json) }
        return targets.size
    }

    /**
     * (lastInboundMs, connectedSinceMs) aggregated over authenticated
     * sessions for the stay-alive watchdog; (0, 0) when there is no
     * session — absence of a client is not silence, see PROTOCOL.md.
     */
    fun aggregateInbound(): Pair<Long, Long> {
        val auth = authenticatedSessions()
        if (auth.isEmpty()) return 0L to 0L
        return (auth.maxOf { it.lastInboundMs }) to (auth.minOf { it.connectedAtMs })
    }

    /** Closes connections that never authenticated within [timeoutMs]. */
    fun closeStaleUnauthenticated(nowMs: Long, timeoutMs: Long) {
        sessions.values
            .filter { it.counterpart == null && nowMs - it.connectedAtMs > timeoutMs }
            .forEach {
                onEvent("Conexión sin autenticar expirada (${it.conn.remoteAddress})")
                it.conn.close(1008, "auth timeout")
            }
    }

    private inner class Handler : MiniWsServer.Handler {
        override fun onOpen(conn: MiniWsServer.Connection) {
            // F5: cap simultaneous sessions so a reconnect storm cannot
            // consume the phone unboundedly.
            if (sessions.size >= MAX_SESSIONS) {
                onEvent("Sesión rechazada por exceso de sesiones (${conn.remoteAddress})")
                conn.close(1013, "too many sessions")
                return
            }
            sessions[conn] = Session(conn)
            onEvent("Conexión entrante desde ${conn.remoteAddress} (sin autenticar)")
        }

        override fun onActivity(conn: MiniWsServer.Connection) {
            sessions[conn]?.lastInboundMs = System.currentTimeMillis()
        }

        override fun onMessage(conn: MiniWsServer.Connection, text: String) {
            val session = sessions[conn] ?: return
            session.lastInboundMs = System.currentTimeMillis()
            val frame = runCatching { JSONObject(text) }.getOrNull()
            val type = frame?.optString("type")
            if (session.counterpart == null) {
                val name = if (type == "auth") {
                    CounterpartAuth.authenticate(
                        frame.optString("token"),
                        counterpartTokens(),
                    )
                } else {
                    null
                }
                if (name == null) {
                    onEvent("Autenticación rechazada desde ${conn.remoteAddress}")
                    conn.close(1008, "auth")
                } else {
                    session.counterpart = name
                    onEvent("Contraparte conectada: $name (${conn.remoteAddress})")
                }
                return
            }
            when (type) {
                "presence_request" -> onPresenceRequest(session)
                // F2: orders go to the executor, which enforces the
                // closed list and records every attempt in the history.
                "order" -> frame?.let { onOrder(session, it) }
                // F2 piece 2: APK uploads in chunks (UploadManager).
                "upload_start", "upload_chunk", "upload_finish", "upload_status" ->
                    frame?.let { onUpload(session, it) }
                // F2 piece 3: downloads (screenshot images) are pulled.
                "download_start" -> frame?.let { onDownload(session, it) }
                // fetch_batch (29 Dec 2026): the many-files pull.
                "fetch_start", "fetch_ack" -> frame?.let { onFetch(session, it) }
                // Piel TS (P2): batches, their status, history sync.
                "batch" -> frame?.let { onBatch(session, it) }
                "batch_status" -> frame?.let { onBatchStatus(session, it) }
                "sync_history" -> frame?.let { onSyncHistory(session, it) }
                // Stream bridges (general mechanism, named uses):
                // the runner's VM-service tunnel rides these frames.
                "bridge_open", "bridge_data", "bridge_ack", "bridge_close" ->
                    frame?.let { onBridge(session, it) }
                else -> onEvent(
                    "Mensaje de ${session.counterpart}: ${text.take(120)}",
                )
            }
        }

        override fun onBinaryMessage(conn: MiniWsServer.Connection, payload: ByteArray) {
            val session = sessions[conn] ?: return
            session.lastInboundMs = System.currentTimeMillis()
            // Same discipline as text: nothing before authentication.
            if (session.counterpart == null) {
                onEvent("Trama binaria sin autenticar desde ${conn.remoteAddress}")
                conn.close(1008, "auth")
                return
            }
            onUploadBinary(session, payload)
        }

        override fun onClose(conn: MiniWsServer.Connection, code: Int, reason: String) {
            val session = sessions.remove(conn) ?: return
            val who = session.counterpart
            onEvent(
                if (who != null) {
                    "Contraparte desconectada: $who"
                } else {
                    "Conexión cerrada (${conn.remoteAddress}, código $code)"
                },
            )
            onSessionClosed(session)
        }
    }

    companion object {
        const val PORT = 8787
        const val WS_PATH = "/enlace"
        const val MAX_SESSIONS = 16
    }
}
