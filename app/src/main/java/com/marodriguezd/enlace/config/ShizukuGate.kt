package com.marodriguezd.enlace.config

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * The state of the Shizuku privilege: server alive (binder ping) and
 * permission granted to Enlace. Every check is defensive — with the
 * server down, the Shizuku API throws, and "not ready" is the answer.
 */
object ShizukuGate {

    const val PERMISSION_REQUEST_CODE = 1001

    fun isBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isGranted(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Executor-ready: server alive AND permission granted. */
    fun isReady(): Boolean = isBinderAlive() && isGranted()

    /** Asks the user (Shizuku shows its own grant dialog). */
    fun requestPermission() {
        if (isBinderAlive() && !isGranted()) {
            runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }
        }
    }
}
