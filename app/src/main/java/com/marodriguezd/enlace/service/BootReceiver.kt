package com.marodriguezd.enlace.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings Enlace back after a phone reboot (BOOT_COMPLETED) or an app
 * update (MY_PACKAGE_REPLACED), following [RestartPolicy]: only when the
 * service was running before. Starting a foreground service from these
 * broadcasts is exempt from the background-start restrictions.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (RestartPolicy.shouldRestart(intent?.action, ServiceRunState.shouldRun(context))) {
            EnlaceState.appendLog("Rearranque automático tras ${intent?.action}")
            EnlaceService.start(context)
        }
    }
}
