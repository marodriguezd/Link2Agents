package com.marodriguezd.enlace.executor

import java.io.File
import org.json.JSONObject

/**
 * The visible, persistent history of executed orders: one JSON object
 * per line in a file in the app's private storage. Every attempt —
 * executed or rejected by the rails — is recorded with the counterpart
 * that asked for it, so what Astel did on the phone can always be
 * audited on the phone itself. Capped at [MAX_ENTRIES]; pure
 * `java.io` + org.json so it is unit-testable on the JVM.
 */
class OperationHistory(private val file: File) {

    data class Entry(
        val timestampMs: Long,
        val counterpart: String,
        val op: String,
        val summary: String,
        val ok: Boolean,
        val detail: String,
    ) {
        fun toJson(): String {
            val json = JSONObject()
            json.put("ts", timestampMs)
            json.put("counterpart", counterpart)
            json.put("op", op)
            json.put("summary", summary)
            json.put("ok", ok)
            json.put("detail", detail)
            return json.toString()
        }

        companion object {
            fun fromJson(line: String): Entry? = runCatching {
                val json = JSONObject(line)
                Entry(
                    timestampMs = json.getLong("ts"),
                    counterpart = json.getString("counterpart"),
                    op = json.getString("op"),
                    summary = json.optString("summary"),
                    ok = json.getBoolean("ok"),
                    detail = json.optString("detail"),
                )
            }.getOrNull()
        }
    }

    @Synchronized
    fun record(entry: Entry) {
        val entries = (load() + entry).takeLast(MAX_ENTRIES)
        file.parentFile?.mkdirs()
        file.writeText(entries.joinToString("\n") { it.toJson() } + "\n")
    }

    /** All entries, oldest first. Corrupt lines are skipped, never fatal. */
    @Synchronized
    fun load(): List<Entry> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { Entry.fromJson(it) }
    }

    companion object {
        const val MAX_ENTRIES = 200
        const val FILE_NAME = "operation_history.jsonl"
    }
}
