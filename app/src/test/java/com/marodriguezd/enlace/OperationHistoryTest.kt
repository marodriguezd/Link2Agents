package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.OperationHistory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OperationHistoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun entry(i: Int) = OperationHistory.Entry(
        timestampMs = 1_000L + i,
        counterpart = "AgentVM",
        op = "ping",
        summary = "",
        ok = true,
        detail = "pong $i",
    )

    @Test
    fun `entries persist across instances`() {
        val file = File(tmp.root, "history.jsonl")
        val history = OperationHistory(file)
        history.record(entry(1))
        history.record(entry(2))
        val loaded = OperationHistory(file).load()
        assertEquals(2, loaded.size)
        assertEquals("pong 2", loaded[1].detail)
    }

    @Test
    fun `history is capped at the maximum`() {
        val file = File(tmp.root, "history.jsonl")
        val history = OperationHistory(file)
        repeat(OperationHistory.MAX_ENTRIES + 25) { history.record(entry(it)) }
        val loaded = history.load()
        assertEquals(OperationHistory.MAX_ENTRIES, loaded.size)
        assertEquals("pong 25", loaded.first().detail)
    }

    @Test
    fun `a corrupt line does not break the history`() {
        val file = File(tmp.root, "history.jsonl")
        file.writeText("esto no es json\n")
        val history = OperationHistory(file)
        history.record(entry(7))
        val loaded = history.load()
        assertEquals(1, loaded.size)
        assertTrue(loaded[0].detail == "pong 7")
    }
}
