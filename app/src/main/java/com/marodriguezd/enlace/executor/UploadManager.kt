package com.marodriguezd.enlace.executor

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Receives APK uploads over the channel (piece 2 of F2): the frames
 * are capped at 64 KiB, so the client sends the file in base64 chunks;
 * this manager reassembles it under the app cache and only releases
 * it — into the uploads inbox, an install-allowed directory — when
 * the received size and SHA-256 match what `upload_start` declared.
 * A partial or corrupt upload never becomes installable.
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
        val stream: FileOutputStream,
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
            stream = FileOutputStream(partialFile),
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
        session.received += bytes.size
        session.nextSeq += 1
        return ChunkResult.Ok
    }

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
        val actualSha = sha256Of(session.partialFile)
        if (actualSha != session.expectedSha256) {
            session.partialFile.delete()
            return FinishResult.Rejected("sha256 no coincide (recibido $actualSha)")
        }
        inboxDir.mkdirs()
        val target = File(inboxDir, session.fileName)
        session.partialFile.copyTo(target, overwrite = true)
        session.partialFile.delete()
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

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024
        const val MAX_CHUNK_BYTES = 32 * 1024
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val SAFE_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*\\.apk$")

        /** Only a plain `.apk` basename is acceptable — no paths, no tricks. */
        fun sanitizeFileName(name: String): String? {
            val base = name.substringAfterLast('/').substringAfterLast('\\')
            return if (SAFE_NAME_REGEX.matches(base)) base else null
        }
    }
}
