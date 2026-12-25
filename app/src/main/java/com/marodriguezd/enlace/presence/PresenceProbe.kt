package com.marodriguezd.enlace.presence

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build

/** Reads the live presence signals reported in every heartbeat. */
class PresenceProbe(private val context: Context) {

    fun snapshot(): PresenceSnapshot = PresenceSnapshot(
        batteryPct = batteryPct(),
        charging = isCharging(),
        network = networkKind(),
        foregroundApp = foregroundApp(),
        shizukuPresent = shizukuPackage() != null,
        shizukuPackage = shizukuPackage(),
        shizukuGranted = com.marodriguezd.enlace.config.ShizukuGate.isReady(),
        accessibility = com.marodriguezd.enlace.accessibility.AccessibilityStatus.wireName(
            com.marodriguezd.enlace.accessibility.AccessibilityStatus.current(context),
        ),
    )

    private fun batteryIntent(): Intent? =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun batteryPct(): Int {
        val intent = batteryIntent() ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun isCharging(): Boolean {
        val status = batteryIntent()?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun networkKind(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val network = manager.activeNetwork ?: return "none"
        val caps = manager.getNetworkCapabilities(network) ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "unknown"
        }
    }

    /**
     * Foreground app from usage stats; null when usage access is not granted
     * (Android then returns an empty list). Never throws.
     */
    private fun foregroundApp(): String? = runCatching {
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val stats = manager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 60_000, now)
        stats.maxByOrNull { it.lastTimeUsed }?.packageName
    }.getOrNull()

    /**
     * F1 presence detection only: is a Shizuku app installed? the Shizuku build in use
     * keeps Shizuku alive across reboots; binding to it is F2 work.
     */
    private fun shizukuPackage(): String? {
        val pm = context.packageManager
        return SHIZUKU_PACKAGES.firstOrNull { pkg ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                true
            }.getOrDefault(false)
        }
    }

    companion object {
        val SHIZUKU_PACKAGES = listOf("moe.shizuku.privileged.api", "moe.shizuku.manager")
    }
}
