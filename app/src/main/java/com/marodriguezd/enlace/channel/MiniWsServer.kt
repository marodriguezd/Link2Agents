package com.marodriguezd.enlace.channel

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Minimal RFC 6455 WebSocket server, written for Enlace's protocol
 * (see docs/dependencias.md for why no library: the candidate's latest
 * stable carries CVE-2026-90584 with no fixed release).
 *
 * Only what the channel needs: handshake on a fixed path, text frames,
 * ping/pong, close. The defences are by design:
 * - declared payload length is checked against [MAX_FRAME_BYTES]
 *   **before** allocating anything (the CVE-2026-90584 lesson);
 * - fragmented messages are not supported (closed with 1003);
 * - client frames must be masked, per RFC (closed with 1002 if not).
 *
 * Pure `java.net`/`java.io`: runs identically on Android and in JVM
 * loopback tests.
 */
class MiniWsServer(
    private val expectedPath: String,
    private val handler: Handler,
) {

    interface Handler {
        fun onOpen(conn: Connection)
        fun onMessage(conn: Connection, text: String)

        /**
         * A binary frame (F3: upload chunks without base64). The
         * default refuses: a handler that does not implement the
         * binary path keeps the old text-only behaviour.
         */
        fun onBinaryMessage(conn: Connection, payload: ByteArray) {
            conn.close(1003, "binary not supported")
        }

        /** Any inbound frame (text, ping, pong) — proof of life. */
        fun onActivity(conn: Connection) {}
        fun onClose(conn: Connection, code: Int, reason: String) {}
    }

    interface Connection {
        val remoteAddress: String
        fun send(text: String)

        /** One binary frame (fetch_batch chunks; uploads ride the same opcode inbound). */
        fun sendBinary(payload: ByteArray)

        /** Liveness probe (S1): the peer's PONG counts as activity. */
        fun sendPing()
        fun close(code: Int = 1000, reason: String = "")
    }

    private var serverSocket: ServerSocket? = null
    private val connections = ConcurrentHashMap<Socket, Conn>()

    val isRunning: Boolean get() = serverSocket?.isClosed == false
    val connectionCount: Int get() = connections.size

    /** Binds and starts accepting. Returns the actual local port. */
    fun start(bindAddress: InetAddress, port: Int): Int {
        check(serverSocket == null) { "server already started" }
        val socket = ServerSocket(port, BACKLOG, bindAddress)
        serverSocket = socket
        thread(isDaemon = true, name = "enlace-ws-accept") { acceptLoop(socket) }
        return socket.localPort
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        runCatching { socket?.close() }
        connections.values.toList().forEach { it.close(1001, "server stop") }
        connections.clear()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                break // socket closed by stop()
            }
            thread(isDaemon = true, name = "enlace-ws-conn") { serve(client) }
        }
    }

    private fun serve(socket: Socket) {
        // Socket hygiene (S1): no Nagle delay on acks, 1 MiB buffers
        // for the big binary frames, and a read timeout well above
        // the presence cadence (30 s) so a half-open zombie frees
        // its thread and session slot instead of hanging forever.
        runCatching {
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            socket.receiveBufferSize = 1024 * 1024
            socket.sendBufferSize = 1024 * 1024
        }
        val conn = Conn(socket)
        try {
            if (!handshake(socket)) return
            connections[socket] = conn
            handler.onOpen(conn)
            frameLoop(conn)
        } catch (e: EOFException) {
            // Peer went away mid-frame; a normal end for a channel.
        } catch (e: IOException) {
            // Same: the close callback below reports it.
        } finally {
            connections.remove(socket)
            runCatching { socket.close() }
            handler.onClose(conn, conn.closeCode, conn.closeReason)
        }
    }

    /** HTTP upgrade handshake. Returns false (after answering) to refuse. */
    private fun handshake(socket: Socket): Boolean {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
        val output = socket.getOutputStream()
        val headerBytes = readHeaderBlock(input) ?: return false
        val headerText = String(headerBytes, Charsets.US_ASCII)
        val lines = headerText.split("\r\n")
        val requestParts = lines.firstOrNull()?.split(" ") ?: return false
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
        }
        if (requestParts.getOrNull(1) != expectedPath) {
            output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
            output.flush()
            return false
        }
        val key = headers["sec-websocket-key"]
        if (headers["upgrade"]?.lowercase() != "websocket" || key.isNullOrBlank()) {
            output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
            output.flush()
            return false
        }
        // java.util.Base64 (not android.util) so the server also runs in
        // JVM loopback tests; available since API 26, our minSdk.
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
        )
        output.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                ).toByteArray(),
        )
        output.flush()
        // The frame loop must read from the same buffered stream.
        connInput = input
        return true
    }

    // The handshake consumes from a buffered stream that may already hold
    // frame bytes; the frame loop keeps using that very stream. It is
    // stored per connection thread (each serve() runs on its own thread).
    private val connInputHolder = ThreadLocal<DataInputStream>()
    private var connInput: DataInputStream?
        get() = connInputHolder.get()
        set(value) = connInputHolder.set(value)

    private fun readHeaderBlock(input: DataInputStream): ByteArray? {
        val buffer = ByteArray(MAX_HEADER_BYTES)
        var size = 0
        while (size < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            buffer[size++] = b.toByte()
            if (size >= 4 &&
                buffer[size - 4] == '\r'.code.toByte() &&
                buffer[size - 3] == '\n'.code.toByte() &&
                buffer[size - 2] == '\r'.code.toByte() &&
                buffer[size - 1] == '\n'.code.toByte()
            ) {
                return buffer.copyOf(size)
            }
        }
        return null
    }

    private fun frameLoop(conn: Conn) {
        val input = connInput ?: return
        val socket = conn.socket
        while (!socket.isClosed) {
            val b0 = input.read()
            if (b0 == -1) return
            val b1 = input.read()
            if (b1 == -1) return
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                length = input.readUnsignedShort().toLong()
            } else if (length == 127L) {
                length = input.readLong()
            }
            // Check BEFORE allocating or reading the payload: a hostile
            // declared length must cost us nothing (CVE-2026-90584).
            // Binary frames (upload data) get their own, larger cap;
            // control text keeps the small one.
            val frameCap = if (opcode == OP_BINARY) MAX_BINARY_FRAME_BYTES else MAX_FRAME_BYTES
            if (length < 0 || length > frameCap) {
                conn.close(1009, "frame too large")
                return
            }
            if (!masked) {
                conn.close(1002, "client frames must be masked")
                return
            }
            val maskKey = ByteArray(4)
            input.readFully(maskKey)
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
            handler.onActivity(conn)
            when (opcode) {
                OP_TEXT -> {
                    if (!fin) {
                        conn.close(1003, "fragmentation not supported")
                        return
                    }
                    handler.onMessage(conn, String(payload, Charsets.UTF_8))
                }
                OP_BINARY -> {
                    if (!fin) {
                        conn.close(1003, "fragmentation not supported")
                        return
                    }
                    handler.onBinaryMessage(conn, payload)
                }
                OP_CLOSE -> {
                    val code = if (payload.size >= 2) {
                        ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                    } else {
                        1005
                    }
                    conn.closeCode = code
                    conn.close(1000, "")
                    return
                }
                OP_PING -> conn.sendFrame(OP_PONG, payload)
                OP_PONG -> Unit // proof of life only; already counted
                else -> {
                    conn.close(1003, "unsupported opcode")
                    return
                }
            }
        }
    }

    private inner class Conn(val socket: Socket) : Connection {
        override val remoteAddress: String =
            socket.inetAddress?.hostAddress ?: "unknown"
        private val output: OutputStream = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
        private val sendLock = Any()

        @Volatile var closeCode: Int = 1006
        @Volatile var closeReason: String = ""

        override fun send(text: String) {
            sendFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8))
        }

        override fun sendBinary(payload: ByteArray) {
            sendFrame(OP_BINARY, payload)
        }

        override fun sendPing() {
            sendFrame(OP_PING, ByteArray(0))
        }

        fun sendFrame(opcode: Int, payload: ByteArray) {
            synchronized(sendLock) {
                if (socket.isClosed) return
                try {
                    val header = when {
                        payload.size < 126 -> byteArrayOf(
                            (0x80 or opcode).toByte(), payload.size.toByte(),
                        )
                        payload.size <= 0xFFFF -> byteArrayOf(
                            (0x80 or opcode).toByte(), 126,
                            (payload.size ushr 8).toByte(), payload.size.toByte(),
                        )
                        payload.size <= MAX_BINARY_FRAME_BYTES -> byteArrayOf(
                            // The 127 form: an 8-byte big-endian length,
                            // the exact mirror of what the reader accepts.
                            // Missing until fetch_batch (fresh critic,
                            // PR #37, C-1): sends over 64 KiB threw.
                            (0x80 or opcode).toByte(), 127,
                            0, 0, 0, 0,
                            (payload.size ushr 24).toByte(),
                            (payload.size ushr 16).toByte(),
                            (payload.size ushr 8).toByte(),
                            payload.size.toByte(),
                        )
                        else -> throw IllegalArgumentException("payload too large to send")
                    }
                    output.write(header)
                    output.write(payload)
                    output.flush()
                } catch (e: IOException) {
                    runCatching { socket.close() }
                }
            }
        }

        override fun close(code: Int, reason: String) {
            val reasonBytes = reason.toByteArray(Charsets.UTF_8)
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = (code ushr 8).toByte()
            payload[1] = code.toByte()
            reasonBytes.copyInto(payload, 2)
            sendFrame(OP_CLOSE, payload)
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val BACKLOG = 8

        /** Read timeout per connection (S1): 90 s = 3× the presence cadence. */
        const val READ_TIMEOUT_MS = 90_000
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_FRAME_BYTES = 64 * 1024

        /** Cap for binary data frames (F3 upload chunks + header). */
        const val MAX_BINARY_FRAME_BYTES = 1024 * 1024 + 1024
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
    }
}
