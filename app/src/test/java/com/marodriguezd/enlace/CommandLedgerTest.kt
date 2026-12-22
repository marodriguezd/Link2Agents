package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.CommandLedger
import com.marodriguezd.enlace.executor.OperationHistory
import com.marodriguezd.enlace.executor.Order
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CommandLedgerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun ledger(): Pair<CommandLedger, OperationHistory> {
        val history = OperationHistory(File(tmp.root, "history.jsonl"))
        return CommandLedger(history) to history
    }

    private fun order(op: String = "ping") = Order(id = "1", op = op, args = emptyMap())

    private fun finalEntry(
        history: OperationHistory,
        cmd: String,
        batch: String = "",
        ok: Boolean = true,
        detail: String = "hecho",
    ) {
        history.record(
            OperationHistory.Entry(
                timestampMs = System.currentTimeMillis(),
                counterpart = "AgentVM",
                op = "ping",
                summary = "",
                ok = ok,
                detail = detail,
                cmd = cmd,
                batch = batch,
            ),
        )
    }

    @Test
    fun `accepted is queued, final folds to done with its result`() {
        val (ledger, history) = ledger()
        assertNull(ledger.stateOf("c1"))
        assertTrue(ledger.acceptIfNew("c1", "", order(), "AgentVM"))
        assertEquals("queued", ledger.stateOf("c1")?.status)
        assertEquals(1, ledger.queueDepth())
        finalEntry(history, "c1", ok = true, detail = "pong")
        val state = ledger.stateOf("c1")
        assertEquals("done", state?.status)
        assertTrue(state!!.ok)
        assertEquals("pong", state.detail)
        assertEquals(0, ledger.queueDepth())
    }

    @Test
    fun `acceptIfNew refuses a known command (the dedupe gate)`() {
        val (ledger, _) = ledger()
        assertTrue(ledger.acceptIfNew("c1", "", order(), "AgentVM"))
        assertFalse(ledger.acceptIfNew("c1", "", order(), "AgentVM"))
    }

    @Test
    fun `batch states fold per command in arrival order`() {
        val (ledger, history) = ledger()
        ledger.acceptIfNew("a", "b1", order(), "AgentVM")
        ledger.acceptIfNew("b", "b1", order("launch_app"), "AgentVM")
        finalEntry(history, "a", batch = "b1")
        val states = ledger.batchStates("b1")
        assertEquals(listOf("a", "b"), states.map { it.cmd })
        assertEquals("done", states[0].status)
        assertEquals("queued", states[1].status)
    }

    @Test
    fun `history entries carry increasing seq and since collects the gap`() {
        val (ledger, history) = ledger()
        ledger.acceptIfNew("a", "", order(), "AgentVM")
        ledger.acceptIfNew("b", "", order(), "AgentVM")
        val all = history.load()
        assertEquals(listOf(1L, 2L), all.map { it.seq })
        assertEquals(2L, ledger.lastSeq())
        assertEquals(listOf("b"), ledger.since(1).map { it.cmd })
        assertTrue(ledger.since(2).isEmpty())
    }

    @Test
    fun `old history lines without ledger fields still parse`() {
        val file = File(tmp.root, "history.jsonl")
        file.writeText(
            """{"ts":1,"counterpart":"X","op":"ping","summary":"","ok":true,"detail":"pong"}""" + "\n",
        )
        val history = OperationHistory(file)
        val entry = history.load().single()
        assertEquals(0L, entry.seq)
        assertEquals("", entry.cmd)
        assertEquals(OperationHistory.STATUS_FINAL, entry.status)
    }
}

class HistoryLabelTest {

    private fun entry(status: String, ok: Boolean) = OperationHistory.Entry(
        timestampMs = 0,
        counterpart = "AgentVM",
        op = "ping",
        summary = "",
        ok = ok,
        detail = "aceptado en cola",
        status = status,
    )

    @Test
    fun `an accepted entry reads EN COLA, never RECHAZADA`() {
        assertEquals(
            "EN COLA",
            com.marodriguezd.enlace.executor.historyEntryLabel(
                entry(OperationHistory.STATUS_ACCEPTED, ok = false),
            ),
        )
    }

    @Test
    fun `final entries read by their result`() {
        assertEquals(
            "OK",
            com.marodriguezd.enlace.executor.historyEntryLabel(
                entry(OperationHistory.STATUS_FINAL, ok = true),
            ),
        )
        assertEquals(
            "RECHAZADA",
            com.marodriguezd.enlace.executor.historyEntryLabel(
                entry(OperationHistory.STATUS_FINAL, ok = false),
            ),
        )
    }
}
