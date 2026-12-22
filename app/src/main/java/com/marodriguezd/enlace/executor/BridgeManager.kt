package com.marodriguezd.enlace.executor

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * The general stream-bridge mechanism (design principle, 22 dic
 * 2026: generality lives in the mechanism; each concrete use enters
 * with its own name and rails — like Buddy's generic protocol with
 * named tools).
 *
 * A bridge is a bidirectional byte stream between the client and a
 * loopback endpoint **on the phone**, opened through `bridge_open`
 * with a named use from the catalog's `bridges` section. The
 * mechanism is parameterized by two pieces each use fixes:
 *
 * - a **resolver**: from the use's arguments to the concrete
 *   loopback port. The client never names a host or a port.
 * - a **verifier**: the endpoint must prove it speaks the expected
 *   protocol before a single byte is bridged.
 *
 * The first (and so far only) use is [USE_VM_SERVICE_TUNNEL]: the
 * Dart VM service of a fleet package's process — the wire the
 * Flutter test runner used to get from `adb forward`. Frames are
 * windowed (`bridge_ack` cumulative `upto`, [WINDOW] chunks max in
 * flight), one bridge per session, idle bridges are swept, and
 * every open and close lands in the visible [OperationHistory].
 *
 * Transport and resolution sit behind interfaces: unit-testable
 * with fakes, no Android types here.
 */
