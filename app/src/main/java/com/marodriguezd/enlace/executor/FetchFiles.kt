package com.marodriguezd.enlace.executor

import android.annotation.SuppressLint
import org.json.JSONArray

/**
 * The pure half of `fetch_batch` (29 Dec 2026): parsing and rails
 * for the many-files-at-once harvest, the "many files" face of
 * the large-payload loop. The measured wound: harvesting 80 SRT
 * files from a bench run went file by file over the channel and
 * took an hour of drip; the owner ended up authorizing Wi-Fi ADB
 * to pull them in one go. Enlace's north star is to be the
 * owner's hands and eyes always — ADB-grade flexibility, through
 * Enlace's own frame.
 *
 * Rails (the op's, declared in the catalog):
 * - `paths` is a JSON array of absolute paths, 1..[MAX_FILES].
 * - Each path must be canonical (no `..`, no empty segments
 *   beyond the root) and live under shared storage
 *   (/storage/emulated/0/, with /sdcard/ normalized to it) or the
 *   channel's own staging area (/data/local/tmp/enlace/).
 *   App-private storage (/data/data) is out of this op: it is
 *   run-as territory (the delivery side's files_dir case).
 * - Per-file and total size caps are enforced after the stat
 *   preflight, in the Executor.
 *
 * The SdCardPath suppression: the "/sdcard" literals here are
 * validation rails over path STRINGS the client sends (the alias
 * is normalized to the canonical root before anything is read);
 * no file is ever opened through them — the read itself goes
 * through the shell service on the validated canonical path.
 */
@SuppressLint("SdCardPath")
object FetchFiles {

    const val MAX_FILES = 200
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

    const val SHARED_ROOT = "/storage/emulated/0"
    const val STAGING_ROOT = "/data/local/tmp/enlace"

    sealed interface Parsed {
        data class Ok(val paths: List<String>) : Parsed
        data class Error(val detail: String) : Parsed
    }

    /** Parses the `paths` arg: a JSON array of path strings. */
    fun parsePaths(raw: String): Parsed {
        val array = runCatching { JSONArray(raw) }.getOrNull()
            ?: return Parsed.Error("paths debe ser un array JSON de rutas")
        if (array.length() == 0) return Parsed.Error("paths vacío: nada que traer")
        if (array.length() > MAX_FILES) {
            return Parsed.Error("paths: ${array.length()} ficheros superan el tope de $MAX_FILES")
        }
        val paths = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            if (item !is String) return Parsed.Error("paths[$i] no es una ruta (string)")
            paths += item
        }
        return Parsed.Ok(paths)
    }

    /**
     * Normalizes and validates one path; returns the canonical
     * path or null when it breaks the rails. /sdcard is rewritten
     * to the real shared-storage root.
     */
    fun validatePath(raw: String): String? {
        var path = raw.trim()
        if (path == "/sdcard") path = SHARED_ROOT
        if (path.startsWith("/sdcard/")) path = SHARED_ROOT + path.removePrefix("/sdcard")
        if (!path.startsWith("/")) return null
        if (path.contains('\u0000')) return null
        val segments = path.split('/')
        if (segments.any { it == ".." }) return null
        val underShared = path == SHARED_ROOT || path.startsWith("$SHARED_ROOT/")
        val underStaging = path == STAGING_ROOT || path.startsWith("$STAGING_ROOT/")
        if (!underShared && !underStaging) return null
        // The roots themselves are directories, never a file.
        if (path == SHARED_ROOT || path == STAGING_ROOT) return null
        return path
    }

    /** The file's display name: its last path segment. */
    fun nameOf(path: String): String = path.substringAfterLast('/')

    /** One file's preflight stat: resolved path, size, regularity. */
    data class StatResult(val resolvedPath: String, val size: Long, val isRegular: Boolean)

    /**
     * Parses the fetchStat output: line 1 is the resolved path
     * (or SIN_RUTA when realpath failed), line 2 the stat of the
     * resolved path ("1234 regular file"). Null when the output
     * is not a successful stat (missing file, error text). A
     * zero-byte file reads "regular empty file" in GNU stat —
     * both wordings count as regular (fresh critic, PR #37, M-2);
     * what the A059's toybox prints is verified on device.
     */
    fun parseStat(stdout: String): StatResult? {
        val lines = stdout.trim().lines()
        if (lines.size < 2) return null
        val resolved = lines[0].trim()
        if (resolved.isEmpty() || resolved == "SIN_RUTA") return null
        val statLine = lines[1].trim()
        val size = statLine.substringBefore(' ').toLongOrNull() ?: return null
        if (size < 0) return null
        val isRegular = statLine.contains("regular file") ||
            statLine.contains("regular empty file")
        return StatResult(resolved, size, isRegular)
    }
}
