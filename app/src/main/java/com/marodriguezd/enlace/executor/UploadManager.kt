package com.marodriguezd.enlace.executor

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Receives APK uploads over the channel (piece 2 of F2): this
 * manager reassembles the file under the app cache and only
 * releases it — into the uploads inbox, an install-allowed
 * directory — when the received size and SHA-256 match what
 * `upload_start` declared. A partial or corrupt upload never
 * becomes installable.
 *
 * Two data paths feed the same sessions (F3): the original one —
 * base64 chunks in text frames, ack per chunk — and the fast one:
 * raw chunks in binary frames with a cumulative-ack window
 * ([writeBinaryChunk]). The final size + SHA-256 verification is
 * identical for both.
 *
 * Pure `java.io`: unit-testable on the JVM.
 */
class UploadManager(
    private val partialDir: File,
    private val inboxDir: File,
) {

    private class Session(
        val uploadId: String,
        val fileName: String,
        val expectedSize: Long,
        val expectedSha256: String,
        val partialFile: File,
        val stream: OutputStream,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var nextSeq: Int = 0,
        var received: Long = 0,
    )

    private val sessions = mutableMapOf<String, Session>()

    sealed interface BeginResult {
        data object Ok : BeginResult
        data class Rejected(val reason: String) : BeginResult
    }

    sealed interface ChunkResult {
        data object Ok : ChunkResult
        data class Rejected(val reason: String) : ChunkResult
    }

    /** Outcome of a binary chunk (F3), always carrying the watermark. */
    sealed interface BinaryResult {
        /** The chunk in order was written; the watermark advanced. */
        data class Written(val nextSeq: Int) : BinaryResult

        /** Already written before (a retransmission): nothing to do. */
        data class Duplicate(val nextSeq: Int) : BinaryResult

        /**
         * A later chunk arrived before an earlier one: not fatal —
         * the sender rewinds to [nextSeq] and resends from there.
         */
        data class Gap(val nextSeq: Int) : BinaryResult

        /** Fatal for this upload (unknown id, oversize, overflow). */
        data class Rejected(val reason: String) : BinaryResult
    }

    sealed interface FinishResult {
        data class Done(val path: String) : FinishResult
        data class Rejected(val reason: String) : FinishResult
    }

    @Synchronized
    fun begin(uploadId: String, fileName: String, sizeBytes: Long, sha256: String): BeginResult {
        if (uploadId.isBlank() || uploadId.length > 64) {
            return BeginResult.Rejected("uploadId no válido")
        }
        val safeName = sanitizeFileName(fileName)
            ?: return BeginResult.Rejected("nombre de fichero no permitido: $fileName")
        if (sizeBytes <= 0 || sizeBytes > MAX_UPLOAD_BYTES) {
            return BeginResult.Rejected("tamaño fuera de rango: $sizeBytes (máx $MAX_UPLOAD_BYTES)")
        }
        if (!SHA256_REGEX.matches(sha256)) {
            return BeginResult.Rejected("sha256 no válido")
        }
        if (sessions.containsKey(uploadId)) {
            return BeginResult.Rejected("ya hay una subida con ese id")
        }
        partialDir.mkdirs()
        val partialFile = File(partialDir, "$uploadId.part")
        partialFile.delete()
        sessions[uploadId] = Session(
            uploadId = uploadId,
            fileName = safeName,
            expectedSize = sizeBytes,
            expectedSha256 = sha256.lowercase(),
            partialFile = partialFile,
            // Buffered (F3): the unbuffered stream made every chunk
            // a filesystem call; the buffer is flushed on close,
            // before the size + SHA-256 verification in finish().
            stream = BufferedOutputStream(FileOutputStream(partialFile), BUFFER_BYTES),
        )
        return BeginResult.Ok
    }

    @Synchronized
    fun writeChunk(uploadId: String, seq: Int, base64Data: String): ChunkResult {
        val session = sessions[uploadId]
            ?: return ChunkResult.Rejected("subida desconocida: $uploadId")
        if (seq == session.nextSeq - 1 && session.nextSeq > 0) {
            // Retransmisión del último chunk aceptado: su ack pudo
            // perderse por el camino y el cliente lo reenvía. Re-ack
            // idempotente SIN reescribir (lo recibido no cambia); la
            // integridad del conjunto la garantiza el SHA-256 que
            // finish verifica contra lo declarado en upload_start.
            return ChunkResult.Ok
        }
        if (seq != session.nextSeq) {
            return ChunkResult.Rejected("seq esperado ${session.nextSeq}, recibido $seq")
        }
        val bytes = runCatching { Base64.getDecoder().decode(base64Data) }.getOrNull()
            ?: return ChunkResult.Rejected("chunk no es base64 válido")
        if (bytes.size > MAX_CHUNK_BYTES) {
            return ChunkResult.Rejected("chunk demasiado grande: ${bytes.size}")
        }
        if (session.received + bytes.size > session.expectedSize) {
            return ChunkResult.Rejected("la subida supera el tamaño declarado")
        }
        session.stream.write(bytes)
        session.digest.update(bytes)
        session.received += bytes.size
        session.nextSeq += 1
        return ChunkResult.Ok
    }

    /**
     * One raw chunk of the binary path (F3): same sequence
     * discipline as [writeChunk] without the base64 step, and with
     * the watermark always reported so the sender can run a window
     * instead of stop-and-wait. Out-of-order arrivals are answered,
     * not aborted: a duplicate is re-acked from the watermark and
     * a gap tells the sender where to rewind to.
     */
    @Synchronized
    fun writeBinaryChunk(
        uploadId: String,
        seq: Int,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ): BinaryResult {
        val session = sessions[uploadId]
            ?: return BinaryResult.Rejected("subida desconocida: $uploadId")
        if (length < 0 || offset < 0 || offset + length > bytes.size) {
            return BinaryResult.Rejected("rango de chunk no válido")
        }
        if (length > MAX_BINARY_CHUNK_BYTES) {
            return BinaryResult.Rejected("chunk demasiado grande: $length")
        }
        if (seq < session.nextSeq) return BinaryResult.Duplicate(session.nextSeq)
        if (seq > session.nextSeq) return BinaryResult.Gap(session.nextSeq)
        if (session.received + length > session.expectedSize) {
            return BinaryResult.Rejected("la subida supera el tamaño declarado")
        }
        session.stream.write(bytes, offset, length)
        session.digest.update(bytes, offset, length)
        session.received += length
        session.nextSeq += 1
        return BinaryResult.Written(session.nextSeq)
    }

    /** The upload's current watermark, or null when there is none. */
    @Synchronized
    fun nextSeq(uploadId: String): Int? = sessions[uploadId]?.nextSeq

    @Synchronized
    fun finish(uploadId: String): FinishResult {
        val session = sessions.remove(uploadId)
            ?: return FinishResult.Rejected("subida desconocida: $uploadId")
        session.stream.close()
        if (session.received != session.expectedSize) {
            session.partialFile.delete()
            return FinishResult.Rejected(
                "tamaño recibido ${session.received} ≠ declarado ${session.expectedSize}",
            )
        }
        // The digest was fed chunk by chunk as the bytes were
        // written (both paths), so verification costs no re-read —
        // at 2 GiB a second full pass over flash is real time.
        val actualSha = session.digest.digest().joinToString("") { "%02x".format(it) }
        if (actualSha != session.expectedSha256) {
            session.partialFile.delete()
            return FinishResult.Rejected("sha256 no coincide (recibido $actualSha)")
        }
        inboxDir.mkdirs()
        val target = File(inboxDir, session.fileName)
        // Same filesystem (both dirs live under the app's cacheDir):
        // a rename lands the file whole; a copy would move every
        // byte a second time. Fall back to copying if the rename
        // refuses (it should not, here).
        if (!session.partialFile.renameTo(target)) {
            session.partialFile.copyTo(target, overwrite = true)
            session.partialFile.delete()
        }
        return FinishResult.Done(target.absolutePath)
    }

    /** Drops an in-flight upload, deleting its partial file. */
    @Synchronized
    fun abort(uploadId: String) {
        val session = sessions.remove(uploadId) ?: return
        runCatching { session.stream.close() }
        session.partialFile.delete()
    }

    /**
     * F5: deletes every leftover partial file (uploads that died with
     * a previous process or a dropped session). Run at service start;
     * returns how many partials were swept.
     */
    @Synchronized
    fun sweepPartials(): Int {
        if (!partialDir.exists()) return 0
        val partials = partialDir.listFiles { f -> f.name.endsWith(".part") } ?: return 0
        var swept = 0
        partials.forEach { if (it.delete()) swept++ }
        return swept
    }

    @Synchronized
    fun activeUploads(): Set<String> = sessions.keys.toSet()

    companion object {
        const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024
        const val MAX_CHUNK_BYTES = 32 * 1024

        /** Largest raw chunk the binary path (F3) accepts: 1 MiB. */
        const val MAX_BINARY_CHUNK_BYTES = 1024 * 1024

        /** Write buffer of an upload session's stream (F3). */
        const val BUFFER_BYTES = 256 * 1024
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

        /**
         * Any plain basename is acceptable — no paths, no tricks.
         * The rail was `.apk`-only while uploads existed only to be
         * installed; push_batch (29 Dec 2026) made the tray a
         * general file channel (a batch of one is the delivery),
         * and a name in the tray is inert: nothing there is ever
         * executed or installed by name — installs still demand
         * the `.apk` suffix at their own check, and deliveries
         * copy bytes to a validated destination.
         */
        private val SAFE_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

        /** Only a plain basename is acceptable — no paths, no tricks. */
        fun sanitizeFileName(name: String): String? {
            val base = name.substringAfterLast('/').substringAfterLast('\\')
            return if (SAFE_NAME_REGEX.matches(base)) base else null
        }
    }
}
