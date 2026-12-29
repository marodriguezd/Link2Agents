package com.marodriguezd.enlace.executor

import java.security.MessageDigest
import org.json.JSONObject

/**
 * Cumulative per-file ack state for one running fetch batch,
 * with cancellation: when the client session closes, [cancel]
 * wakes any waiting streamer at once (fresh critic, PR #37,
 * H-1 — a dead client must not stall the batch file by file).
 */
class FetchAckTracker {
    private val lock = Object()
    private var index = -1
    private var upto = 0

    @Volatile
    var cancelled: Boolean = false
        private set

    fun onAck(index: Int, upto: Int) {
        synchronized(lock) {
            if (index > this.index) {
                this.index = index
                this.upto = upto
            } else if (index == this.index && upto > this.upto) {
                this.upto = upto
            }
            lock.notifyAll()
        }
    }

    fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    /** True when the client has acked at least [minUpto] chunks of [index]. */
    fun awaitUpto(index: Int, minUpto: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                if (cancelled) return false
                if (this.index > index) return true
                if (this.index == index && this.upto >= minUpto) return true
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return false
                lock.wait(remaining)
            }
        }
    }
}

/**
 * The sending half of `fetch_batch` (29 Dec 2026), extracted
 * from the service so the protocol is unit-testable (fresh
 * critic, PR #37, M-3): for each prepared file, a `fetch_file`
 * frame, its binary chunks read with shell identity through
 * [readChunk] (windowed by the client's `fetch_ack` — the
 * upload discipline in reverse), and a `fetch_file_end` with
 * the SHA-256 of exactly what was sent.
 *
 * Failure discipline: a file that fails (read error, short
 * read, internal exception) is marked and the batch goes on;
 * an ack timeout or a cancellation aborts the WHOLE batch — a
 * client that stopped acking will not ack the next file either
 * (H-1). The returned [Outcome.completed] distinguishes a loop
 * that ran to the end from an aborted one, so the closing
 * `fetch_finish` never claims success for an aborted batch
 * (C-1's honesty tail).
 */
class FetchStreamer(
    private val readChunk: (path: String, offset: Long, length: Int) -> ByteArray?,
    private val chunkBytes: Int = CHUNK_BYTES,
    private val windowChunks: Int = WINDOW_CHUNKS,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
) {

    interface Sink {
        fun text(frame: String)
        fun binary(payload: ByteArray)
    }

    data class Outcome(
        val okCount: Int,
        val failCount: Int,
        val completed: Boolean,
        val abortDetail: String = "",
    )

    private enum class FileResult { OK, FAILED, ABORT_TIMEOUT, ABORT_CANCELLED }

    fun stream(batch: FetchStore.Batch, tracker: FetchAckTracker, sink: Sink): Outcome {
        var ok = 0
        var fail = 0
        for ((index, entry) in batch.files.withIndex()) {
            if (tracker.cancelled) {
                return Outcome(ok, fail, completed = false, abortDetail = "cancelado: la sesión se cerró")
            }
            sink.text(
                JSONObject()
                    .put("type", "fetch_file")
                    .put("batchId", batch.id)
                    .put("index", index)
                    .put("name", entry.name)
                    .put("size", entry.size)
                    .put("ok", entry.ok)
                    .put("detail", entry.detail)
                    .toString(),
            )
            if (!entry.ok) {
                fail++
                continue
            }
            val result = runCatching { streamFile(batch.id, index, entry, tracker, sink) }
            when {
                result.getOrNull() == FileResult.OK -> ok++
                result.getOrNull() == FileResult.ABORT_TIMEOUT -> {
                    return Outcome(ok, fail + 1, completed = false, abortDetail = "sin acuse del cliente (timeout)")
                }
                result.getOrNull() == FileResult.ABORT_CANCELLED -> {
                    return Outcome(ok, fail + 1, completed = false, abortDetail = "cancelado: la sesión se cerró")
                }
                else -> {
                    fail++
                    if (result.isFailure) {
                        runCatching {
                            sink.text(
                                fileEnd(
                                    batch.id, index, ok = false, sha256 = "",
                                    detail = "error interno: ${result.exceptionOrNull()?.message}",
                                ),
                            )
                        }
                    }
                }
            }
        }
        return Outcome(ok, fail, completed = true)
    }

    private fun streamFile(
        batchId: String,
        index: Int,
        entry: FetchStore.FileEntry,
        tracker: FetchAckTracker,
        sink: Sink,
    ): FileResult {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        var sentChunks = 0
        var failure: String? = null
        var abort: FileResult? = null
        while (offset < entry.size) {
            if (sentChunks >= windowChunks &&
                !tracker.awaitUpto(index, sentChunks - windowChunks + 1, ackTimeoutMs)
            ) {
                abort = if (tracker.cancelled) FileResult.ABORT_CANCELLED else FileResult.ABORT_TIMEOUT
                failure = if (tracker.cancelled) "cancelado" else "sin acuse del cliente (timeout)"
                break
            }
            val want = minOf(chunkBytes.toLong(), entry.size - offset).toInt()
            val data = readChunk(entry.path, offset, want)
            when {
                data == null -> {
                    failure = "la ruta shell no responde"
                    break
                }
                data.isEmpty() -> {
                    failure = "lectura vacía antes del tamaño declarado"
                    break
                }
                else -> {
                    sink.binary(data)
                    digest.update(data)
                    offset += data.size
                    sentChunks++
                }
            }
        }
        val ok = failure == null && offset == entry.size
        sink.text(
            fileEnd(
                batchId, index, ok,
                sha256 = if (ok) digest.digest().joinToString("") { "%02x".format(it) } else "",
                detail = failure ?: "",
            ),
        )
        return when {
            abort != null -> abort
            ok -> FileResult.OK
            else -> FileResult.FAILED
        }
    }

    private fun fileEnd(
        batchId: String,
        index: Int,
        ok: Boolean,
        sha256: String,
        detail: String,
    ): String = JSONObject()
        .put("type", "fetch_file_end")
        .put("batchId", batchId)
        .put("index", index)
        .put("ok", ok)
        .put("sha256", sha256)
        .put("detail", detail)
        .toString()

    companion object {
        const val CHUNK_BYTES = 256 * 1024
        const val WINDOW_CHUNKS = 8
        const val ACK_TIMEOUT_MS = 30_000L
    }
}
