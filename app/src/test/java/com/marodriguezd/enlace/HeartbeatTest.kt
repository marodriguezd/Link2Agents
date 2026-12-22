package com.marodriguezd.enlace

import com.marodriguezd.enlace.presence.Heartbeat
import com.marodriguezd.enlace.presence.PresenceSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatTest {

    @Test
    fun `heartbeat carries every presence field`() {
        val json = JSONObject(
            Heartbeat.buildJson(
                snapshot = PresenceSnapshot(
                    batteryPct = 87,
                    charging = true,
                    network = "wifi",
                    foregroundApp = "com.marodriguezd.enlace",
                    shizukuPresent = true,
                    shizukuPackage = "moe.shizuku.privileged.api",
                ),
                deviceModel = "Nothing A059",
                appVersion = "0.1.0",
                timestampEpochMs = 1_766_000_000_000L,
            ),
        )
        assertEquals("heartbeat", json.getString("type"))
        assertEquals(87, json.getInt("batteryPct"))
        assertTrue(json.getBoolean("charging"))
        assertEquals("wifi", json.getString("network"))
        assertEquals("com.marodriguezd.enlace", json.getString("foregroundApp"))
        assertTrue(json.getBoolean("shizukuPresent"))
        assertEquals("moe.shizuku.privileged.api", json.getString("shizukuPackage"))
    }

    @Test
    fun `optional fields are omitted when unknown`() {
        val json = JSONObject(
            Heartbeat.buildJson(
                snapshot = PresenceSnapshot(
                    batteryPct = -1,
                    charging = false,
                    network = "none",
                    foregroundApp = null,
                    shizukuPresent = false,
                    shizukuPackage = null,
                ),
                deviceModel = "Nothing A059",
                appVersion = "0.1.0",
                timestampEpochMs = 0L,
            ),
        )
        assertFalse(json.has("foregroundApp"))
        assertFalse(json.has("shizukuPackage"))
        assertFalse(json.getBoolean("shizukuPresent"))
    }

    @Test
    fun `auth frame is the only frame that carries the token`() {
        val auth = JSONObject(Heartbeat.buildAuthJson("tok123", "Nothing A059", "0.1.0"))
        assertEquals("auth", auth.getString("type"))
        assertEquals("tok123", auth.getString("token"))
        val heartbeat = Heartbeat.buildJson(
            PresenceSnapshot(50, false, "wifi", null, false, null),
            "Nothing A059",
            "0.1.0",
            0L,
        )
        assertFalse(heartbeat.contains("tok123"))
    }
}
