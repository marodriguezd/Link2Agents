package com.marodriguezd.enlace.channel

/**
 * Exponential reconnect backoff for the outbound channel: 5 s doubling up to
 * a 60 s cap. Pure logic, unit-tested; the channel resets the attempt counter
 * after every successful connection.
 */
object BackoffPolicy {
    const val BASE_MS = 5_000L
    const val MAX_MS = 60_000L

    fun delayMs(attempt: Int): Long {
        require(attempt >= 0) { "attempt must be >= 0" }
        var delay = BASE_MS
        repeat(attempt) {
            delay = minOf(MAX_MS, delay * 2)
        }
        return delay
    }
}
