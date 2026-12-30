package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning: Boolean = false
        var lastStatus: String = "Hazir"
        var tapCount: Int = 0

        fun startBot() {
            isRunning = true
            lastStatus = "Baslatildi"
            instance?.let { svc ->
                svc.handler.removeCallbacks(svc.testRunnable)
                svc.handler.post(svc.testRunnable)
            }
        }

        fun stopBot() {
            isRunning = false
            lastStatus = "Durduruldu"
            instance?.let { svc ->
                svc.handler.removeCallbacks(svc.testRunnable)
            }
        }
    }

    internal val handler = Handler(Looper.getMainLooper())

    private val testRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            tapCount++
            lastStatus = "Tik #$tapCount"
            val dm = resources.displayMetrics
            val x = dm.widthPixels * 0.50f
            val y = dm.heightPixels * 0.65f
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 80)
            dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        lastStatus = "OK #$tapCount"
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        lastStatus = "IPTAL #$tapCount"
                    }
                },
                null
            )
            handler.postDelayed(this, 1200L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastStatus = "Baglandi"
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        isRunning = false
        lastStatus = "Kesildi"
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        lastStatus = "Kapandi"
        handler.removeCallbacks(testRunnable)
        super.onDestroy()
    }
}
