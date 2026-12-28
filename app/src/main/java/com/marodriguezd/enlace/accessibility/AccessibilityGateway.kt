package com.marodriguezd.enlace.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.marodriguezd.enlace.executor.ScreenGateway
import com.marodriguezd.enlace.executor.ScreenNode
import com.marodriguezd.enlace.executor.TypeOutcome
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [ScreenGateway] over the live [EnlaceAccessibilityService]. Gestures
 * and screenshots are asynchronous in the accessibility API; this
 * gateway blocks the calling (order) thread on a latch with a timeout
 * so the executor stays synchronous.
 */
class AccessibilityGateway : ScreenGateway {

    private val service: EnlaceAccessibilityService?
        get() = EnlaceAccessibilityService.instance

    override fun isReady(): Boolean = service != null

    override fun tree(): ScreenNode? {
        val svc = service ?: return null
        val root = svc.rootInActiveWindow ?: return null
        val budget = intArrayOf(MAX_MAPPED_NODES)
        return try {
            mapNode(root, budget)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun mapNode(node: AccessibilityNodeInfo, budget: IntArray): ScreenNode {
        budget[0]--
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val children = mutableListOf<ScreenNode>()
        if (budget[0] > 0) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    children += mapNode(child, budget)
                } finally {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
                if (budget[0] <= 0) break
            }
        }
        return ScreenNode(
            className = node.className?.toString() ?: "?",
            text = node.text?.toString(),
            contentDesc = node.contentDescription?.toString(),
            viewId = node.viewIdResourceName,
            bounds = "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]",
            clickable = node.isClickable,
            editable = node.isEditable,
            password = node.isPassword,
            children = children,
        )
    }

    override fun tap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS))
            .build()
        return dispatch(gesture)
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatch(gesture)
    }

    private fun dispatch(gesture: GestureDescription): Boolean {
        val svc = service ?: return false
        val latch = CountDownLatch(1)
        var completed = false
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }
        if (!svc.dispatchGesture(gesture, callback, null)) return false
        latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return completed
    }

    override fun typeText(text: String): TypeOutcome {
        val svc = service ?: return TypeOutcome.NoFocus
        val focus = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return TypeOutcome.NoFocus
        try {
            // The text rail, mechanized at the last possible point too:
            // never type into a password field.
            // Semantics, declared in the catalog: ACTION_SET_TEXT
            // REPLACES the field's whole content — it does not
            // insert at the cursor (measured 28 Dec 2026).
            if (focus.isPassword) return TypeOutcome.PasswordField
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text,
                )
            }
            return if (focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                TypeOutcome.Done
            } else {
                TypeOutcome.NoFocus
            }
        } finally {
            @Suppress("DEPRECATION")
            focus.recycle()
        }
    }

    override fun pressKey(key: String): Boolean {
        val svc = service ?: return false
        val action = when (key) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return false
        }
        return svc.performGlobalAction(action)
    }

    override fun screenshotJpeg(): ByteArray? {
        val svc = service ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        svc.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            ContextCompat.getMainExecutor(svc),
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    thread {
                        runCatching {
                            val buffer = screenshot.hardwareBuffer
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            buffer.close()
                            if (bitmap != null) {
                                val soft = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                                bitmap.recycle()
                                val out = ByteArrayOutputStream()
                                soft.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                                soft.recycle()
                                bytes = out.toByteArray()
                            }
                        }
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    latch.countDown()
                }
            },
        )
        latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return bytes
    }

    private companion object {
        const val MAX_MAPPED_NODES = 2_000
        const val TAP_DURATION_MS = 60L
        const val GESTURE_TIMEOUT_MS = 2_000L
        const val SCREENSHOT_TIMEOUT_MS = 5_000L
        const val JPEG_QUALITY = 70
    }
}
