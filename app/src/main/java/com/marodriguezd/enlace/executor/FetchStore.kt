package com.marodriguezd.enlace.executor

/**
 * Registry of prepared `fetch_batch` batches (29 Dec 2026):
 * metadata only — the bytes are read chunk by chunk with shell
 * identity when the client pulls (fetch_start), never held in
 * memory. A batch is born in the Executor's preflight (each file
 * stat'ed, with its per-file verdict) and dies when collected or
 * when the TTL sweep runs on the presence tick, like downloads.
 */
class FetchStore(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    data class FileEntry(
        val path: String,
        val name: String,
        val size: Long,
        val ok: Boolean,
        val detail: String = "",
    )

    data class Batch(
        val id: String,
        val files: List<FileEntry>,
        val createdMs: Long,
    )

    private val batches = LinkedHashMap<String, Batch>()

    @Synchronized
    fun put(batch: Batch) {
        batches[batch.id] = batch
        while (batches.size > MAX_BATCHES) {
            val oldest = batches.minByOrNull { it.value.createdMs }?.key ?: break
            batches.remove(oldest)
        }
    }

    @Synchronized
    fun get(id: String): Batch? = batches[id]

    @Synchronized
    fun remove(id: String) {
        batches.remove(id)
    }

    /** Drops batches older than the TTL; returns how many fell. */
    @Synchronized
    fun sweep(now: Long = nowMs()): Int {
        val expired = batches.filterValues { now - it.createdMs > TTL_MS }.keys
        expired.forEach { batches.remove(it) }
        return expired.size
    }

    private companion object {
        const val MAX_BATCHES = 4
        const val TTL_MS = 10 * 60_000L
    }
}
