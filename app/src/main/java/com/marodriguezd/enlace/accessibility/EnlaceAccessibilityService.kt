package com.marodriguezd.enlace.accessibility

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Enlace's accessibility service (F2 piece 3): the second screen path.
 * It only exists so [AccessibilityGateway] can read the screen tree,
 * dispatch gestures and take screenshots for the channel. The owner
 * enables it in system Accessibility settings — Android does not let
 * an app grant this to itself.
 */
class EnlaceAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Enlace does not react to events; the channel pulls on demand.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: EnlaceAccessibilityService? = null
            private set
    }
}
