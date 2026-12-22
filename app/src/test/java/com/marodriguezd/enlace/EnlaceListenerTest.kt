package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.EnlaceListener
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The inverted channel end to end on loopback (no A059): auth by
 * per-counterpart token, presence on request, presence broadcast.
 * The Python client is tested against an equivalent fake listener;
 * both sides implement docs/PROTOCOL.md.
 */
class EnlaceListenerTest {

    private val token = "a".repeat(64)
    private val presenceJson =
        """{"type":"presence","device":"Nothing A059","batteryPct":87}"""

    private fun withListener(block: (EnlaceListener, Int, MutableList<String>) -> Unit) {
        val events = CopyOnWriteArrayList<String>()
        val listener = EnlaceListener(
            counterpartTokens = { mapOf("VM del agente" to token) },
            onEvent = { events += it },
            onPresenceRequest = { it.send(presenceJson) },
        )
        val port = listener.start("127.0.0.1", 0)
        try {
            block(listener, port, events)
        } finally {
            listener.stop()
        }
    }

    private fun authFrame(tokenValue: String): String =
        JSONObject()
            .put("type", "auth")
            .put("token", tokenValue)
            .put("client", "Agent VM")
            .toString()

    @Test
    fun `closing a session notifies onSessionClosed`() {
        val closed = CopyOnWriteArrayList<String?>()
        val listener = EnlaceListener(
            counterpartTokens = { mapOf("VM del agente" to token) },
            onEvent = {},
            onPresenceRequest = { it.send(presenceJson) },
            onSessionClosed = { closed += it.counterpart },
        )
        val port = listener.start("127.0.0.1", 0)
        try {
            val client = RawWsClient.connect(port)
            client.sendText(authFrame(token))
            Thread.sleep(200)
            client.close()
            val deadline = System.currentTimeMillis() + 3_000
            while (closed.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertEquals(listOf("VM del agente"), closed.toList())
        } finally {
            listener.stop()
        }
    }

    @Test
    fun `sessions are capped`() {
        withListener { _, port, _ ->
            val clients = (1..EnlaceListener.MAX_SESSIONS).map {
                val client = RawWsClient.connect(port)
                client.sendText(authFrame(token))
                client
            }
            Thread.sleep(300)
            val extra = RawWsClient.connect(port)
            val frame = extra.readFrame()
            assertEquals(0x8, frame?.opcode)
            assertEquals(1013, frame?.closeCode)
            clients.forEach { it.close() }
            extra.close()
        }
    }

    @Test
    fun `a bad token is closed with 1008`() {
        withListener { _, port, events ->
            val client = RawWsClient.connect(port)
            client.sendText(authFrame("token-malo"))
            val frame = client.readFrame()
            assertEquals(0x8, frame?.opcode)
            assertEquals(1008, frame?.closeCode)
            assertTrue(events.any { it.contains("Autenticación rechazada") })
            client.close()
        }
    }

    @Test
    fun `a frame before auth is also closed with 1008`() {
        withListener { _, port, _ ->
            val client = RawWsClient.connect(port)
            client.sendText("""{"type":"presence_request"}""")
            val frame = client.readFrame()
            assertEquals(1008, frame?.closeCode)
            client.close()
        }
    }

    @Test
    fun `good auth then presence_request gets a presence frame`() {
        withListener { listener, port, events ->
            val client = RawWsClient.connect(port)
            client.sendText(authFrame(token))
            client.sendText("""{"type":"presence_request"}""")
            val frame = client.readFrame()
            assertEquals(0x1, frame?.opcode)
            assertEquals("presence", JSONObject(frame!!.text).getString("type"))
            assertEquals(listOf("VM del agente"), listener.connectedCounterparts())
            assertTrue(events.any { it.contains("Contraparte conectada: VM del agente") })
            client.close()
        }
    }

    @Test
    fun `broadcast presence reaches authenticated sessions only`() {
        withListener { listener, port, _ ->
            val good = RawWsClient.connect(port)
            good.sendText(authFrame(token))
            val bad = RawWsClient.connect(port)
            bad.sendText(authFrame("nope"))
            bad.readFrame() // its 1008 close

            val reached = listener.broadcastPresence(presenceJson)
            assertEquals(1, reached)
            val frame = good.readFrame()
            assertEquals("presence", JSONObject(frame!!.text).getString("type"))
            good.close()
            bad.close()
        }
    }
}
