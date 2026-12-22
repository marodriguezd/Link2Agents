package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.MiniWsServer
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniWsServerTest {

    private class EchoHandler : MiniWsServer.Handler {
        val messages = LinkedBlockingQueue<String>()
        override fun onOpen(conn: MiniWsServer.Connection) {}
        override fun onMessage(conn: MiniWsServer.Connection, text: String) {
            messages += text
            conn.send("echo:$text")
        }
    }

    private fun withServer(block: (Int) -> Unit) {
        val server = MiniWsServer("/enlace", EchoHandler())
        val port = server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            block(port)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `handshake answers 101 with the right accept value`() {
        withServer { port ->
            val client = RawWsClient.connect(port)
            assertEquals(101, client.handshakeStatus)
            assertEquals(
                RawWsClient.expectedAccept(client.expectedKey),
                client.acceptHeader,
            )
            client.close()
        }
    }

    @Test
    fun `a wrong path is refused with 404`() {
        withServer { port ->
            val client = RawWsClient.connect(port, path = "/otra")
            assertEquals(404, client.handshakeStatus)
            client.close()
        }
    }

    @Test
    fun `masked text round-trips through the server`() {
        withServer { port ->
            val client = RawWsClient.connect(port)
            client.sendText("hola enlace")
            val frame = client.readFrame()
            assertEquals(0x1, frame?.opcode)
            assertEquals("echo:hola enlace", frame?.text)
            client.close()
        }
    }

    @Test
    fun `an unmasked client frame is rejected with protocol error 1002`() {
        withServer { port ->
            val client = RawWsClient.connect(port)
            client.sendFrame(0x1, "sin mascara".toByteArray(), masked = false)
            val frame = client.readFrame()
            assertEquals(0x8, frame?.opcode)
            assertEquals(1002, frame?.closeCode)
            client.close()
        }
    }

    @Test
    fun `a giant declared length is refused before allocating (CVE-2026-90584 shape)`() {
        withServer { port ->
            val client = RawWsClient.connect(port)
            // Declares ~2 GiB but sends nothing more: the server must close
            // with 1009 immediately instead of trying to buffer it.
            client.sendFrame(0x1, ByteArray(0), declaredLength = Int.MAX_VALUE.toLong())
            val frame = client.readFrame()
            assertEquals(0x8, frame?.opcode)
            assertEquals(1009, frame?.closeCode)
            client.close()
        }
    }

    @Test
    fun `ping is answered with pong`() {
        withServer { port ->
            val client = RawWsClient.connect(port)
            client.sendFrame(0x9, "pi".toByteArray())
            val frame = client.readFrame()
            assertEquals(0xA, frame?.opcode)
            assertEquals("pi", frame?.text)
            client.close()
        }
    }

    @Test
    fun `server survives a client that vanishes mid-handshake`() {
        val handler = EchoHandler()
        val server = MiniWsServer("/enlace", handler)
        val port = server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            java.net.Socket("127.0.0.1", port).close()
            val client = RawWsClient.connect(port)
            client.sendText("sigo vivo")
            assertTrue(handler.messages.poll(5, TimeUnit.SECONDS) == "sigo vivo")
            client.close()
        } finally {
            server.stop()
        }
    }
}
