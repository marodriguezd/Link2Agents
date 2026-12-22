package com.marodriguezd.enlace.service

import android.content.Context
import androidx.core.content.edit

/**
 * Remembers whether the service is supposed to be running, across process
 * deaths, reboots and app updates. Written by every explicit start/stop
 * path (UI buttons, the notification's «Detener» action); read by
 * [BootReceiver] through [RestartPolicy]. Not a secret: plain preferences.
 */
object ServiceRunState {

    private const val PREFS = "enlace_service_run"
    private const val KEY_SHOULD_RUN = "should_run"

    fun setShouldRun(context: Context, shouldRun: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SHOULD_RUN, shouldRun) }
    }

    fun shouldRun(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOULD_RUN, false)
}
