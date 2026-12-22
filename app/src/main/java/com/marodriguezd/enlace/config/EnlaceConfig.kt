package com.marodriguezd.enlace.config

import android.content.Context
import androidx.core.content.edit

/** Non-secret configuration: pass-mode switches. */
class EnlaceConfig(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Keep a partial wake lock while the service runs (pass mode). */
    var keepAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_AWAKE, true)
        set(value) {
            prefs.edit { putBoolean(KEY_KEEP_AWAKE, value) }
        }

    private companion object {
        const val PREFS = "enlace_config"
        const val KEY_KEEP_AWAKE = "keep_awake"
    }
}
