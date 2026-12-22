package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.BackoffPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffPolicyTest {

    @Test
    fun `doubles from the base delay`() {
        assertEquals(5_000L, BackoffPolicy.delayMs(0))
        assertEquals(10_000L, BackoffPolicy.delayMs(1))
        assertEquals(20_000L, BackoffPolicy.delayMs(2))
        assertEquals(40_000L, BackoffPolicy.delayMs(3))
    }

    @Test
    fun `caps at one minute and never exceeds it`() {
        assertEquals(BackoffPolicy.MAX_MS, BackoffPolicy.delayMs(4))
        assertEquals(BackoffPolicy.MAX_MS, BackoffPolicy.delayMs(30))
        assertTrue(BackoffPolicy.delayMs(100) <= BackoffPolicy.MAX_MS)
    }
}
