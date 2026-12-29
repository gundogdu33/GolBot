package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: TextRecognizer? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } catch (e: Exception) {
            e.printStackTrace()
        }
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

    fun swipeUp(w: Float, h: Float) {
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.78f)
            lineTo(w * 0.5f, h * 0.25f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun waitMs(ms: Long, next: () -> Unit) {
        handler.postDelayed(next, ms)
    }

    fun runGolSequence() {
        if (!isRunning) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val bitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                screenshot.hardwareBuffer.close()

                                if (bitmap != null) {
                                    processScreen(bitmap)
                                } else {
                                    waitMs(1000) { runGolSequence() }
                                }
                            } catch (e: Exception) {
                                waitMs(1000) { runGolSequence() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            waitMs(1000) { runGolSequence() }
                        }
                    }
                )
            } catch (e: Exception) {
                waitMs(1000) { runGolSequence() }
            }
        }
    }

    private fun processScreen(bitmap: Bitmap) {
        val rec = recognizer
        if (rec == null) {
            bitmap.recycle()
            try {
                recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (_: Exception) {}
            waitMs(1000) { runGolSequence() }
            return
        }

        val image = InputImage.fromBitmap(bitmap, 0)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        rec.process(image)
            .addOnSuccessListener { visionText ->
                var actionTaken = false
                val fullText = visionText.text.uppercase()

                // 1. Öncelik: 3D Şut / Frikik / Penaltı Ekranı
                if (fullText.contains("KALEYE") || fullText.contains("VURACAGIN") || fullText.contains("VURACAĞIN")) {
                    val targetX = if (Math.random() > 0.5) w * 0.38f else w * 0.62f
                    val targetY = h * 0.44f
                    tap(targetX, targetY)
                    actionTaken = true
                }

                // 2. Öncelik: Doğrudan tıklanacak tüm yeşil ve beyaz buton yazıları
                if (!actionTaken) {
                    val targetKeywords = listOf(
                        "MAÇA ÇIK", "MACA CIK",
                        "DEVAM",
                        "KAFAYLA VUR",
                        "TOPUN BAŞINA GEÇ", "TOPUN BASINA GEC",
                        "TOPU SEN AL", "ATIŞI SEN YAP", "ATISI SEN YAP",
                        "HAFTAYA HAZIRIM",
                        "GÜNÜ BITIR", "GUNU BITIR", "GÜNÜ BİTİR"
                    )
                    for (block in visionText.textBlocks) {
                        val t = block.text.uppercase()
                        if (targetKeywords.any { t.contains(it) }) {
                            val box = block.boundingBox
                            if (box != null) {
                                tap(box.centerX().toFloat(), box.centerY().toFloat())
                                actionTaken = true
                                break
                            }
                        }
                    }
                }

                // 3. Öncelik: Maç Sonu ekranındayız ama "DEVAM" görünmüyorsa aşağı kaydır
                if (!actionTaken && (fullText.contains("MAÇ SONU") || fullText.contains("MAC SONU") || fullText.contains("KENDİ KARTINI YAP") || fullText.contains("KENDI KARTINI YAP"))) {
                    swipeUp(w, h)
                    actionTaken = true
                }

                // 4. Öncelik: Şehirde / Menajer 3'lü etkinlik veya Maç İçi 2'li Karar Ekranı
                if (!actionTaken && (
                            fullText.contains("ŞEHİRDE") || fullText.contains("SEHIRDE") ||
                            fullText.contains("KARAR") || fullText.contains("TARAFTAR") ||
                            fullText.contains("TAKIM") || fullText.contains("HOCA") ||
                            fullText.contains("PROFESYONELL")
                        )
                ) {
                    tap(w * 0.5f, h * 0.89f)
                    actionTaken = true
                }

                bitmap.recycle()
                waitMs(if (actionTaken) 1400 else 1000) { runGolSequence() }
            }
            .addOnFailureListener {
                bitmap.recycle()
                waitMs(1000) { runGolSequence() }
            }
    }
}
