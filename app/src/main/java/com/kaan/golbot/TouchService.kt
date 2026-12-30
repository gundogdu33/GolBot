
package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

class TouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TouchService? = null

        @Volatile
        var isRunning = false

        @Volatile
        var status = "Servis bekleniyor"
    }

    private enum class PositionType {
        NORMAL_SHOT,
        FREE_KICK,
        PENALTY,
        BICYCLE_KICK,
        DRIBBLE,
        PASS,
        CONTROL,
        TIMING,
        RUN,
        UNKNOWN
    }

    private data class GameDecision(
        val type: PositionType,
        val instruction: String,
        val action: String
    )

    private val handler = Handler(Looper.getMainLooper())

    private val screenshotExecutor =
        Executors.newSingleThreadExecutor()

    private val recognizer =
        TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS
        )

    @Volatile
    private var screenshotBusy = false

    private var lastTapText = ""
    private var lastTapTime = 0L
    private var lastDecision = ""

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                takeGameScreenshot()
            } else {
                status = "Android sürümü desteklenmiyor"
            }

            handler.postDelayed(this, 1300L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        instance = this
        status = "GolBot bağlantısı kuruldu"

        Log.d("GolBot", status)
    }

    fun startBot() {
        if (instance !== this) return

        isRunning = true

        handler.removeCallbacks(loopRunnable)

        status = "GolBot çalışıyor"

        handler.post(loopRunnable)

        Log.d("GolBot", "Bot başlatıldı")
    }

    fun stopBot() {
        isRunning = false

        handler.removeCallbacks(loopRunnable)

        status = "GolBot durduruldu"

        Log.d("GolBot", status)
    }

    private fun takeGameScreenshot() {
        if (screenshotBusy || !isRunning) return

        screenshotBusy = true

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {

                    override fun onSuccess(
                        screenshot: ScreenshotResult
                    ) {
                        var bitmap: Bitmap? = null

                        try {
                            val hardwareBitmap =
                                Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )

                            bitmap = hardwareBitmap?.copy(
                                Bitmap.Config.ARGB_8888,
                                false
                            )

                            screenshot.hardwareBuffer.close()

                            if (bitmap == null) {
                                status = "Ekran görüntüsü okunamadı"
                                screenshotBusy = false
                                return
                            }

                            analyzeScreen(bitmap)

                        } catch (e: Exception) {
                            Log.e(
                                "GolBot",
                                "Görüntü hatası",
                                e
                            )

                            bitmap?.recycle()
                            screenshotBusy = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        status =
                            "Ekran görüntüsü alınamadı: $errorCode"

                        screenshotBusy = false
                    }
                }
            )
        } catch (e: Exception) {
            Log.e("GolBot", "Screenshot hatası", e)
            screenshotBusy = false
        }
    }

    private fun analyzeScreen(bitmap: Bitmap) {

        if (!isRunning) {
            bitmap.recycle()
            screenshotBusy = false
            return
        }

        val pitchDetected = looksLikePitch(bitmap)

        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)

            .addOnSuccessListener { result ->

                if (!isRunning) {
                    return@addOnSuccessListener
                }

                val decision = analyzeGameDecision(result.text)

                if (decision != null) {

                    showDecision(decision)

                    return@addOnSuccessListener
                }

                if (pitchDetected) {

                    status = "Saha algılandı - talimat bekleniyor"

                    return@addOnSuccessListener
                }

                analyzeMenu(result.text)
            }

            .addOnFailureListener { error ->

                status = "OCR hatası: ${error.message}"

                Log.e("GolBot", status, error)
            }

            .addOnCompleteListener {

                bitmap.recycle()
                screenshotBusy = false
            }
    }

    // POZİSYON KARAR MOTORU

    private fun analyzeGameDecision(
        text: String
    ): GameDecision? {

        val t = normalize(text)

        return when {

            t.contains("SWIPE TOWARDS GOAL") ||
            t.contains("TAP WHERE YOU WANT TO SHOOT") ||
            t.contains("TAKE THE SHOT") ->

                GameDecision(
                    PositionType.NORMAL_SHOT,
                    "Şut talimatı",
                    "Kale ve kaleci konumu analiz edilmeli"
                )

            t.contains("FREE KICK") ->

                GameDecision(
                    PositionType.FREE_KICK,
                    "Frikik",
                    "Baraj ve kaleci analiz edilmeli"
                )

            t.contains("PENALTY") ->

                GameDecision(
                    PositionType.PENALTY,
                    "Penaltı",
                    "Kalecinin konumu analiz edilmeli"
                )

            t.contains("BICYCLE KICK") ||
            t.contains("OVERHEAD KICK") ->

                GameDecision(
                    PositionType.BICYCLE_KICK,
                    "Rövaşata",
                    "Zamanlama halkası takip edilmeli"
                )

            t.contains("DRIBBLE") ||
            t.contains("BEAT THE DEFENDER") ||
            t.contains("SWIPE LEFT") ||
            t.contains("SWIPE RIGHT") ->

                GameDecision(
                    PositionType.DRIBBLE,
                    "Çalım",
                    "Rakiplerin konumuna göre boş taraf seçilmeli"
                )

            t.contains("TAKE THE PASS AND SHOOT") ->

                GameDecision(
                    PositionType.PASS,
                    "Pas al ve şut çek",
                    "Önce pas kontrolü, ardından şut"
                )

            t.contains("CONTROL IT") ->

                GameDecision(
                    PositionType.CONTROL,
                    "Top kontrolü",
                    "Top kontrol hareketi gerekli"
                )

            t.contains("TIMING") ||
            t.contains("TIME IT") ->

                GameDecision(
                    PositionType.TIMING,
                    "Zamanlama",
                    "Zamanlama halkası takip edilmeli"
                )

            t.contains("RUN WITH IT") ->

                GameDecision(
                    PositionType.RUN,
                    "Topla ilerle",
                    "İlerleme hareketi gerekli"
                )

            t.contains("FINISH IT") ||
            t.contains("HIT THE BACK OF THE NET") ->

                GameDecision(
                    PositionType.NORMAL_SHOT,
                    "Gol vuruşu",
                    "Şut hedefi belirlenmeli"
                )

            else -> null
        }
    }

    // Kararı ekranda ve günlükte gösterir.
    private fun showDecision(decision: GameDecision) {

        val key = decision.type.name

        status =
            "Pozisyon: ${decision.instruction} | ${decision.action}"

        if (lastDecision != key) {

            Log.d(
                "GolBot",
                "YENİ KARAR: $status"
            )

            lastDecision = key
        }
    }

    // MENÜ ANALİZİ

    private fun analyzeMenu(text: String) {

        val candidates = text
            .lines()
            .map { normalize(it) }
            .filter { it.isNotBlank() }

        val selected = candidates.firstNotNullOfOrNull {
            allowedButton(it)
        }

        if (selected == null) {
            status = "Menü seçeneği bekleniyor"
            return
        }

        val now = System.currentTimeMillis()

        if (
            selected == lastTapText &&
            now - lastTapTime < 6000L
        ) {
            status = "Menü seçeneği bekleniyor"
            return
        }

        // Menü düğmesinin koordinatı OCR metin bloğundan alınır.
        status = "Menü metni algılandı: $selected"

        Log.d("GolBot", status)
    }

    private fun allowedButton(text: String): String? {

        val allowed = listOf(
            "END THE DAY",
            "NEXT DAY",
            "NEXT MATCH",
            "RESUME MATCH",
            "PLAY MATCH",
            "START MATCH",
            "ACCEPT THE GOAL",
            "PLAY ON",
            "CONTINUE MATCH",
            "CONTINUE",
            "RESUME",
            "START",
            "DONE",
            "PROCEED",
            "CLAIM"
        )

        return allowed.firstOrNull { it == text }
    }

    private fun normalize(value: String): String {
        return value.uppercase()
            .replace(Regex("[^A-Z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // SAHA ALGILAMA

    private fun looksLikePitch(bitmap: Bitmap): Boolean {

        val width = bitmap.width
        val height = bitmap.height

        if (width <= 0 || height <= 0) return false

        var greenPixels = 0
        var checkedPixels = 0

        val startY = height / 5
        val endY = height * 4 / 5

        val startX = width / 10
        val endX = width * 9 / 10

        for (y in startY until endY step 8) {

            for (x in startX until endX step 8) {

                val pixel = bitmap.getPixel(x, y)

                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)

                if (
                    green > 65 &&
                    green > red * 1.18 &&
                    green > blue * 1.08
                ) {
                    greenPixels++
                }

                checkedPixels++
            }
        }

        if (checkedPixels == 0) return false

        return greenPixels.toFloat() /
            checkedPixels > 0.20f
    }

    // DOKUNMA ALTYAPISI
    // Karar motoru henüz rastgele dokunma göndermez.

    private fun tap(x: Float, y: Float): Boolean {

        val path = Path().apply {
            moveTo(x, y)
        }

        val gesture =
            GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path,
                        0,
                        100
                    )
                )
                .build()

        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {

                override fun onCompleted(
                    gestureDescription: GestureDescription
                ) {
                    Log.d("GolBot", "Dokunma tamamlandı")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription
                ) {
                    Log.e("GolBot", "Dokunma iptal edildi")
                }
            },
            null
        )
    }

    override fun onAccessibilityEvent(
        event: AccessibilityEvent?
    ) {
        // Ekran analizi screenshot ve OCR ile yapılıyor.
    }

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {

        stopBot()

        if (instance === this) {
            instance = null
        }

        recognizer.close()
        screenshotExecutor.shutdownNow()

        super.onDestroy()
    }
}
