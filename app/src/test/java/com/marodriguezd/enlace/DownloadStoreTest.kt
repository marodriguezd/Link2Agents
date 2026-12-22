package com.marodriguezd.enlace

import com.marodriguezd.enlace.executor.DownloadStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadStoreTest {

    @Test
    fun `downloads expire after the TTL`() {
        var now = 1_000_000L
        val store = DownloadStore(nowMs = { now })
        store.put("a", byteArrayOf(1, 2, 3))
        assertNotNull(store.meta("a"))
        now += DownloadStore.TTL_MS + 1
        assertEquals(1, store.sweep())
        assertNull(store.meta("a"))
        assertEquals(0, store.sweep())
    }

    @Test
    fun `only the newest downloads are kept`() {
        var now = 0L
        val store = DownloadStore(nowMs = { now })
        repeat(DownloadStore.MAX_ITEMS + 2) { i ->
            now += 1
            store.put("d$i", byteArrayOf(i.toByte()))
        }
        assertNull(store.meta("d0"))
        assertNull(store.meta("d1"))
        assertNotNull(store.meta("d${DownloadStore.MAX_ITEMS + 1}"))
    }
}
