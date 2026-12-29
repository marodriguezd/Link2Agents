package com.marodriguezd.enlace.executor

import android.annotation.SuppressLint
import java.io.InputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * The pure half of `push_batch` (29 Dec 2026): manifest parsing,
 * the destination rails and the delivery scripts' output parsing.
 * No Android, no I/O beyond the digest helper — everything here is
 * unit-tested directly.
 *
 * push_batch is the delivery, generalized: the parked one-file
 * `deliver_file` design folds into it — a batch of one IS the
 * delivery, so there is exactly one send route in the catalog.
 * The client uploads each file first through the existing upload
 * channel (which lands it in the tray with its SHA-256 already
 * verified in streaming); the manifest then names, per file, the
 * tray path and where it must land:
 *
 * - `downloads`: /storage/emulated/0/Download[/subdir]
 * - `external`: /storage/emulated/0/Android/data/<pkg>/files[/subdir]
 *   (fleet package required)
 * - `files_dir`: the app's private files dir via `run-as`
 *   (debuggable builds only — the shell identity cannot write
 *   another app's /data/data, and there is no root by rail)
 *
 * The Executor copies with shell identity and verifies size +
 * SHA-256 AT THE DESTINATION before it calls a file delivered;
 * a failed file never fails the batch silently — every file
 * carries its own verdict in the result.
 */
object PushFiles {

    const val MAX_FILES = FetchFiles.MAX_FILES
    const val MAX_FILE_BYTES = FetchFiles.MAX_FILE_BYTES
    const val MAX_TOTAL_BYTES = FetchFiles.MAX_TOTAL_BYTES

    const val DEST_DOWNLOADS = "downloads"
    const val DEST_EXTERNAL = "external"
    const val DEST_FILES_DIR = "files_dir"
    val DESTS = setOf(DEST_DOWNLOADS, DEST_EXTERNAL, DEST_FILES_DIR)

    /** Where the staging area lives (shell territory). */
    const val STAGING_ROOT = FetchFiles.STAGING_ROOT

    private val SUBDIR_SEGMENT = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
    private const val MAX_SUBDIR_SEGMENTS = 8

    data class Item(
        /** Tray path of the uploaded file (app-private inbox). */
        val path: String,
        /** Plain basename of [path] — also the destination name. */
        val name: String,
        val dest: String,
        /** Fleet package; required for external/files_dir. */
        val pkg: String?,
        /** Validated relative subdir ("" = the destination root). */
        val subdir: String,
        val overwrite: Boolean,
    )

    sealed class Parsed {
        data class Ok(val items: List<Item>) : Parsed()
        data class Error(val detail: String) : Parsed()
    }

    /**
     * Parses the `files` argument: a JSON array of objects with
     * `path` and `dest` required, `package`/`subdir`/`overwrite`
     * optional. Shape errors fail the whole manifest (the client
     * built it wrong); per-file runtime failures are verdicts,
     * not parse errors.
     */
    fun parseManifest(raw: String): Parsed {
        val array = runCatching { JSONArray(raw) }.getOrNull()
            ?: return Parsed.Error("files no es un array JSON")
        if (array.length() == 0) return Parsed.Error("el lote está vacío")
        if (array.length() > MAX_FILES) {
            return Parsed.Error("el lote supera el tope de $MAX_FILES ficheros")
        }
        val items = ArrayList<Item>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
                ?: return Parsed.Error("la entrada $i no es un objeto")
            val path = obj.optString("path").trim()
            if (path.isEmpty()) return Parsed.Error("la entrada $i no trae path")
            // The tray name rail is the upload rail: one source.
            val name = UploadManager.sanitizeFileName(path)
                ?: return Parsed.Error("nombre de fichero fuera de los raíles: $path")
            if (name != path.substringAfterLast('/')) {
                return Parsed.Error("path sin nombre plano al final: $path")
            }
            val dest = obj.optString("dest").trim()
            if (dest !in DESTS) {
                return Parsed.Error("destino fuera de la lista en la entrada $i: $dest")
            }
            val pkg = obj.optString("package").trim().ifEmpty { null }
            val subdir = obj.optString("subdir").trim()
            if (!isValidSubdir(subdir)) {
                return Parsed.Error("subdir fuera de los raíles en la entrada $i: $subdir")
            }
            val overwrite = when (val ow = obj.optString("overwrite").trim()) {
                "", "false" -> false
                "true" -> true
                else -> return Parsed.Error("overwrite debe ser true/false en la entrada $i: $ow")
            }
            items.add(Item(path, name, dest, pkg, subdir, overwrite))
        }
        return Parsed.Ok(items)
    }

    /**
     * A subdir is a short chain of plain relative segments: no
     * absolute paths, no `.`/`..`, no empty segments, no tricks.
     */
    fun isValidSubdir(subdir: String): Boolean {
        if (subdir.isEmpty()) return true
        if (subdir.startsWith("/") || subdir.endsWith("/")) return false
        val segments = subdir.split('/')
        if (segments.size > MAX_SUBDIR_SEGMENTS) return false
        return segments.all { it != "." && it != ".." && SUBDIR_SEGMENT.matches(it) }
    }

    /** Absolute destination directory for the shared-storage dests. */
    fun sharedDestDir(item: Item): String = when (item.dest) {
        DEST_DOWNLOADS -> "/storage/emulated/0/Download" + subdirSuffix(item)
        DEST_EXTERNAL -> "/storage/emulated/0/Android/data/${item.pkg}/files" + subdirSuffix(item)
        else -> throw IllegalArgumentException("no es un destino compartido: ${item.dest}")
    }

    /** files_dir directory relative to the app's data dir (run-as cwd). */
    fun filesDirRelDir(item: Item): String = "files" + subdirSuffix(item)

    /**
     * The full destination path, as reported in the verdict.
     * The "/data/data/…" literal is a display string for another
     * app's private dir — the app process never opens it (the
     * write itself goes through run-as with shell identity), so
     * the SdCardPath rail, which guards the app's own file
     * access, does not apply here (same call as FetchFiles).
     */
    @SuppressLint("SdCardPath")
    fun destDisplay(item: Item): String = when (item.dest) {
        DEST_FILES_DIR -> "/data/data/${item.pkg}/" + filesDirRelDir(item) + "/" + item.name
        else -> sharedDestDir(item) + "/" + item.name
    }

    private fun subdirSuffix(item: Item): String =
        if (item.subdir.isEmpty()) "" else "/" + item.subdir

    /** What a delivery script answered, parsed pure. */
    sealed class DeliverOutcome {
        /** Destination verified: its SHA-256 and size. */
        data class Verified(val sha256: String, val size: Long) : DeliverOutcome()
        /** The destination already held the file and overwrite was off. */
        object DestExists : DeliverOutcome()
        /** files_dir only: the package is not debuggable for run-as. */
        object NotDebuggable : DeliverOutcome()
        /** The destination path is a symlink: never written through. */
        object DestSymlink : DeliverOutcome()
        /** Anything else the script reported (marker line). */
        data class Failed(val detail: String) : DeliverOutcome()
    }

    /**
     * Parses a delivery script's stdout. Success prints exactly
     * two lines: the sha256sum line ("<hex>  <path>") and the
     * size; refusals print one marker line (DEST_EXISTE,
     * NO_DEBUGGABLE, FALLO_*).
     */
    fun parseDeliverOutput(stdout: String): DeliverOutcome {
        val lines = stdout.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val first = lines.firstOrNull().orEmpty()
        return when {
            first == "DEST_EXISTE" -> DeliverOutcome.DestExists
            first == "NO_DEBUGGABLE" -> DeliverOutcome.NotDebuggable
            first == "DEST_ENLACE" -> DeliverOutcome.DestSymlink
            first.startsWith("FALLO") -> DeliverOutcome.Failed("el script de entrega dijo: $first")
            lines.size >= 2 -> {
                val sha = first.split(' ').firstOrNull().orEmpty()
                val size = lines[1].toLongOrNull()
                if (sha.length == 64 && size != null) {
                    DeliverOutcome.Verified(sha.lowercase(), size)
                } else {
                    DeliverOutcome.Failed("salida de entrega irreconocible: ${stdout.take(120)}")
                }
            }
            else -> DeliverOutcome.Failed("salida de entrega vacía o irreconocible")
        }
    }

    /** Streaming SHA-256 of a source the app process can read. */
    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
