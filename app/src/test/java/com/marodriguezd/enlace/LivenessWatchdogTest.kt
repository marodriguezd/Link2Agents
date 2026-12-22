package com.marodriguezd.enlace

import com.marodriguezd.enlace.channel.LivenessWatchdog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivenessWatchdogTest {

    private val t0 = 1_766_000_000_000L
    private val threshold = LivenessWatchdog.SILENCE_THRESHOLD_MS

    @Test
    fun `recent inbound traffic means the peer is alive`() {
        assertFalse(LivenessWatchdog.isPeerSilent(t0, t0, t0 + threshold - 1))
        assertFalse(LivenessWatchdog.isPeerSilent(t0, t0, t0))
    }

    @Test
    fun `silence beyond five minutes means the peer is presumed stopped`() {
        assertTrue(LivenessWatchdog.isPeerSilent(t0, t0, t0 + threshold + 1))
    }

    @Test
    fun `a peer that never answered is judged from the connection start`() {
        assertFalse(LivenessWatchdog.isPeerSilent(0, t0, t0 + threshold - 1))
        assertTrue(LivenessWatchdog.isPeerSilent(0, t0, t0 + threshold + 1))
    }

    @Test
    fun `no connection means no verdict`() {
        assertFalse(LivenessWatchdog.isPeerSilent(0, 0, t0 + threshold * 10))
    }
}
