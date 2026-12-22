package com.marodriguezd.enlace

import android.content.Intent
import com.marodriguezd.enlace.service.RestartPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestartPolicyTest {

    @Test
    fun `restarts after reboot when it was running`() {
        assertTrue(RestartPolicy.shouldRestart(Intent.ACTION_BOOT_COMPLETED, wasRunning = true))
    }

    @Test
    fun `restarts after app update when it was running`() {
        assertTrue(RestartPolicy.shouldRestart(Intent.ACTION_MY_PACKAGE_REPLACED, wasRunning = true))
    }

    @Test
    fun `a service stopped on purpose stays stopped`() {
        assertFalse(RestartPolicy.shouldRestart(Intent.ACTION_BOOT_COMPLETED, wasRunning = false))
        assertFalse(RestartPolicy.shouldRestart(Intent.ACTION_MY_PACKAGE_REPLACED, wasRunning = false))
    }

    @Test
    fun `other broadcasts never restart it`() {
        assertFalse(RestartPolicy.shouldRestart(Intent.ACTION_TIMEZONE_CHANGED, wasRunning = true))
        assertFalse(RestartPolicy.shouldRestart(null, wasRunning = true))
    }
}