class BridgeManager(
    private val history: OperationHistory,
    private val shizukuReady: () -> Boolean,
    private val resolver: VmServiceResolver,
    private val connector: BridgeConnector,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {

    /** One live connection to a loopback endpoint. */
    interface Endpoint {
        val input: InputStream
        val output: OutputStream
        fun close()
    }

    /** Opens the byte transport to a resolved loopback endpoint. */
    fun interface BridgeConnector {
        fun connect(host: String, port: Int): Endpoint
    }

    private class Bridge(
        val id: String,
        val session: Any,
        val use: String,
        val packageName: String,
        val host: String,
        val port: Int,
        val counterpart: String,
        val endpoint: Endpoint,
        val send: (String) -> Unit,
        val openedAtMs: Long,
    ) {
        @Volatile var closed = false
        @Volatile var lastActivityMs: Long = openedAtMs
        var nextSendSeq = 0 // socket → client
        var expectedSeq = 0 // client → socket
        @Volatile var lastAckFromClient = -1
        var lastAckSent = -1
        var bytesToDevice = 0L
        var bytesToClient = 0L
        val writeLock = Any()
    }

    private val bridges = ConcurrentHashMap<String, Bridge>()
    private val bridgeBySession = ConcurrentHashMap<Any, String>()

    /**
     * Handles one `bridge_open`: validates the named use and its
     * rails, resolves and verifies the target, connects, records
     * the attempt (accepted or rejected) and answers `bridge_ack`.
     */
    fun open(
        session: Any,
        bridgeId: String,
        use: String,
        args: Map<String, String>,
        counterpart: String,
        send: (String) -> Unit,
    ) {
        fun reject(reason: String) {
            history.record(
                OperationHistory.Entry(
                    timestampMs = nowMs(),
                    counterpart = counterpart,
                    op = use.ifBlank { "bridge" },
                    summary = "uso=$use package=${args["package"] ?: ""}".trim(),
                    ok = false,
                    detail = "puente rechazado: $reason",
                ),
            )
            send(ackJson(bridgeId, ok = false, detail = reason))
        }
        if (bridgeId.isBlank() || bridgeId.length > 64) {
            send(ackJson(bridgeId, ok = false, detail = "bridge no válido"))
            return
        }
        if (use !in KNOWN_BRIDGE_USES) {
            reject("uso de puente fuera del catálogo: $use")
            return
        }
        val pkg = args["package"]?.trim().orEmpty()
        if (!Executor.isFleetPackage(pkg)) {
            reject("el túnel es solo para paquetes de la flota: $pkg")
            return
        }
        if (!shizukuReady()) {
            reject("Shizuku no está vivo o no concedido")
            return
        }
        if (bridgeBySession.containsKey(session) || bridges.containsKey(bridgeId)) {
            reject("ya hay un puente activo en esta sesión")
            return
        }
        val (host, port) = when (val resolved = resolver.resolve(pkg)) {
            is VmServiceResolver.Result.Found -> resolved.host to resolved.port
            is VmServiceResolver.Result.Rejected -> {
                reject(resolved.reason)
                return
            }
        }
        val endpoint = runCatching { connector.connect(host, port) }.getOrElse {
            reject("no se pudo conectar con $host:$port: ${it.message}")
            return
        }
        val bridge = Bridge(
            id = bridgeId,
            session = session,
            use = use,
            packageName = pkg,
            host = host,
            port = port,
            counterpart = counterpart,
            endpoint = endpoint,
            send = send,
            openedAtMs = nowMs(),
        )
        bridges[bridgeId] = bridge
        bridgeBySession[session] = bridgeId
        history.record(
            OperationHistory.Entry(
                timestampMs = nowMs(),
                counterpart = counterpart,
                op = use,
                summary = "package=$pkg port=$port",
                ok = true,
                detail = "puente abierto al servicio VM de $pkg ($host:$port, verificado)",
            ),
        )
        send(ackJson(bridgeId, ok = true, port = port, detail = "puente abierto"))
        Thread({ pump(bridge) }, "enlace-bridge-$bridgeId").apply { isDaemon = true }.start()
    }

    /** One `bridge_data` from the client: window-checked, written, acked. */
    fun data(session: Any, bridgeId: String, seq: Int, base64Data: String) {
        val bridge = bridges[bridgeId] ?: return
        if (bridge.session !== session || bridge.closed) return
        if (seq != bridge.expectedSeq) {
            close(bridge, notifyPeer = true, reason = "seq inesperado $seq (esperado ${bridge.expectedSeq})")
            return
        }
        if (seq > bridge.lastAckSent + WINDOW) {
            close(bridge, notifyPeer = true, reason = "ventana sobrepasada en seq $seq")
            return
        }
        val bytes = runCatching { Base64.getDecoder().decode(base64Data) }.getOrNull()
        if (bytes == null || bytes.size > MAX_CHUNK_BYTES) {
            close(bridge, notifyPeer = true, reason = "chunk no válido")
            return
        }
        val written = synchronized(bridge.writeLock) {
            runCatching {
                bridge.endpoint.output.write(bytes)
                bridge.endpoint.output.flush()
                true
            }.getOrDefault(false)
        }
        if (!written) {
            close(bridge, notifyPeer = true, reason = "el destino cerró la conexión")
            return
        }
        bridge.expectedSeq += 1
        bridge.bytesToDevice += bytes.size
        bridge.lastActivityMs = nowMs()
        bridge.lastAckSent = seq
        bridge.send(ackJson(bridgeId, ok = true, upto = seq))
    }

    /** One window `bridge_ack` from the client (socket → client direction). */
    fun ack(session: Any, bridgeId: String, upto: Int) {
        val bridge = bridges[bridgeId] ?: return
        if (bridge.session !== session) return
        if (upto > bridge.lastAckFromClient) bridge.lastAckFromClient = upto
    }

    /** One `bridge_close` from the client. */
    fun closeFromPeer(session: Any, bridgeId: String) {
        val bridge = bridges[bridgeId] ?: return
        if (bridge.session !== session) return
        close(bridge, notifyPeer = false, reason = "cerrado por el cliente")
    }

    /** The session dropped: its bridges die with it, unrecorded as peer closes. */
    fun closeSession(session: Any) {
        val bridgeId = bridgeBySession[session] ?: return
        bridges[bridgeId]?.let { close(it, notifyPeer = false, reason = "la sesión cayó") }
    }

    /** Closes bridges with no traffic either way for [IDLE_TIMEOUT_MS]. */
    fun sweepIdle(now: Long) {
        bridges.values
            .filter { now - it.lastActivityMs > IDLE_TIMEOUT_MS }
            .forEach { close(it, notifyPeer = true, reason = "inactividad") }
    }

    fun activeBridges(): Int = bridges.size

    private fun pump(bridge: Bridge) {
        val buffer = ByteArray(CHUNK_BYTES)
        try {
            while (!bridge.closed) {
                val read = bridge.endpoint.input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                // Window: never run more than WINDOW chunks ahead of
                // the client's cumulative ack.
                val seq = bridge.nextSendSeq
                val deadline = nowMs() + ACK_WAIT_MS
                while (seq > bridge.lastAckFromClient + WINDOW && !bridge.closed) {
                    if (nowMs() > deadline) {
                        close(bridge, notifyPeer = true, reason = "el cliente no acusa recibo")
                        return
                    }
                    Thread.sleep(5)
                }
                if (bridge.closed) return
                val chunk = buffer.copyOf(read)
                bridge.nextSendSeq += 1
                bridge.bytesToClient += read
                bridge.lastActivityMs = nowMs()
                bridge.send(
                    JSONObject()
                        .put("type", "bridge_data")
                        .put("bridge", bridge.id)
                        .put("seq", seq)
                        .put("data", Base64.getEncoder().encodeToString(chunk))
                        .toString(),
                )
            }
        } catch (e: Exception) {
            // A dead socket ends the bridge below, like an EOF.
        }
        if (!bridge.closed) {
            close(bridge, notifyPeer = true, reason = "el destino cerró la conexión")
        }
    }

    private fun close(bridge: Bridge, notifyPeer: Boolean, reason: String) {
        if (bridge.closed) return
        bridge.closed = true
        bridges.remove(bridge.id)
        bridgeBySession.remove(bridge.session, bridge.id)
        runCatching { bridge.endpoint.close() }
        val seconds = (nowMs() - bridge.openedAtMs) / 1000
        history.record(
            OperationHistory.Entry(
                timestampMs = nowMs(),
                counterpart = bridge.counterpart,
                op = bridge.use,
                summary = "package=${bridge.packageName} port=${bridge.port}",
                ok = true,
                detail = "puente cerrado ($reason): ${seconds}s, " +
                    "${bridge.bytesToDevice} B → dispositivo, ${bridge.bytesToClient} B → cliente",
            ),
        )
        if (notifyPeer) {
            runCatching {
                bridge.send(
                    JSONObject()
                        .put("type", "bridge_close")
                        .put("bridge", bridge.id)
                        .put("reason", reason)
                        .toString(),
                )
            }
        }
    }

    private fun ackJson(
        bridgeId: String,
        ok: Boolean,
        port: Int? = null,
        detail: String? = null,
        upto: Int? = null,
    ): String {
        val json = JSONObject()
            .put("type", "bridge_ack")
            .put("bridge", bridgeId)
            .put("ok", ok)
        if (port != null) json.put("port", port)
        if (detail != null) json.put("detail", detail)
        if (upto != null) json.put("upto", upto)
        return json.toString()
    }

    companion object {
        const val USE_VM_SERVICE_TUNNEL = "vm_service_tunnel"
        val KNOWN_BRIDGE_USES = setOf(USE_VM_SERVICE_TUNNEL)

        const val WINDOW = 8
        const val CHUNK_BYTES = 16 * 1024
        const val MAX_CHUNK_BYTES = 32 * 1024
        const val IDLE_TIMEOUT_MS = 120_000L
        const val ACK_WAIT_MS = 30_000L
    }
}

/**
 * Resolves a named bridge use's target: from its arguments to the
 * concrete loopback port, verifying the endpoint speaks the
 * expected protocol. Implementations live beside this file; the
 * manager only sees the result.
 */
fun interface VmServiceResolver {
    sealed interface Result {
        data class Found(val host: String, val port: Int) : Result
        data class Rejected(val reason: String) : Result
    }

    fun resolve(packageName: String): Result
}

/**
 * The [VmServiceResolver] for `vm_service_tunnel`, over shell
 * identity: the package's process ids (`pidof`), its loopback
 * listeners (`ss -ltnp`), and a probe of each candidate.
 * Attribution is what `ss`/`logcat` provide; the probe only
 * demands an HTTP speaker at the attributed endpoint. When `ss`
 * cannot attribute the listeners (the shell identity cannot read
 * other apps' /proc/<pid>/fd, so their sockets come back
 * ownerless), the fallback is the VM service's own startup
 * announcement in the process's logcat (`logcat --pid`):
 * attribution by the process itself, still gated by the same
 * probe (with retries: the announcement can precede the accepting
 * socket by a breath). Pure parsing + injected probe:
 * unit-testable.
 */
class ShellVmServiceResolver(
    private val runner: ShellRunner,
    private val announceProbeAttempts: Int = 4,
    private val announceProbeDelayMs: Long = 700,
    private val probeObservation: () -> String = { "" },
    private val identityProbe: (String, Int) -> Boolean = { _, _ -> false },
    private val probe: (String, Int) -> Boolean,
) : VmServiceResolver {

    override fun resolve(packageName: String): VmServiceResolver.Result {
        val pidResult = runner.run(Commands.processIds(packageName))
        val pids = pidResult.stdout.split(Regex("\\s+"))
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()
        if (pids.isEmpty()) {
            return VmServiceResolver.Result.Rejected(
                "sin proceso en marcha para $packageName (¿app lanzada con el servicio VM?)",
            )
        }
        val ssResult = runner.run(Commands.listeningSockets())
        var unverifiedCandidates: List<Pair<String, Int>> = emptyList()
        if (ssResult.ok) {
            val candidates = parseLoopbackListeners(ssResult.stdout, pids)
            val verified = candidates.firstOrNull { (host, port) -> probe(host, port) }
            if (verified != null) {
                return VmServiceResolver.Result.Found(verified.first, verified.second)
            }
            unverifiedCandidates = candidates
        }
        // Respaldo: bajo la identidad shell, `ss -p` no puede atribuir
        // los sockets de OTRAS apps (no puede leer sus /proc/<pid>/fd),
        // así que un proceso Flutter real aparece «sin oyentes». Pero
        // el servicio VM se anuncia a sí mismo en el logcat AL
        // ARRANCAR, y `logcat --pid` ata el anuncio a ESTE proceso:
        // atribución exacta por el otro extremo. La sonda sigue
        // verificando que el puerto habla como servicio VM.
        var logLines = 0
        val announced = pids.firstNotNullOfOrNull { pid ->
            val log = runner.run(Commands.vmServiceLog(pid))
            if (log.ok) {
                logLines += if (log.stdout.isBlank()) 0 else log.stdout.lines().size
                parseAnnouncedEndpoint(log.stdout)
            } else {
                null
            }
        }
        if (announced != null) {
            val (host, port) = announced
            // El anuncio puede preceder en un suspiro a que el socket
            // acepte: la sonda reintenta unas veces antes de rendirse.
            var verified = false
            for (attempt in 1..announceProbeAttempts) {
                if (probe(host, port)) {
                    verified = true
                    break
                }
                if (attempt < announceProbeAttempts && announceProbeDelayMs > 0) {
                    Thread.sleep(announceProbeDelayMs)
                }
            }
            return if (verified) {
                VmServiceResolver.Result.Found(host, port)
            } else {
                val seen = probeObservation().takeIf { it.isNotBlank() }
                    ?.let { " · la sonda vio: $it" } ?: ""
                VmServiceResolver.Result.Rejected(
                    "el servicio VM que $packageName anuncia ($host:$port) " +
                        "no respondió a la sonda$seen",
                )
            }
        }
        // Tercera ruta: el anuncio de logcat es efímero (la app
        // lanzada hace un rato ya lo rotó fuera del buffer) y ss no
        // atribuye: queda el barrido de los oyentes loopback sin
        // dueño exigiendo IDENTIDAD de servicio VM (la respuesta
        // getVM de un servicio real se nombra a sí misma). La
        // puerta de entrada sigue siendo que el proceso del
        // paquete nombrado esté vivo (pidof, arriba).
        var sweepNote = ""
        if (ssResult.ok) {
            val attributed = parseLoopbackListeners(ssResult.stdout, pids).toSet()
            val unattributed = parseAllLoopbackListeners(ssResult.stdout)
                .filter { it !in attributed }
            for ((host, port) in unattributed) {
                if (identityProbe(host, port)) {
                    return VmServiceResolver.Result.Found(host, port)
                }
            }
            if (unattributed.isNotEmpty()) {
                val seen = probeObservation().takeIf { it.isNotBlank() }
                    ?.let { " · la sonda vio: $it" } ?: ""
                sweepNote = " · sondeo sin atribuir: " +
                    unattributed.joinToString { "${it.first}:${it.second}" } +
                    " sin identidad VM$seen"
            }
        }
        if (unverifiedCandidates.isNotEmpty()) {
            return VmServiceResolver.Result.Rejected(
                "ningún oyente de $packageName respondió como servicio VM de Dart " +
                    "(candidatos: ${unverifiedCandidates.joinToString { it.second.toString() }})$sweepNote",
            )
        }
        val ssNote = if (ssResult.ok) {
            " · ${ssStats(ssResult.stdout)}"
        } else {
            " · ss falló (código ${ssResult.exitCode})"
        }
        val sample = if (ssResult.ok) {
            ssResult.stdout.lines()
                .firstOrNull { it.contains("LISTEN") && LOCAL_REGEX.containsMatchIn(it) }
                ?.trim()?.take(110)
                ?.let { " · ej.: $it" } ?: ""
        } else {
            ""
        }
        return VmServiceResolver.Result.Rejected(
            "el proceso de $packageName no escucha en loopback (servicio VM no activo)" +
                "$ssNote · logcat del proceso: $logLines líneas, sin anuncio$sample$sweepNote",
        )
    }

    companion object {
        private val LOCAL_REGEX = Regex("""(?:(127\.0\.0\.1)|\[::1\]):(\d+)""")
        private val PID_REGEX = Regex("""pid=(\d+)""")
        private val ANNOUNCE_REGEX =
            Regex("""listening on http://(127\.0\.0\.1|\[::1\]):(\d+)""")

        /** Loopback listener endpoints (host, port) owned by [pids]. */
        fun parseLoopbackListeners(
            ssOutput: String,
            pids: Set<Int>,
        ): List<Pair<String, Int>> =
            ssOutput.lineSequence()
                .filter { it.contains("LISTEN") }
                .mapNotNull { line ->
                    val match = LOCAL_REGEX.find(line) ?: return@mapNotNull null
                    val host = match.groupValues[1].ifEmpty { "::1" }
                    val port = match.groupValues[2].toIntOrNull()
                        ?: return@mapNotNull null
                    val pid = PID_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: return@mapNotNull null
                    if (pid in pids) host to port else null
                }
                .distinct()
                .sortedBy { it.second }
                .toList()

        /** The last VM-service announcement endpoint in a pid's logcat. */
        fun parseAnnouncedEndpoint(logcatOutput: String): Pair<String, Int>? {
            val match = ANNOUNCE_REGEX.findAll(logcatOutput).lastOrNull() ?: return null
            val host = match.groupValues[1].removeSurrounding("[", "]")
            val port = match.groupValues[2].toIntOrNull() ?: return null
            return host to port
        }

        /** Every loopback listener endpoint, owner or not. */
        fun parseAllLoopbackListeners(ssOutput: String): List<Pair<String, Int>> =
            ssOutput.lineSequence()
                .filter { it.contains("LISTEN") }
                .mapNotNull { line ->
                    val match = LOCAL_REGEX.find(line) ?: return@mapNotNull null
                    val host = match.groupValues[1].ifEmpty { "::1" }
                    val port = match.groupValues[2].toIntOrNull()
                        ?: return@mapNotNull null
                    host to port
                }
                .distinct()
                .sortedBy { it.second }
                .toList()

        /** What `ss` actually showed — the rejection detail is the only
         *  window into on-device discovery, so it carries the counts. */
        fun ssStats(ssOutput: String): String {
            val lines = ssOutput.lines()
            val listen = lines.count { it.contains("LISTEN") }
            val loopback = lines.count { it.contains("LISTEN") && LOCAL_REGEX.containsMatchIn(it) }
            val attributed = lines.count { it.contains("LISTEN") && PID_REGEX.containsMatchIn(it) }
            return "ss: $listen LISTEN, $loopback en loopback, $attributed con pid"
        }
    }
}

/**
 * The production probe. Attribution already happened upstream —
 * the endpoint is the package's own socket (`ss`) or the address
 * its own process announced (logcat) — so the probe only demands
 * that something there speaks HTTP like the VM service does: it
 * asks for the `getVM` RPC and accepts an HTTP answer (the VM
 * service's JSON names the VM; any HTTP speaker at the announced
 * address is the announced service). What it saw is kept in
 * [lastObservation]: rejection details carry it, because on a real
 * device that glimpse is the difference between a diagnosis and a
 * guess. (First version demanded identity markers in a `GET /`
 * answer and failed against a real, announced service whose
 * landing page is not self-naming — device run, 22 Dec 2026.)
 */
object SocketVmServiceProbe {
    private val MARKERS = listOf("dart vm", "vm_service", "observatory")
    private val IDENTITY_MARKERS =
        listOf("\"type\":\"vm\"", "\"type\": \"vm\"", "jsonrpc") + MARKERS

    /** What the last probe actually saw, for rejection details. */
    @Volatile
    var lastObservation: String = ""
        private set

    /** Light probe for attributed endpoints: an HTTP speaker. */
    fun verify(host: String, port: Int): Boolean {
        val fetch = httpFetch(host, port, "/getVM") ?: return false
        return fetch.head.startsWith("HTTP/") || MARKERS.any { it in fetch.head.lowercase() }
    }

    /**
     * Identity probe for unattributed endpoints: the answer must
     * name the Dart VM service itself (its `getVM` JSON carries
     * `"type":"VM"` / `jsonrpc`; its landing names it too). An
     * arbitrary local HTTP server does not pass. With service
     * auth codes on (the Flutter debug default), the service
     * redirects `/` to its token path and only serves under it —
     * so the probe follows one redirect and asks there, exactly
     * how the service's HTTP API is addressed.
     */
    fun verifyIdentity(host: String, port: Int): Boolean {
        fun identified(fetch: Fetch?): Boolean =
            fetch != null && IDENTITY_MARKERS.any { it in fetch.head.lowercase() }

        val first = httpFetch(host, port, "/getVM")
        if (identified(first)) {
            return true
        }
        val location = first?.location
        if (location != null) {
            val base = if (location.endsWith("/")) location else "$location/"
            if (identified(httpFetch(host, port, base + "getVM"))) {
                return true
            }
            if (identified(httpFetch(host, port, location))) {
                return true
            }
        }
        return identified(httpFetch(host, port, "/"))
    }

    private class Fetch(val head: String, val location: String?)

    private fun httpFetch(host: String, port: Int, path: String): Fetch? {
        val result = runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1_500)
                socket.soTimeout = 1_500
                val out = socket.getOutputStream()
                out.write("GET $path HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray())
                out.flush()
                val buffer = ByteArray(4_096)
                val read = socket.getInputStream().read(buffer)
                if (read <= 0) {
                    lastObservation = "$host:$port aceptó la conexión pero no respondió"
                    null
                } else {
                    val head = String(buffer, 0, read, Charsets.UTF_8)
                    lastObservation = head.replace(Regex("\\s+"), " ").trim().take(90)
                    Fetch(head, locationPath(head))
                }
            }
        }
        return result.getOrElse {
            lastObservation = "$host:$port: ${it.message ?: it.javaClass.simpleName}"
            null
        }
    }

    /** The path of a `Location:` header, absolute or path-only. */
    private fun locationPath(head: String): String? {
        val raw = head.lineSequence()
            .firstOrNull { it.lowercase().startsWith("location:") }
            ?.substringAfter(':')?.trim() ?: return null
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            return raw
        }
        val afterAuthority = raw.substringAfter("://").substringAfter('/', "")
        return if (afterAuthority.isEmpty()) "/" else "/$afterAuthority"
    }
}

/** The production connector: a plain TCP socket to the phone's own loopback. */
class SocketBridgeConnector : BridgeManager.BridgeConnector {
    override fun connect(host: String, port: Int): BridgeManager.Endpoint {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 3_000)
        return object : BridgeManager.Endpoint {
            override val input: InputStream get() = socket.getInputStream()
            override val output: OutputStream get() = socket.getOutputStream()
            override fun close() = socket.close()
        }
    }
}
