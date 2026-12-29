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
        var isRunning = false
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun tap(x: Float, y: Float, onDone: (() -> Unit)? = null) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
        }, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, onDone: (() -> Unit)? = null) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
        }, null)
    }

    fun waitMs(ms: Long, next: () -> Unit) {
        handler.postDelayed(next, ms)
    }

    // Örnek Döngü: Tıkla -> Bekle -> Sağa/Sola Kaydır -> Bekle -> Kaleye Şut
    fun runGolSequence() {
        if (!isRunning) return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()

        // 1. Sekme / Başlat tıklaması (ekranın alt-orta kısmı)
        tap(w * 0.5f, h * 0.78f) {
            // 2. Biraz bekle (500ms)
            waitMs(500) {
                // 3. Sola/Sağa kaydır (çalım veya açı ayarı)
                swipe(w * 0.5f, h * 0.70f, w * 0.30f, h * 0.70f, 180) {
                    // 4. Biraz bekle (300ms)
                    waitMs(300) {
                        // 5. Kaleye şut kaydırması (sağ üst köşe)
                        swipe(w * 0.5f, h * 0.75f, w * 0.72f, h * 0.35f, 200) {
                            // 6. Döngüyü tekrar et (2 saniye bekle)
                            waitMs(2000) {
                                runGolSequence()
                            }
                        }
                    }
                }
            }
        }
    }
}
