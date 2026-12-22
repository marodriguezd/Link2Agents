package com.marodriguezd.enlace.executor

import java.security.MessageDigest
import java.util.Base64

/**
 * Holds one-shot downloads for the client (piece 3 of F2: screenshot
 * images): bytes produced by an operation wait here under an id; the
 * client pulls them with download_start and receives base64 chunks
 * mirroring the upload protocol. One download per id, removed once
 * fully sent. Pure JVM logic.
 */
class DownloadStore(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    private data class Item(val bytes: ByteArray, val createdMs: Long)

    private val items = mutableMapOf<String, Item>()

    data class Meta(val sizeBytes: Int, val sha256: String, val chunkCount: Int)

    @Synchronized
    fun put(id: String, bytes: ByteArray): Meta {
        items[id] = Item(bytes, nowMs())
        // F5: an uncollected screenshot must not live forever — keep
        // only the newest few downloads.
        while (items.size > MAX_ITEMS) {
            val oldest = items.minByOrNull { it.value.createdMs }?.key ?: break
            items.remove(oldest)
        }
        return metaOf(bytes)
    }

    /** F5: drops downloads older than the TTL; returns how many fell. */
    @Synchronized
    fun sweep(now: Long = nowMs()): Int {
        val expired = items.filterValues { now - it.createdMs > TTL_MS }.keys
        expired.forEach { items.remove(it) }
        return expired.size
    }

    @Synchronized
    fun meta(id: String): Meta? = items[id]?.let { metaOf(it.bytes) }

    /** Chunk [seq] as base64, or null when out of range / unknown id. */
    @Synchronized
    fun chunkBase64(id: String, seq: Int): String? {
        val item = items[id] ?: return null
        val start = seq * CHUNK_BYTES
        if (start < 0 || start >= item.bytes.size) return null
        val end = minOf(start + CHUNK_BYTES, item.bytes.size)
        return Base64.getEncoder().encodeToString(item.bytes.copyOfRange(start, end))
    }

    @Synchronized
    fun chunkCount(id: String): Int? = items[id]?.let {
        (it.bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES
    }

    @Synchronized
    fun remove(id: String) {
        items.remove(id)
    }

    private fun metaOf(bytes: ByteArray): Meta {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return Meta(
            sizeBytes = bytes.size,
            sha256 = sha,
            chunkCount = (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES,
        )
    }

    companion object {
        const val CHUNK_BYTES = 24 * 1024
        const val TTL_MS = 10 * 60_000L
        const val MAX_ITEMS = 3
    }
}
