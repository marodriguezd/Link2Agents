package com.marodriguezd.enlace

import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

/** A frame received from the server under test. */
data class RawFrame(val opcode: Int, val payload: ByteArray) {
    val text: String get() = String(payload, Charsets.UTF_8)
    val closeCode: Int
        get() = if (payload.size >= 2) {
            ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        } else {
            -1
        }
}

/**
 * Minimal raw WebSocket client for loopback tests: just enough RFC 6455
 * to handshake and exchange masked frames with the server under test,
 * without pulling a client library into the test classpath.
 */
class RawWsClient private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
    val handshakeStatus: Int,
    val acceptHeader: String?,
) {

    fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    fun sendFrame(opcode: Int, payload: ByteArray, masked: Boolean = true, declaredLength: Long? = null) {
        val maskKey = if (masked) Random.nextBytes(4) else ByteArray(0)
        val length = declaredLength ?: payload.size.toLong()
        val header = mutableListOf<Byte>()
        header += (0x80 or opcode).toByte()
        val maskBit = if (masked) 0x80 else 0x00
        when {
            length < 126 -> header += (maskBit or length.toInt()).toByte()
            length <= 0xFFFF -> {
                header += (maskBit or 126).toByte()
                header += (length ushr 8).toByte()
                header += length.toByte()
            }
            else -> {
                header += (maskBit or 127).toByte()
                for (shift in 56 downTo 0 step 8) header += (length ushr shift).toByte()
            }
        }
        output.write(header.toByteArray())
        if (masked) {
            output.write(maskKey)
            val maskedPayload = ByteArray(payload.size) { i ->
                (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
            output.write(maskedPayload)
        } else {
            output.write(payload)
        }
        output.flush()
    }

    /** Reads one frame; null on clean EOF before any byte. */
    fun readFrame(): RawFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) throw EOFException("eof mid-header")
        val opcode = b0 and 0x0F
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) length = input.readUnsignedShort().toLong()
        if (length == 127L) length = input.readLong()
        // El tope declarado del servidor (MAX_BINARY_FRAME_BYTES).
        require(length in 0..(1024 * 1024 + 1024)) { "test client refuses huge frames" }
        val payload = ByteArray(length.toInt())
        input.readFully(payload)
        return RawFrame(opcode, payload)
    }

    fun close() = socket.close()

    companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun expectedAccept(keyBase64: String): String = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((keyBase64 + WS_GUID).toByteArray(Charsets.US_ASCII)),
        )

        fun connect(port: Int, path: String = "/enlace"): RawWsClient {
            val socket = Socket("127.0.0.1", port)
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val key = Base64.getEncoder().encodeToString(Random.nextBytes(16))
            val request = "GET $path HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.flush()
            val headerText = readHeaderBlock(input)
            val status = headerText.lineSequence().first()
                .split(" ").getOrNull(1)?.toInt() ?: -1
            val accept = headerText.lineSequence()
                .firstOrNull { it.lowercase().startsWith("sec-websocket-accept:") }
                ?.substringAfter(":")?.trim()
            return RawWsClient(socket, input, output, status, accept).also {
                it.expectedKey = key
            }
        }

        private fun readHeaderBlock(input: DataInputStream): String {
            val bytes = mutableListOf<Byte>()
            while (true) {
                val b = input.read()
                check(b != -1) { "eof during handshake" }
                bytes += b.toByte()
                val n = bytes.size
                if (n >= 4 && bytes[n - 4] == '\r'.code.toByte() &&
                    bytes[n - 3] == '\n'.code.toByte() &&
                    bytes[n - 2] == '\r'.code.toByte() &&
                    bytes[n - 1] == '\n'.code.toByte()
                ) {
                    break
                }
            }
            return String(bytes.toByteArray(), Charsets.US_ASCII)
        }
    }

    /** Set by [connect]; the key this client handshook with. */
    var expectedKey: String = ""
}
