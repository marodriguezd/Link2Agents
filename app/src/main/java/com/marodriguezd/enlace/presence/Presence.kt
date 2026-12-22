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
    /** True when a Shizuku app package is installed (F1 detection only; the Shizuku integration is F2). */
    val shizukuPresent: Boolean,
    val shizukuPackage: String?,
)

/** Builds the presence frame of the channel protocol (see docs/PROTOCOL.md). */
object Presence {

    fun buildJson(
        snapshot: PresenceSnapshot,
        deviceModel: String,
        appVersion: String,
        timestampEpochMs: Long,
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
        return json.toString()
    }
}
