package com.marodriguezd.enlace.presence

import org.json.JSONObject

/** One presence snapshot of the device, as probed by [PresenceProbe]. */
data class PresenceSnapshot(
    val batteryPct: Int,
    val charging: Boolean,
    /** `wifi`, `cellular`, `ethernet`, `none` or `unknown`. */
    val network: String,
    /** Foreground app package, or null when usage access is not granted. */
    val foregroundApp: String?,
    /** True when a Shizuku app package is installed. */
    val shizukuPresent: Boolean,
    val shizukuPackage: String?,
    /** True when the Shizuku server is alive AND has granted Enlace its permission (F2). */
    val shizukuGranted: Boolean = false,
    /**
     * The accessibility service's state, as the wire name of
     * `AccessibilityStatus` (`connected`, `enabled_not_connected`,
     * `not_enabled`) — piece A of the status warnings: the agent
     * reads it from presence.json instead of needing the phone's
     * screen to know the service is enabled but not bound.
     */
    val accessibility: String = "not_enabled",
)

/** Builds the presence frame of the channel protocol (see docs/PROTOCOL.md). */
object Presence {

    fun buildJson(
        snapshot: PresenceSnapshot,
        deviceModel: String,
        appVersion: String,
        timestampEpochMs: Long,
        queueDepth: Int = 0,
    ): String {
        val json = JSONObject()
        json.put("type", "presence")
        json.put("ts", timestampEpochMs)
        json.put("device", deviceModel)
        json.put("appVersion", appVersion)
        json.put("batteryPct", snapshot.batteryPct)
        json.put("charging", snapshot.charging)
        json.put("network", snapshot.network)
        if (snapshot.foregroundApp != null) {
            json.put("foregroundApp", snapshot.foregroundApp)
        }
        json.put("shizukuPresent", snapshot.shizukuPresent)
        if (snapshot.shizukuPackage != null) {
            json.put("shizukuPackage", snapshot.shizukuPackage)
        }
        json.put("shizukuGranted", snapshot.shizukuGranted)
        json.put("accessibility", snapshot.accessibility)
        json.put("queueDepth", queueDepth)
        return json.toString()
    }
}
