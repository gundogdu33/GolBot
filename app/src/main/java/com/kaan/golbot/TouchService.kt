
package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent

class TouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TouchService? = null

        @Volatile
        var isRunning: Boolean = false
    }

    private val handler = Handler(Looper.getMainLooper())

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            val dm = resources.displayMetrics
            val x = dm.widthPixels * 0.50f
            val y = dm.heightPixels * 0.89f

            tap(x, y)

            handler.postDelayed(this, 1800L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d("GolBot", "Erisilebilirlik servisi baglandi")
    }

    fun startBot() {
        if (isRunning) return

        isRunning = true
        handler.removeCallbacks(loopRunnable)
        handler.post(loopRunnable)

        Log.d("GolBot", "Bot baslatildi")
    }

    fun stopBot() {
        isRunning = false
        handler.removeCallbacks(loopRunnable)

        Log.d("GolBot", "Bot durduruldu")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Ekran olaylari sonraki asamada eklenecek.
    }

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {
        stopBot()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun tap(x: Float, y: Float) {
        val path = Path().apply {
            moveTo(x, y)
        }

        val stroke = GestureDescription.StrokeDescription(
            path,
            0,
            100
        )

        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription
                ) {
                    Log.d("GolBot", "Dokunma tamamlandi")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription
                ) {
                    Log.e("GolBot", "Dokunma iptal edildi")
                }
            },
            null
        )

        if (!accepted) {
            Log.e("GolBot", "Android dokunma komutunu kabul etmedi")
        }
    }
}
