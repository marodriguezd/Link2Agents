package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.HistoryPager
import com.marodriguezd.enlace.executor.OperationHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * history_sync paging (23 Dec 2026): the whole ledger in one frame
 * outgrew the channel and the sync failed silently in real use.
 */
class HistoryPagerTest {

    private fun entries(count: Int): List<OperationHistory.Entry> =
        (1..count).map {
            OperationHistory.Entry(
                timestampMs = it.toLong(),
                counterpart = "test",
                op = "ping",
                summary = "",
                ok = true,
                detail = "",
                seq = it.toLong(),
            )
        }

    @Test
    fun `a short history is a single final page`() {
        val page = HistoryPager.page(entries(3), requestedSince = 0)
        assertEquals(3, page.entries.size)
        assertFalse(page.more)
        assertEquals(3L, page.nextSince)
    }

    @Test
    fun `a long history pages at the cap with a continuation`() {
        val page = HistoryPager.page(entries(HistoryPager.PAGE_SIZE + 5), requestedSince = 0)
        assertEquals(HistoryPager.PAGE_SIZE, page.entries.size)
        assertTrue(page.more)
        assertEquals(HistoryPager.PAGE_SIZE.toLong(), page.nextSince)
    }

    @Test
    fun `an empty page keeps the requested since as continuation`() {
        val page = HistoryPager.page(emptyList(), requestedSince = 42)
        assertTrue(page.entries.isEmpty())
        assertFalse(page.more)
        assertEquals(42L, page.nextSince)
    }
}
