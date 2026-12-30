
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
        status = "Erişilebilirlik bağlantısı kuruldu"

        Log.d("GolBot", status)
    }

    fun startBot() {
        if (instance !== this) return

        isRunning = true

        handler.removeCallbacks(loopRunnable)

        status = "Bot çalışıyor"

        handler.post(loopRunnable)

        Log.d("GolBot", "Bot başlatıldı")
    }

    fun stopBot() {
        isRunning = false

        handler.removeCallbacks(loopRunnable)

        status = "Bot durduruldu"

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
                                "Ekran görüntüsü hatası",
                                e
                            )

                            bitmap?.recycle()
                            screenshotBusy = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        status =
                            "Ekran görüntüsü alınamadı: $errorCode"

                        Log.e("GolBot", status)

                        screenshotBusy = false
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(
                "GolBot",
                "Screenshot başlatılamadı",
                e
            )

            screenshotBusy = false
        }
    }

    // Ekran görüntüsünü analiz eder.
    private fun analyzeScreen(bitmap: Bitmap) {

        if (!isRunning) {
            bitmap.recycle()
            screenshotBusy = false
            return
        }

        val pitchDetected = looksLikePitch(bitmap)

        status = if (pitchDetected) {
            "Saha algılandı - talimatlar okunuyor"
        } else {
            "Menü yazıları okunuyor"
        }

        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)

            .addOnSuccessListener { result ->

                if (!isRunning) {
                    return@addOnSuccessListener
                }

                if (pitchDetected) {

                    val instruction =
                        classifyPitchInstruction(result.text)

                    status = if (instruction != null) {
                        "Pozisyon: $instruction"
                    } else {
                        "Saha açık - talimat bekleniyor"
                    }

                    Log.d("GolBot", status)

                    return@addOnSuccessListener
                }

                // Maç dışında menü seçeneklerini ara.
                val candidates =
                    result.textBlocks.mapNotNull { block ->

                        val bounds = block.boundingBox
                            ?: return@mapNotNull null

                        val normalized = normalize(block.text)

                        val allowed =
                            allowedButton(normalized)
                                ?: return@mapNotNull null

                        Triple(allowed, bounds, normalized)
                    }

                val selected = candidates.firstOrNull()

                if (selected == null) {

                    status =
                        "Tanımlı menü seçeneği bulunamadı"

                } else {

                    val (buttonText, bounds, _) = selected

                    val now = System.currentTimeMillis()

                    if (
                        buttonText == lastTapText &&
                        now - lastTapTime < 6000L
                    ) {

                        status =
                            "Aynı seçenek için bekleniyor"

                    } else {

                        val x = bounds.centerX().toFloat()
                        val y = bounds.centerY().toFloat()

                        if (tap(x, y)) {

                            lastTapText = buttonText
                            lastTapTime = now

                            status =
                                "Menü seçildi: $buttonText"
                        }
                    }
                }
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

    // Oyun içindeki İngilizce talimatları sınıflandırır.
    private fun classifyPitchInstruction(
        text: String
    ): String? {

        val t = normalize(text)

        return when {

            t.contains("SWIPE TOWARDS GOAL") ->
                "ŞUT - KALEYE KAYDIR"

            t.contains("TAP WHERE YOU WANT TO SHOOT") ->
                "ŞUT - HEDEF NOKTASINA DOKUN"

            t.contains("TAKE THE PASS AND SHOOT") ->
                "PAS AL VE ŞUT ÇEK"

            t.contains("FREE KICK") ->
                "FRİKİK"

            t.contains("PENALTY") ->
                "PENALTI"

            t.contains("BICYCLE KICK") ||
            t.contains("OVERHEAD KICK") ->
                "RÖVAŞATA"

            t.contains("DRIBBLE") ||
            t.contains("BEAT THE DEFENDER") ->
                "ÇALIM"

            t.contains("SWIPE LEFT") ->
                "SOLA KAYDIR"

            t.contains("SWIPE RIGHT") ->
                "SAĞA KAYDIR"

            t.contains("TIMING") ||
            t.contains("TIME IT") ->
                "ZAMANLAMA"

            t.contains("CONTROL IT") ->
                "TOPU KONTROL ET"

            t.contains("FINISH IT") ||
            t.contains("HIT THE BACK OF THE NET") ->
                "GOL VURUŞU"

            t.contains("RUN WITH IT") ->
                "TOPLA İLERLE"

            else -> null
        }
    }

    // OCR metnini standart hale getirir.
    private fun normalize(value: String): String {
        return value.uppercase()
            .replace(Regex("[^A-Z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // Yalnızca izin verilen menü seçeneklerini bulur.
    private fun allowedButton(text: String): String? {

        val allowed = listOf(
            "END THE DAY",
            "NEXT DAY",
            "NEXT MATCH",
            "RESUME MATCH",
            "PLAY MATCH",
            "START MATCH",
            "ACCEPT THE GOAL",
            "TAKE THE PASS AND SHOOT",
            "CONTROL IT",
            "HIT THE BACK OF THE NET",
            "TAKE THE SHOT",
            "PLAY ON",
            "CONTINUE MATCH",
            "CONTINUE",
            "RESUME",
            "START",
            "SKIP",
            "DONE",
            "PROCEED",
            "CLAIM",
            "RUN WITH IT",
            "FINISH IT"
        )

        return allowed.firstOrNull { button ->
            text == button
        }
    }

    // Ekranda yeşil saha olup olmadığını kontrol eder.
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

    // Ekrana dokunma hareketi gönderir.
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

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {

                override fun onCompleted(
                    gestureDescription: GestureDescription
                ) {
                    Log.d(
                        "GolBot",
                        "Dokunma gönderildi"
                    )
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription
                ) {
                    Log.e(
                        "GolBot",
                        "Dokunma iptal edildi"
                    )
                }
            },
            null
        )

        if (!accepted) {
            Log.e(
                "GolBot",
                "Android dokunmayı kabul etmedi"
            )
        }

        return accepted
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
