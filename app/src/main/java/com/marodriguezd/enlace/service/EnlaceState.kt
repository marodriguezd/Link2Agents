package com.marodriguezd.enlace.service

import com.marodriguezd.enlace.channel.ChannelState
import com.marodriguezd.enlace.presence.PresenceSnapshot
import kotlinx.coroutines.flow.MutableStateFlow

/** Live state of [EnlaceService], shared with the UI in the same process. */
data class ServiceState(
    val running: Boolean = false,
    val channelState: ChannelState = ChannelState.DISCONNECTED,
    val channelDetail: String = "",
    val lastHeartbeatEpochMs: Long = 0L,
    val lastSnapshot: PresenceSnapshot? = null,
    /** Last frame received from the VM; 0 if none on the current connection. */
    val lastInboundEpochMs: Long = 0L,
    /** True when the VM has been silent beyond the stay-alive threshold. */
    val serverSilent: Boolean = false,
)

object EnlaceState {
    val state = MutableStateFlow(ServiceState())
    val log = MutableStateFlow<List<String>>(emptyList())

    fun appendLog(line: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date())
        log.value = (log.value + "$stamp  $line").takeLast(MAX_LOG_LINES)
    }

    private const val MAX_LOG_LINES = 100
}
