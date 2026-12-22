package com.marodriguezd.enlace.service

import com.marodriguezd.enlace.channel.ListenerState
import com.marodriguezd.enlace.presence.PresenceSnapshot
import kotlinx.coroutines.flow.MutableStateFlow

/** Live state of [EnlaceService], shared with the UI in the same process. */
data class ServiceState(
    val running: Boolean = false,
    val listenerState: ListenerState = ListenerState.STOPPED,
    val listenerDetail: String = "",
    val lastPresenceEpochMs: Long = 0L,
    val lastSnapshot: PresenceSnapshot? = null,
    /** Last frame received from a connected counterpart; 0 if none. */
    val lastInboundEpochMs: Long = 0L,
    /** True when a connected counterpart has been silent beyond the threshold. */
    val clientSilent: Boolean = false,
    /** Names of the counterparts with an authenticated session right now. */
    val connectedCounterparts: List<String> = emptyList(),
)

object EnlaceState {
    val state = MutableStateFlow(ServiceState())
    val log = MutableStateFlow<List<String>>(emptyList())

    /** The visible operation history (F2), newest last; mirrored from disk. */
    val history = MutableStateFlow<List<com.marodriguezd.enlace.executor.OperationHistory.Entry>>(
        emptyList(),
    )

    fun appendLog(line: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date())
        log.value = (log.value + "$stamp  $line").takeLast(MAX_LOG_LINES)
    }

    private const val MAX_LOG_LINES = 100
}
