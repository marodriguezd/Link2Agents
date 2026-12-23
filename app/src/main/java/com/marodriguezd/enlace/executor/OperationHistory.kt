package com.marodriguezd.enlace.executor

import java.io.File
import org.json.JSONObject

/**
 * The visible, persistent history of executed orders: one JSON object
 * per line in a file in the app's private storage. Every attempt —
 * executed or rejected by the rails — is recorded with the counterpart
 * that asked for it, so what the agent did on the phone can always be
 * audited on the phone itself. Capped at [MAX_ENTRIES]; pure
 * `java.io` + org.json so it is unit-testable on the JVM.
 *
 * Since the command-queue design (piel TS, P2), this file is also the
 * channel's **ledger**: every entry carries a monotonic [Entry.seq],
 * the client-assigned command id ([Entry.cmd]) and its batch
 * ([Entry.batch]). A command appears first with status `accepted`
 * (queued) and again with status `final` when it executes — the
 * ledger folds both into one state, which is what makes dedupe and
 * `sync_history` possible after a reconnect.
 */
class OperationHistory(private val file: File) {

    data class Entry(
        val timestampMs: Long,
        val counterpart: String,
        val op: String,
        val summary: String,
        val ok: Boolean,
        val detail: String,
        val seq: Long = 0,
        val cmd: String = "",
        val batch: String = "",
        val status: String = STATUS_FINAL,
    ) {
        fun toJson(): String {
            val json = JSONObject()
            json.put("ts", timestampMs)
            json.put("counterpart", counterpart)
            json.put("op", op)
            json.put("summary", summary)
            json.put("ok", ok)
            json.put("detail", detail)
            json.put("seq", seq)
            if (cmd.isNotEmpty()) json.put("cmd", cmd)
            if (batch.isNotEmpty()) json.put("batch", batch)
            json.put("status", status)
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
                    seq = json.optLong("seq"),
                    cmd = json.optString("cmd"),
                    batch = json.optString("batch"),
                    status = json.optString("status", STATUS_FINAL),
                )
            }.getOrNull()
        }
    }

    /** Appends the entry, stamping its [Entry.seq] when unset. */
    @Synchronized
    fun record(entry: Entry) {
        val entries = load()
        val stamped = if (entry.seq > 0) {
            entry
        } else {
            entry.copy(seq = (entries.maxOfOrNull { it.seq } ?: 0) + 1)
        }
        val kept = (entries + stamped).takeLast(MAX_ENTRIES)
        file.parentFile?.mkdirs()
        file.writeText(kept.joinToString("\n") { it.toJson() } + "\n")
    }

    /** All entries, oldest first. Corrupt lines are skipped, never fatal. */
    @Synchronized
    fun load(): List<Entry> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { Entry.fromJson(it) }
    }

    companion object {
        const val MAX_ENTRIES = 500
        const val FILE_NAME = "operation_history.jsonl"
        const val STATUS_ACCEPTED = "accepted"
        const val STATUS_FINAL = "final"
    }
}

/**
 * The label the visible history shows for an entry. An `accepted`
 * entry is a command waiting in the queue — never a rejection:
 * rendering it as RECHAZADA (its `ok` is still false) made the
 * audit card contradict itself («RECHAZADA · aceptado en cola»),
 * found on device during the F2 verification pass, 22 dic 2026.
 */
fun historyEntryLabel(entry: OperationHistory.Entry): String = when {
    entry.status == OperationHistory.STATUS_ACCEPTED -> "EN COLA"
    entry.ok -> "OK"
    else -> "RECHAZADA"
}

/**
 * One page of a `history_sync` answer (23 Dec 2026): the full ledger
 * (up to [OperationHistory.MAX_ENTRIES] entries) in a single frame
 * outgrew the channel's frame limits and the sync silently failed
 * («sin history_sync de la app», twice in real use). The answer is
 * paged at [PAGE_SIZE]; the client follows `nextSince` while
 * `more` is true. Pure; unit-tested.
 */
object HistoryPager {

    const val PAGE_SIZE = 100

    data class Page(
        val entries: List<OperationHistory.Entry>,
        val more: Boolean,
        val nextSince: Long,
    )

    fun page(entries: List<OperationHistory.Entry>, requestedSince: Long): Page {
        val slice = entries.take(PAGE_SIZE)
        return Page(
            entries = slice,
            more = entries.size > slice.size,
            nextSince = slice.lastOrNull()?.seq ?: requestedSince,
        )
    }
}
