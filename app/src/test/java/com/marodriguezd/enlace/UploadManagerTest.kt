package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.UploadManager
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun manager(): UploadManager = UploadManager(
        partialDir = File(tmp.root, "partial"),
        inboxDir = File(tmp.root, "inbox"),
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun `a complete upload lands verified in the inbox`() {
        val uploads = manager()
        val content = ByteArray(70_000) { (it % 251).toByte() } // 3 chunks
        assertTrue(
            uploads.begin("u1", "aura.apk", content.size.toLong(), sha256(content))
                is UploadManager.BeginResult.Ok,
        )
        val chunk = 24 * 1024
        var seq = 0
        var offset = 0
        while (offset < content.size) {
            val part = content.copyOfRange(offset, minOf(offset + chunk, content.size))
            assertTrue(uploads.writeChunk("u1", seq, b64(part)) is UploadManager.ChunkResult.Ok)
            seq++
            offset += chunk
        }
        val done = uploads.finish("u1")
        assertTrue(done is UploadManager.FinishResult.Done)
        val path = (done as UploadManager.FinishResult.Done).path
        assertTrue(path.endsWith("inbox/aura.apk"))
        assertTrue(File(path).readBytes().contentEquals(content))
    }

    @Test
    fun `a wrong hash discards the file`() {
        val uploads = manager()
        val content = "apk falso".toByteArray()
        uploads.begin("u2", "aura.apk", content.size.toLong(), sha256("otra cosa".toByteArray()))
        uploads.writeChunk("u2", 0, b64(content))
        val result = uploads.finish("u2")
        assertTrue(result is UploadManager.FinishResult.Rejected)
        assertFalse(File(tmp.root, "inbox/aura.apk").exists())
        assertFalse(File(tmp.root, "partial/u2.part").exists())
    }

    @Test
    fun `a size mismatch is rejected at finish`() {
        val uploads = manager()
        val content = "corto".toByteArray()
        uploads.begin("u3", "aura.apk", 999L, sha256(content))
        uploads.writeChunk("u3", 0, b64(content))
        assertTrue(uploads.finish("u3") is UploadManager.FinishResult.Rejected)
    }

    @Test
    fun `out of order chunks are rejected`() {
        val uploads = manager()
        val content = "datos".toByteArray()
        uploads.begin("u4", "aura.apk", content.size.toLong(), sha256(content))
        assertTrue(uploads.writeChunk("u4", 3, b64(content)) is UploadManager.ChunkResult.Rejected)
        assertTrue(uploads.writeChunk("u4", 0, b64(content)) is UploadManager.ChunkResult.Ok)
    }

    @Test
    fun `a retransmitted last chunk is re-acked without rewriting`() {
        val uploads = manager()
        val first = "primera parte ".toByteArray()
        val second = "segunda parte".toByteArray()
        val whole = first + second
        uploads.begin("u7", "aura.apk", whole.size.toLong(), sha256(whole))
        assertTrue(uploads.writeChunk("u7", 0, b64(first)) is UploadManager.ChunkResult.Ok)
        // El ack del chunk 0 se pierde y el cliente lo reenvía: Ok
        // otra vez, pero lo recibido NO se duplica.
        assertTrue(uploads.writeChunk("u7", 0, b64(first)) is UploadManager.ChunkResult.Ok)
        assertTrue(uploads.writeChunk("u7", 1, b64(second)) is UploadManager.ChunkResult.Ok)
        val done = uploads.finish("u7")
        assertTrue(done is UploadManager.FinishResult.Done)
        assertTrue(
            java.io.File((done as UploadManager.FinishResult.Done).path)
                .readBytes().contentEquals(whole),
        )
    }

    @Test
    fun `a retransmission of an older chunk is still rejected`() {
        val uploads = manager()
        val content = "datos".toByteArray()
        uploads.begin("u8", "aura.apk", content.size.toLong() * 3, sha256(content))
        assertTrue(uploads.writeChunk("u8", 0, b64(content)) is UploadManager.ChunkResult.Ok)
        assertTrue(uploads.writeChunk("u8", 1, b64(content)) is UploadManager.ChunkResult.Ok)
        // El chunk 0 ya no es «el último»: reenviarlo es desorden.
        assertTrue(uploads.writeChunk("u8", 0, b64(content)) is UploadManager.ChunkResult.Rejected)
    }

    @Test
    fun `path tricks are stripped to an inert basename, bad names never start`() {
        val uploads = manager()
        // A traversal attempt cannot escape the tray: sanitize
        // keeps only the basename, and the name that lands is
        // inert (nothing is executed or installed by name —
        // installs keep their own .apk check).
        assertEquals("passwd", UploadManager.sanitizeFileName("../../etc/passwd"))
        assertTrue(
            uploads.begin("u5a", "../../etc/passwd", 10, "a".repeat(64))
                is UploadManager.BeginResult.Ok,
        )
        // Since push_batch (29 Dec 2026) the tray is a general
        // file channel: a plain basename of any type is fine.
        assertTrue(
            uploads.begin("u5b", "troyano.sh", 10, "a".repeat(64))
                is UploadManager.BeginResult.Ok,
        )
        assertTrue(
            uploads.begin("u5c", "con espacio.apk", 10, "a".repeat(64))
                is UploadManager.BeginResult.Rejected,
        )
        assertTrue(
            uploads.begin("u5d", ".oculto", 10, "a".repeat(64))
                is UploadManager.BeginResult.Rejected,
        )
        assertTrue(
            uploads.begin("u5e", "ok.apk", UploadManager.MAX_UPLOAD_BYTES + 1, "a".repeat(64))
                is UploadManager.BeginResult.Rejected,
        )
        // El tope es 2 GiB (modelos, no solo APKs): el máximo exacto entra.
        assertEquals(2L * 1024 * 1024 * 1024, UploadManager.MAX_UPLOAD_BYTES)
        assertTrue(
            uploads.begin("u6", "ok.apk", UploadManager.MAX_UPLOAD_BYTES, "a".repeat(64))
                is UploadManager.BeginResult.Ok,
        )
        assertTrue(
            uploads.begin("u5f", "ok.apk", 10, "no-es-un-hash")
                is UploadManager.BeginResult.Rejected,
        )
    }

    @Test
    fun `sweepPartials removes leftovers from a previous life`() {
        val partialDir = File(tmp.root, "partial")
        partialDir.mkdirs()
        File(partialDir, "vieja1.part").writeBytes(byteArrayOf(1))
        File(partialDir, "vieja2.part").writeBytes(byteArrayOf(2))
        File(partialDir, "no-tocar.txt").writeBytes(byteArrayOf(3))
        val uploads = manager()
        assertEquals(2, uploads.sweepPartials())
        assertFalse(File(partialDir, "vieja1.part").exists())
        assertTrue(File(partialDir, "no-tocar.txt").exists())
        assertEquals(0, uploads.sweepPartials())
    }

    @Test
    fun `chunks for unknown uploads are rejected and abort cleans partials`() {
        val uploads = manager()
        assertTrue(uploads.writeChunk("nadie", 0, b64("x".toByteArray())) is UploadManager.ChunkResult.Rejected)
        val content = "parcial".toByteArray()
        uploads.begin("u6", "aura.apk", content.size.toLong(), sha256(content))
        uploads.writeChunk("u6", 0, b64(content))
        uploads.abort("u6")
        assertFalse(File(tmp.root, "partial/u6.part").exists())
        assertEquals(emptySet<String>(), uploads.activeUploads())
    }

    @Test
    fun `binary chunks land verified, duplicates and gaps carry the watermark`() {
        val uploads = manager()
        val content = ByteArray(600_000) { (it % 251).toByte() } // 3 chunks binarios
        assertTrue(
            uploads.begin("ub", "grande.apk", content.size.toLong(), sha256(content))
                is UploadManager.BeginResult.Ok,
        )
        val chunk = 256 * 1024
        val parts = (0 until 3).map { i ->
            content.copyOfRange(i * chunk, minOf((i + 1) * chunk, content.size))
        }
        // Un hueco se responde con la marca, sin abortar.
        val gap = uploads.writeBinaryChunk("ub", 1, parts[1])
        assertTrue(gap is UploadManager.BinaryResult.Gap)
        assertEquals(0, (gap as UploadManager.BinaryResult.Gap).nextSeq)
        // En orden: escribe y avanza.
        val w0 = uploads.writeBinaryChunk("ub", 0, parts[0])
        assertTrue(w0 is UploadManager.BinaryResult.Written)
        assertEquals(1, (w0 as UploadManager.BinaryResult.Written).nextSeq)
        // Un duplicado se re-confirma sin reescribir.
        val dup = uploads.writeBinaryChunk("ub", 0, parts[0])
        assertTrue(dup is UploadManager.BinaryResult.Duplicate)
        assertEquals(1, (dup as UploadManager.BinaryResult.Duplicate).nextSeq)
        assertTrue(uploads.writeBinaryChunk("ub", 1, parts[1]) is UploadManager.BinaryResult.Written)
        assertTrue(uploads.writeBinaryChunk("ub", 2, parts[2]) is UploadManager.BinaryResult.Written)
        assertEquals(3, uploads.nextSeq("ub"))
        val done = uploads.finish("ub")
        assertTrue(done is UploadManager.FinishResult.Done)
        val path = (done as UploadManager.FinishResult.Done).path
        assertTrue(File(path).readBytes().contentEquals(content))
    }

    @Test
    fun `a binary chunk over the cap is rejected, and an unknown upload too`() {
        val uploads = manager()
        val content = ByteArray(100) { it.toByte() }
        uploads.begin("uc", "a.apk", content.size.toLong(), sha256(content))
        val big = ByteArray(UploadManager.MAX_BINARY_CHUNK_BYTES + 1)
        assertTrue(
            uploads.writeBinaryChunk("uc", 0, big) is UploadManager.BinaryResult.Rejected,
        )
        assertTrue(
            uploads.writeBinaryChunk("no-existe", 0, content)
                is UploadManager.BinaryResult.Rejected,
        )
        assertEquals(null, uploads.nextSeq("no-existe"))
    }

    @Test
    fun `a retransmitted binary chunk does not corrupt the streamed hash`() {
        // El SHA-256 se alimenta al escribir (streaming): un chunk
        // duplicado se re-confirma SIN reescribir, así que tampoco
        // debe realimentar el digest — si lo hiciera, finish()
        // rechazaría una subida íntegra.
        val uploads = manager()
        val first = ByteArray(1_000) { (it % 253).toByte() }
        val second = ByteArray(500) { (it % 241).toByte() }
        val content = first + second
        uploads.begin("ud", "modelo.apk", content.size.toLong(), sha256(content))
        assertTrue(
            uploads.writeBinaryChunk("ud", 0, first) is UploadManager.BinaryResult.Written,
        )
        assertTrue(
            uploads.writeBinaryChunk("ud", 0, first) is UploadManager.BinaryResult.Duplicate,
        )
        assertTrue(
            uploads.writeBinaryChunk("ud", 1, second) is UploadManager.BinaryResult.Written,
        )
        val done = uploads.finish("ud")
        assertTrue(done is UploadManager.FinishResult.Done)
        val path = (done as UploadManager.FinishResult.Done).path
        assertTrue(File(path).readBytes().contentEquals(content))
    }
}
