package com.marodriguezd.enlace

import com.marodriguezd.enlace.service.ExitReporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exit self-report (23 Dec 2026): the crash of ~01:58 left no
 * trace because no order crossed it. Only exits newer than the
 * recorded marker are reported, oldest first, each with a label
 * the owner can read.
 */
class ExitReporterTest {

    private fun exit(ts: Long, reason: Int) =
        ExitReporter.ExitRecord(timestampMs = ts, reason = reason, description = null)

    @Test
    fun `only exits newer than the marker are selected, oldest first`() {
        val records = listOf(exit(300, 4), exit(100, 10), exit(200, 6))
        val fresh = ExitReporter.selectNew(records, lastRecordedMs = 150)
        assertEquals(listOf(200L, 300L), fresh.map { it.timestampMs })
    }

    @Test
    fun `nothing new selects nothing`() {
        val records = listOf(exit(100, 4), exit(200, 6))
        assertTrue(ExitReporter.selectNew(records, lastRecordedMs = 200).isEmpty())
        assertTrue(ExitReporter.selectNew(emptyList(), lastRecordedMs = 0).isEmpty())
    }

    @Test
    fun `reason labels name the failures that matter`() {
        assertTrue(ExitReporter.reasonLabel(4).startsWith("CRASH"))
        assertTrue(ExitReporter.reasonLabel(6).startsWith("ANR"))
        assertTrue(ExitReporter.reasonLabel(3).contains("memoria baja"))
        assertTrue(ExitReporter.reasonLabel(16).contains("actualizado"))
        assertTrue(ExitReporter.reasonLabel(999).contains("999"))
    }
}
