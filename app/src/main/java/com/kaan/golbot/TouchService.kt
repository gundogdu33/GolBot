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
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.net.URL

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning = false
        private const val CONFIG_URL = "https://raw.githubusercontent.com/gundogdu33/GolBot/main/kurallar.json"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: TextRecognizer? = null

    private var shotKeywords = listOf("KALEYE", "VURACAGIN", "VURACAĞIN")
    private var shotXLeft = 0.38f
    private var shotXRight = 0.62f
    private var shotY = 0.44f
    private var buttonKeywords = listOf(
        "MAÇA ÇIK", "MACA CIK", "DEVAM", "KAFAYLA VUR",
        "TOPUN BAŞINA GEÇ", "TOPUN BASINA GEC", "TOPU SEN AL",
        "ATIŞI SEN YAP", "ATISI SEN YAP", "HAFTAYA HAZIRIM",
        "GÜNÜ BITIR", "GUNU BITIR", "GÜNÜ BİTİR"
    )
    private var scrollKeywords = listOf("MAÇ SONU", "MAC SONU", "KENDİ KARTINI YAP", "KENDI KARTINI YAP")
    private var choiceKeywords = listOf("ŞEHİRDE", "SEHIRDE", "KARAR", "TARAFTAR", "TAKIM", "HOCA", "PROFESYONELL")
    private var choiceTapX = 0.5f
    private var choiceTapY = 0.89f
    private var delayAfterAction = 1400L
    private var delayIdle = 1000L
    private var showDebugToast = true
    private var lastToastTime = 0L

    private fun debugToast(msg: String) {
        if (!showDebugToast) return
        val now = System.currentTimeMillis()
        if (now - lastToastTime > 2500) {
            lastToastTime = now
            handler.post {
                Toast.makeText(applicationContext, "GolBot: $msg", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        fetchRemoteRules()
    }

    fun fetchRemoteRules() {
        Thread {
            try {
                val jsonText = URL(CONFIG_URL).readText()
                val obj = JSONObject(jsonText)

                obj.optJSONArray("shot_keywords")?.let { arr ->
                    shotKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                shotXLeft = obj.optDouble("shot_x_left", shotXLeft.toDouble()).toFloat()
                shotXRight = obj.optDouble("shot_x_right", shotXRight.toDouble()).toFloat()
                shotY = obj.optDouble("shot_y", shotY.toDouble()).toFloat()

                obj.optJSONArray("button_keywords")?.let { arr ->
                    buttonKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                obj.optJSONArray("scroll_keywords")?.let { arr ->
                    scrollKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                obj.optJSONArray("choice_keywords")?.let { arr ->
                    choiceKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                choiceTapX = obj.optDouble("choice_tap_x", choiceTapX.toDouble()).toFloat()
                choiceTapY = obj.optDouble("choice_tap_y", choiceTapY.toDouble()).toFloat()
                delayAfterAction = obj.optLong("delay_after_action_ms", delayAfterAction)
                delayIdle = obj.optLong("delay_idle_ms", delayIdle)
                showDebugToast = obj.optBoolean("show_debug_toast", showDebugToast)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }.start()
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
        fetchRemoteRules()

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
                                    debugToast("Ekran bos geldi")
                                    waitMs(delayIdle) { runGolSequence() }
                                }
                            } catch (e: Exception) {
                                debugToast("Bitmap hatasi")
                                waitMs(delayIdle) { runGolSequence() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            debugToast("Ekran alinamiyor (Kod: $errorCode)")
                            waitMs(delayIdle) { runGolSequence() }
                        }
                    }
                )
            } catch (e: Exception) {
                debugToast("Izin hatasi")
                waitMs(delayIdle) { runGolSequence() }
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
            waitMs(delayIdle) { runGolSequence() }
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
                if (shotKeywords.any { fullText.contains(it) }) {
                    val targetX = if (Math.random() > 0.5) w * shotXLeft else w * shotXRight
                    val targetY = h * shotY
                    debugToast("Sut cekiliyor!")
                    tap(targetX, targetY)
                    actionTaken = true
                }

                // 2. Öncelik: Doğrudan tıklanacak tüm yeşil ve beyaz buton yazıları
                if (!actionTaken) {
                    for (block in visionText.textBlocks) {
                        val t = block.text.uppercase()
                        if (buttonKeywords.any { t.contains(it) }) {
                            val box = block.boundingBox
                            if (box != null) {
                                debugToast("Tiklandi: ${block.text.take(15)}")
                                tap(box.centerX().toFloat(), box.centerY().toFloat())
                                actionTaken = true
                                break
                            }
                        }
                    }
                }

                // 3. Öncelik: Maç Sonu ekranındayız ama "DEVAM" görünmüyorsa aşağı kaydır
                if (!actionTaken && scrollKeywords.any { fullText.contains(it) }) {
                    debugToast("Asagi kaydiriliyor")
                    swipeUp(w, h)
                    actionTaken = true
                }

                // 4. Öncelik: Şehirde / Menajer / Maç İçi Karar Ekranı
                if (!actionTaken && choiceKeywords.any { fullText.contains(it) }) {
                    debugToast("Karar secildi")
                    tap(w * choiceTapX, h * choiceTapY)
                    actionTaken = true
                }

                if (!actionTaken) {
                    debugToast("Bekleniyor...")
                }

                bitmap.recycle()
                waitMs(if (actionTaken) delayAfterAction else delayIdle) { runGolSequence() }
            }
            .addOnFailureListener {
                debugToast("OCR hatasi")
                bitmap.recycle()
                waitMs(delayIdle) { runGolSequence() }
            }
    }
}
