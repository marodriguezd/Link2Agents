package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.FetchAckTracker
import com.marodriguezd.enlace.executor.FetchStore
import com.marodriguezd.enlace.executor.FetchStreamer
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sending half of fetch_batch, against a fake reader (fresh
 * critic, PR #37, M-3: this half had no test at all and the
 * Python fake masked a broken sender).
 */
class FetchStreamerTest {

    private class CollectingSink : FetchStreamer.Sink {
        val texts = mutableListOf<JSONObject>()
        val binaries = mutableListOf<ByteArray>()

        override fun text(frame: String) {
            synchronized(texts) { texts += JSONObject(frame) }
        }

        override fun binary(payload: ByteArray) {
            synchronized(binaries) { binaries += payload }
        }

        fun frames(type: String): List<JSONObject> =
            synchronized(texts) { texts.filter { it.getString("type") == type } }
    }

    private fun readerOf(files: Map<String, ByteArray>): (String, Long, Int) -> ByteArray? =
        { path, offset, length ->
            val data = files[path]
            when {
                data == null -> null
                offset >= data.size -> ByteArray(0)
                else -> data.copyOfRange(
                    offset.toInt(),
                    minOf(data.size.toLong(), offset + length).toInt(),
                )
            }
        }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `streams files with per-file hashes and skips preflight failures`() {
        val content = ByteArray(1000) { (it % 251).toByte() }
        val batch = FetchStore.Batch(
            "fetch-t1",
            listOf(
                FetchStore.FileEntry("/storage/emulated/0/a.bin", "a.bin", content.size.toLong(), true),
                FetchStore.FileEntry("/storage/emulated/0/roto", "roto", 0, false, "stat falló"),
                FetchStore.FileEntry("/storage/emulated/0/vacio", "vacio", 0, true),
            ),
            createdMs = 0,
        )
        val sink = CollectingSink()
        val outcome = FetchStreamer(
            readChunk = readerOf(mapOf("/storage/emulated/0/a.bin" to content)),
            chunkBytes = 256,
            windowChunks = 100,
        ).stream(batch, FetchAckTracker(), sink)

        assertTrue(outcome.completed)
        assertEquals(2, outcome.okCount)
        assertEquals(1, outcome.failCount)
        val sent = sink.binaries.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        assertTrue(sent.contentEquals(content))
        val ends = sink.frames("fetch_file_end")
        assertEquals(2, ends.size)
        assertEquals(sha256(content), ends[0].getString("sha256"))
        assertEquals(sha256(ByteArray(0)), ends[1].getString("sha256"))
    }

    @Test
    fun `the window holds until the client acks`() {
        val content = ByteArray(12) { it.toByte() }
        val batch = FetchStore.Batch(
            "fetch-t2",
            listOf(FetchStore.FileEntry("/storage/emulated/0/a", "a", 12, true)),
            createdMs = 0,
        )
        val sink = CollectingSink()
        val tracker = FetchAckTracker()
        val streamer = FetchStreamer(
            readChunk = readerOf(mapOf("/storage/emulated/0/a" to content)),
            chunkBytes = 4,
            windowChunks = 2,
            ackTimeoutMs = 5_000,
        )
        var outcome: FetchStreamer.Outcome? = null
        val thread = Thread { outcome = streamer.stream(batch, tracker, sink) }
        thread.start()
        // Dos chunks vuelan; el tercero espera el acuse.
        val deadline = System.currentTimeMillis() + 3_000
        while (sink.binaries.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(2, sink.binaries.size)
        Thread.sleep(150)
        assertEquals(2, sink.binaries.size)
        tracker.onAck(0, 2)
        thread.join(3_000)
        assertFalse(thread.isAlive)
        assertEquals(3, sink.binaries.size)
        assertTrue(outcome!!.completed)
        assertEquals(1, outcome!!.okCount)
    }

    @Test
    fun `an ack timeout aborts the whole batch, not just the file`() {
        val batch = FetchStore.Batch(
            "fetch-t3",
            listOf(
                FetchStore.FileEntry("/storage/emulated/0/a", "a", 12, true),
                FetchStore.FileEntry("/storage/emulated/0/b", "b", 4, true),
            ),
            createdMs = 0,
        )
        val sink = CollectingSink()
        val outcome = FetchStreamer(
            readChunk = readerOf(
                mapOf(
                    "/storage/emulated/0/a" to ByteArray(12),
                    "/storage/emulated/0/b" to ByteArray(4),
                ),
            ),
            chunkBytes = 4,
            windowChunks = 1,
            ackTimeoutMs = 200,
        ).stream(batch, FetchAckTracker(), sink)
        assertFalse(outcome.completed)
        assertTrue(outcome.abortDetail.contains("sin acuse"))
        assertEquals(1, outcome.failCount)
        // El segundo fichero nunca se anuncia.
        assertEquals(1, sink.frames("fetch_file").size)
    }

    @Test
    fun `cancellation wakes a stalled stream at once`() {
        val batch = FetchStore.Batch(
            "fetch-t4",
            listOf(FetchStore.FileEntry("/storage/emulated/0/a", "a", 12, true)),
            createdMs = 0,
        )
        val tracker = FetchAckTracker()
        val streamer = FetchStreamer(
            readChunk = readerOf(mapOf("/storage/emulated/0/a" to ByteArray(12))),
            chunkBytes = 4,
            windowChunks = 1,
            ackTimeoutMs = 60_000,
        )
        var outcome: FetchStreamer.Outcome? = null
        val thread = Thread { outcome = streamer.stream(batch, tracker, CollectingSink()) }
        thread.start()
        Thread.sleep(150)
        tracker.cancel()
        thread.join(3_000)
        assertFalse(thread.isAlive)
        val result = outcome ?: error("el streamer no devolvió resultado")
        assertFalse(result.completed)
        assertTrue(result.abortDetail.contains("cancelado"))
    }

    @Test
    fun `a read failure marks the file and the batch goes on`() {
        val batch = FetchStore.Batch(
            "fetch-t5",
            listOf(
                FetchStore.FileEntry("/storage/emulated/0/malo", "malo", 10, true),
                FetchStore.FileEntry("/storage/emulated/0/bueno", "bueno", 3, true),
            ),
            createdMs = 0,
        )
        val sink = CollectingSink()
        val outcome = FetchStreamer(
            readChunk = readerOf(mapOf("/storage/emulated/0/bueno" to byteArrayOf(1, 2, 3))),
            chunkBytes = 256,
            windowChunks = 100,
        ).stream(batch, FetchAckTracker(), sink)
        assertTrue(outcome.completed)
        assertEquals(1, outcome.okCount)
        assertEquals(1, outcome.failCount)
        val ends = sink.frames("fetch_file_end")
        assertFalse(ends[0].getBoolean("ok"))
        assertTrue(ends[1].getBoolean("ok"))
    }
}
