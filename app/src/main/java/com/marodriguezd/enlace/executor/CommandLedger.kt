package com.marodriguezd.enlace.executor

/**
 * The command ledger (piel TS design, P2): the queue's memory, folded
 * over the persistent [OperationHistory]. Every command carries a
 * client-assigned unique id (`cmd`); the app records `accepted` when
 * it enters the queue and `final` when it executes. Folding both
 * gives each command's state — which is what powers:
 *
 * - **dedupe**: a resent command whose final entry exists is never
 *   executed twice; its recorded result is answered instead. One
 *   that is only accepted is already queued and is not re-queued.
 * - **batch_status**: the folded states of a batch's commands.
 * - **sync_history**: entries after a sequence number, so a client
 *   that reconnects collects exactly what it missed.
 *
 * The guarantee window is the retained history (last
 * [OperationHistory.MAX_ENTRIES] entries): inside it, dedupe is
 * exact; the design records this bound openly.
 */
class CommandLedger(private val history: OperationHistory) {

    data class CommandState(
        val cmd: String,
        val op: String,
        val batch: String,
        /** `queued` while only accepted, `done` once a final entry exists. */
        val status: String,
        val ok: Boolean,
        val detail: String,
        val seq: Long,
    )

    /**
     * Atomically records the acceptance if the command is new.
     * Returns false when the command was already known (queued or
     * done) — the caller then answers from [stateOf] instead.
     */
    @Synchronized
    fun acceptIfNew(cmd: String, batch: String, order: Order, counterpart: String): Boolean {
        if (stateOf(cmd) != null) return false
        accept(cmd, batch, order, counterpart)
        return true
    }

    /** Records the acceptance of a command entering the queue. */
    fun accept(cmd: String, batch: String, order: Order, counterpart: String) {
        history.record(
            OperationHistory.Entry(
                timestampMs = System.currentTimeMillis(),
                counterpart = counterpart,
                op = order.op,
                summary = order.args.entries.joinToString(" ") { (k, v) -> "$k=$v" }.take(160),
                ok = false,
                detail = "aceptado en cola",
                cmd = cmd,
                batch = batch,
                status = OperationHistory.STATUS_ACCEPTED,
            ),
        )
    }

    /** The folded state of one command, or null if never seen. */
    @Synchronized
    fun stateOf(cmd: String): CommandState? {
        val entries = history.load().filter { it.cmd == cmd }
        if (entries.isEmpty()) return null
        val last = entries.last()
        return CommandState(
            cmd = cmd,
            op = last.op,
            batch = last.batch,
            status = if (last.status == OperationHistory.STATUS_FINAL) "done" else "queued",
            ok = last.ok,
            detail = last.detail,
            seq = last.seq,
        )
    }

    /** The folded states of a batch's commands, in arrival order. */
    @Synchronized
    fun batchStates(batch: String): List<CommandState> {
        val byCmd = linkedMapOf<String, CommandState>()
        history.load().filter { it.batch == batch && it.cmd.isNotEmpty() }.forEach { entry ->
            byCmd[entry.cmd] = CommandState(
                cmd = entry.cmd,
                op = entry.op,
                batch = batch,
                status = if (entry.status == OperationHistory.STATUS_FINAL) "done" else "queued",
                ok = entry.ok,
                detail = entry.detail,
                seq = entry.seq,
            )
        }
        return byCmd.values.toList()
    }

    /** Commands accepted but not yet final: the visible queue depth. */
    @Synchronized
    fun queueDepth(): Int {
        val open = mutableSetOf<String>()
        history.load().forEach { entry ->
            if (entry.cmd.isEmpty()) return@forEach
            if (entry.status == OperationHistory.STATUS_ACCEPTED) {
                open += entry.cmd
            } else {
                open -= entry.cmd
            }
        }
        return open.size
    }

    /** Entries with a sequence greater than [seq], oldest first. */
    fun since(seq: Long): List<OperationHistory.Entry> =
        history.load().filter { it.seq > seq }

    fun lastSeq(): Long = history.load().maxOfOrNull { it.seq } ?: 0
}
