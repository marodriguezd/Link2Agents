package com.marodriguezd.enlace.service

import android.content.Intent

/**
 * Survival rule for the boot/update receiver (Buddy study, §4 of
 * docs/buddy-investigacion.md): after a phone reboot or an app update,
 * Enlace comes back **only if it was running before** — a service Miguel
 * stopped on purpose stays stopped. Pure logic, unit-tested.
 */
object RestartPolicy {

    fun shouldRestart(action: String?, wasRunning: Boolean): Boolean {
        if (!wasRunning) return false
        return action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
    }
}
