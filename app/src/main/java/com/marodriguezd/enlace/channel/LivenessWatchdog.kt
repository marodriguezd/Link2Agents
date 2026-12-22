package com.marodriguezd.enlace.channel

/**
 * Bidirectional stay-alive (Miguel's design note, 2026-12-22 00:46): both
 * ends ping and both ends watch. If the connected peer stays silent longer
 * than [SILENCE_THRESHOLD_MS], it is presumed stopped and flagged. With
 * the inverted channel (docs/PROTOCOL.md) the app applies this to a
 * connected counterpart that goes quiet, and Astel's client applies the
 * same rule to the app's presence frames.
 *
 * Pure logic, unit-tested. A peer that has never answered since the current
 * connection opened is judged from the connection's start time, so a dead
 * peer is detected one window after connecting, not never.
 */
object LivenessWatchdog {

    const val SILENCE_THRESHOLD_MS = 5 * 60 * 1000L

    /**
     * @param lastInboundEpochMs last message received from the peer, or 0 if none yet.
     * @param connectedSinceEpochMs when the current connection opened.
     */
    fun isPeerSilent(
        lastInboundEpochMs: Long,
        connectedSinceEpochMs: Long,
        nowEpochMs: Long,
    ): Boolean {
        val reference = if (lastInboundEpochMs > 0) lastInboundEpochMs else connectedSinceEpochMs
        if (reference <= 0L) return false
        return nowEpochMs - reference > SILENCE_THRESHOLD_MS
    }
}
