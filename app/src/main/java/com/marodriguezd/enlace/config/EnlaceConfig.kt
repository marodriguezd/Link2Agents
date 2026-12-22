package com.marodriguezd.enlace.config

import android.content.Context
import androidx.core.content.edit

/** Non-secret configuration: channel endpoint and pass-mode switches. */
class EnlaceConfig(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** WebSocket endpoint of Astel's VM, e.g. `ws://100.x.y.z:8765/enlace`. Empty = unconfigured. */
    var endpoint: String
        get() = prefs.getString(KEY_ENDPOINT, "") ?: ""
        set(value) {
            prefs.edit { putString(KEY_ENDPOINT, value.trim()) }
        }

    /** Keep a partial wake lock while the service runs (pass mode). */
    var keepAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_AWAKE, true)
        set(value) {
            prefs.edit { putBoolean(KEY_KEEP_AWAKE, value) }
        }

    private companion object {
        const val PREFS = "enlace_config"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_KEEP_AWAKE = "keep_awake"
    }
}
