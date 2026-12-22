package com.marodriguezd.enlace.config

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri

/**
 * Battery-optimization exemption: without it the system may kill the
 * foreground service between passes (survival gap from the Buddy study,
 * docs/buddy-investigacion.md §4). Asked from the pairing screen, like
 * Buddy's setup does; the user grants or denies it in system settings.
 */
object BatteryExemption {

    fun isExempt(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    // Enlace is a private, sideloaded companion app (never on Play): the
    // direct exemption request is the intended flow, as in Buddy's setup.
    @SuppressLint("BatteryLife")
    fun requestIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            "package:${context.packageName}".toUri(),
        )
}
