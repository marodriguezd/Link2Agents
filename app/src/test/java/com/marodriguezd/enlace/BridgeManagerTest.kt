package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.BridgeManager
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.ShellResult
import com.marodriguezd.enlace.executor.ShellRunner
import com.marodriguezd.enlace.executor.ShellVmServiceResolver
import com.marodriguezd.enlace.executor.VmServiceResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BridgeManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_000_000L

    private class FakeEndpoint : BridgeManager.Endpoint {
        val toEndpoint = PipedOutputStream()
        private val fromEndpoint = PipedInputStream(toEndpoint)
        val written = ByteArrayOutputStream()
        @Volatile var closedFlag = false

        override val input: InputStream get() = fromEndpoint
        override val output: OutputStream get() = written
        override fun close() {
            closedFlag = true
            runCatching { toEndpoint.close() }
        }
    }

    private fun manager(
        resolver: VmServiceResolver = VmServiceResolver {
            VmServiceResolver.Result.Found("127.0.0.1", 4321)
        },
        endpoint: FakeEndpoint = FakeEndpoint(),
        shizuku: Boolean = true,
    ): Triple<BridgeManager, OperationHistory, MutableList<String>> {
        val history = OperationHistory(File(tmp.root, "history.jsonl"))
        val sent = CopyOnWriteArrayList<String>()
        val manager = BridgeManager(
            history = history,
            shizukuReady = { shizuku },
            resolver = resolver,
            connector = BridgeManager.BridgeConnector { _, _ -> endpoint },
            nowMs = { now },
        )
        return Triple(manager, history, sent)
    }

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray())

    private fun awaitFrame(sent: List<String>, type: String, timeoutMs: Long = 3_000): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val hit = sent.map { JSONObject(it) }.firstOrNull { it.optString("type") == type }
            if (hit != null) return hit
            Thread.sleep(10)
        }
        fail("no llegó ningún frame $type en ${timeoutMs}ms (hay: $sent)")
        throw AssertionError("unreachable")
    }

    @Test
    fun `open resolves, verifies, acks and records`() {
        val (manager, history, sent) = manager()
        val session = Any()
        manager.open(session, "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") {
            sent.add(it)
        }
        val ack = JSONObject(sent.single())
        assertEquals("bridge_ack", ack.getString("type"))
        assertTrue(ack.getBoolean("ok"))
        assertEquals(4321, ack.getInt("port"))
        assertEquals(1, manager.activeBridges())
        val entries = history.load()
        assertEquals(1, entries.size)
        assertEquals("vm_service_tunnel", entries[0].op)
        assertTrue(entries[0].ok)
        assertTrue(entries[0].summary.contains("port=4321"))
    }

    @Test
    fun `data flows both ways with window acks and the close is recorded`() {
        val endpoint = FakeEndpoint()
        val (manager, history, sent) = manager(endpoint = endpoint)
        val session = Any()
        manager.open(session, "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") {
            sent.add(it)
        }
        sent.clear()

        // Client → device: written to the endpoint and acked.
        manager.data(session, "b1", 0, b64("hola"))
        assertEquals("hola", endpoint.written.toString())
        val ack = JSONObject(sent.single())
        assertEquals(0, ack.getInt("upto"))
        sent.clear()

        // Device → client: pumped as bridge_data; ack it like a client.
        endpoint.toEndpoint.write("respuesta".toByteArray())
        endpoint.toEndpoint.flush()
        val data = awaitFrame(sent, "bridge_data")
        assertEquals(0, data.getInt("seq"))
        assertEquals("respuesta", String(Base64.getDecoder().decode(data.getString("data"))))
        manager.ack(session, "b1", 0)

        manager.closeFromPeer(session, "b1")
        assertEquals(0, manager.activeBridges())
        assertTrue(endpoint.closedFlag)
        val close = history.load().last()
        assertTrue(close.ok)
        assertTrue(close.detail.contains("4 B → dispositivo"))
        assertTrue(close.detail.contains("9 B → cliente"))
    }

    @Test
    fun `unknown use, non-fleet package and missing shizuku are rejected and recorded`() {
        val (manager, history, sent) = manager()
        val session = Any()
        manager.open(session, "b1", "generic_tcp", mapOf("package" to "com.marodriguezd.mountain"), "test") { sent.add(it) }
        manager.open(session, "b2", "vm_service_tunnel", mapOf("package" to "com.example.otra"), "test") { sent.add(it) }
        val acks = sent.map { JSONObject(it) }
        assertTrue(acks.all { !it.getBoolean("ok") })
        assertEquals(0, manager.activeBridges())
        assertEquals(2, history.load().count { !it.ok })

        val (noShizuku, _, sent2) = manager(shizuku = false)
        noShizuku.open(Any(), "b3", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") { sent2.add(it) }
        assertFalse(JSONObject(sent2.single()).getBoolean("ok"))
    }

    @Test
    fun `resolver rejection and one bridge per session hold`() {
        val rejecting = VmServiceResolver {
            VmServiceResolver.Result.Rejected("sin proceso en marcha")
        }
        val (manager, _, sent) = manager(resolver = rejecting)
        manager.open(Any(), "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") { sent.add(it) }
        val ack = JSONObject(sent.single())
        assertFalse(ack.getBoolean("ok"))
        assertTrue(ack.getString("detail").contains("sin proceso"))

        val (manager2, _, sent2) = manager()
        val session = Any()
        manager2.open(session, "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") { sent2.add(it) }
        manager2.open(session, "b2", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.aura"), "test") { sent2.add(it) }
        assertTrue(JSONObject(sent2[0]).getBoolean("ok"))
        assertFalse(JSONObject(sent2[1]).getBoolean("ok"))
        assertEquals(1, manager2.activeBridges())
    }

    @Test
    fun `out of order data closes the bridge`() {
        val endpoint = FakeEndpoint()
        val (manager, _, _) = manager(endpoint = endpoint)
        val session = Any()
        manager.open(session, "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") {}
        manager.data(session, "b1", 3, b64("salto"))
        assertEquals(0, manager.activeBridges())
        assertTrue(endpoint.closedFlag)
    }

    @Test
    fun `idle bridges are swept and session close kills its bridge`() {
        val (manager, _, _) = manager()
        val session = Any()
        manager.open(session, "b1", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.mountain"), "test") {}
        manager.sweepIdle(now + BridgeManager.IDLE_TIMEOUT_MS - 1)
        assertEquals(1, manager.activeBridges())
        manager.sweepIdle(now + BridgeManager.IDLE_TIMEOUT_MS + 1)
        assertEquals(0, manager.activeBridges())

        val session2 = Any()
        manager.open(session2, "b2", "vm_service_tunnel", mapOf("package" to "com.marodriguezd.aura"), "test") {}
        manager.closeSession(session2)
        assertEquals(0, manager.activeBridges())
    }

    @Test
    fun `resolver finds the package listener and demands the vm service probe`() {
        val ss = """
            tcp 0 0 127.0.0.1:8181 0.0.0.0:* LISTEN 0 12345 999/otro
            tcp 0 0 127.0.0.1:4321 0.0.0.0:* LISTEN 0 12346 777/app users:(("app",pid=777,fd=3))
            tcp 0 0 0.0.0.0:5555 0.0.0.0:* LISTEN 0 12347 777/app users:(("app",pid=777,fd=4))
        """.trimIndent()
        val runner = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long): ShellResult = when {
                argv.first() == "pidof" -> ShellResult(0, "777", "")
                argv.first() == "ss" -> ShellResult(0, ss, "")
                else -> ShellResult(1, "", "")
            }
        }
        val found = ShellVmServiceResolver(runner) { _, port -> port == 4321 }
            .resolve("com.marodriguezd.mountain")
        assertEquals(VmServiceResolver.Result.Found("127.0.0.1", 4321), found)

        val unverified = ShellVmServiceResolver(runner) { _, _ -> false }
            .resolve("com.marodriguezd.mountain")
        assertTrue(unverified is VmServiceResolver.Result.Rejected)

        val noProcess = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long): ShellResult =
                ShellResult(1, "", "")
        }
        assertTrue(
            ShellVmServiceResolver(noProcess) { _, _ -> true }
                .resolve("com.marodriguezd.mountain") is VmServiceResolver.Result.Rejected,
        )
    }

    @Test
    fun `resolver falls back to the process logcat announcement when ss cannot attribute`() {
        // Realidad del A059: bajo la identidad shell, ss devuelve los
        // oyentes de otras apps SIN proceso (no puede leer sus
        // /proc/<pid>/fd). El servicio VM se anuncia en su logcat.
        val ss = """
            tcp 0 0 127.0.0.1:4321 0.0.0.0:* LISTEN 0 12346
            tcp 0 0 0.0.0.0:8787 0.0.0.0:* LISTEN 0 12347
        """.trimIndent()
        val logcat = """
            12-22 17:00:00.000   777   777 I flutter : The Dart VM service is listening on http://127.0.0.1:4321/aBcDeFg=/
        """.trimIndent()
        val runner = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long): ShellResult = when {
                argv.first() == "pidof" -> ShellResult(0, "777", "")
                argv.first() == "ss" -> ShellResult(0, ss, "")
                argv.first() == "logcat" -> ShellResult(0, logcat, "")
                else -> ShellResult(1, "", "")
            }
        }
        val found = ShellVmServiceResolver(runner) { _, port -> port == 4321 }
            .resolve("com.marodriguezd.pruebavm")
        assertEquals(VmServiceResolver.Result.Found("127.0.0.1", 4321), found)

        // Anunciado pero la sonda no lo reconoce: rechazo con el dato.
        val unprobed = ShellVmServiceResolver(
            runner,
            announceProbeAttempts = 1,
            announceProbeDelayMs = 0,
        ) { _, _ -> false }
            .resolve("com.marodriguezd.pruebavm")
        assertTrue(unprobed is VmServiceResolver.Result.Rejected)
        assertTrue(
            (unprobed as VmServiceResolver.Result.Rejected).reason.contains("anuncia"),
        )

        // El anuncio puede preceder al socket que acepta: la sonda
        // reintenta y el tercer intento ya encuentra el servicio.
        var calls = 0
        val late = ShellVmServiceResolver(
            runner,
            announceProbeAttempts = 4,
            announceProbeDelayMs = 0,
        ) { _, _ -> ++calls >= 3 }
            .resolve("com.marodriguezd.pruebavm")
        assertEquals(VmServiceResolver.Result.Found("127.0.0.1", 4321), late)
        assertEquals(3, calls)

        // Sin anuncio tampoco: el detalle cuenta lo que ss mostró.
        val silentRunner = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long): ShellResult = when {
                argv.first() == "pidof" -> ShellResult(0, "777", "")
                argv.first() == "ss" -> ShellResult(0, ss, "")
                argv.first() == "logcat" -> ShellResult(0, "", "")
                else -> ShellResult(1, "", "")
            }
        }
        val rejected = ShellVmServiceResolver(silentRunner) { _, _ -> true }
            .resolve("com.marodriguezd.pruebavm")
        assertTrue(rejected is VmServiceResolver.Result.Rejected)
        assertTrue(
            (rejected as VmServiceResolver.Result.Rejected).reason
                .contains("ss: 2 LISTEN, 1 en loopback, 0 con pid"),
        )
    }

    @Test
    fun `resolver sweeps unattributed listeners demanding vm identity`() {
        // La app lleva un rato lanzada: el anuncio ya rotó fuera del
        // logcat y ss no atribuye su oyente. Queda el barrido con
        // identidad: el endpoint debe nombrarse servicio VM.
        val ss = """
            tcp 0 0 127.0.0.1:8181 0.0.0.0:* LISTEN 0 12346
            tcp 0 0 0.0.0.0:8787 0.0.0.0:* LISTEN 0 12347
        """.trimIndent()
        val runner = object : ShellRunner {
            override fun run(argv: List<String>, timeoutMs: Long): ShellResult = when {
                argv.first() == "pidof" -> ShellResult(0, "777", "")
                argv.first() == "ss" -> ShellResult(0, ss, "")
                argv.first() == "logcat" -> ShellResult(0, "líneas sin anuncio", "")
                else -> ShellResult(1, "", "")
            }
        }
        val found = ShellVmServiceResolver(
            runner,
            identityProbe = { host, port -> host == "127.0.0.1" && port == 8181 },
        ) { _, _ -> false }
            .resolve("com.marodriguezd.pruebavm")
        assertEquals(VmServiceResolver.Result.Found("127.0.0.1", 8181), found)

        val rejected = ShellVmServiceResolver(runner) { _, _ -> false }
            .resolve("com.marodriguezd.pruebavm")
        assertTrue(rejected is VmServiceResolver.Result.Rejected)
        assertTrue(
            (rejected as VmServiceResolver.Result.Rejected).reason
                .contains("sondeo sin atribuir: 127.0.0.1:8181 sin identidad VM"),
        )
    }

    @Test
    fun `resolver also reads the ipv6 loopback form`() {
        // El servicio VM puede atarse a ::1: ambas formas de loopback
        // cuentan, en ss y en el anuncio de logcat.
        val ss6 = """
            tcp 0 0 [::1]:4321 [::]:* LISTEN 0 12346 777/app users:(("app",pid=777,fd=3))
        """.trimIndent()
        assertEquals(
            listOf("::1" to 4321),
            ShellVmServiceResolver.parseLoopbackListeners(ss6, setOf(777)),
        )
        assertEquals(
            "::1" to 4321,
            ShellVmServiceResolver.parseAnnouncedEndpoint(
                "I flutter : The Dart VM service is listening on http://[::1]:4321/t0k3n=/",
            ),
        )
    }
}
