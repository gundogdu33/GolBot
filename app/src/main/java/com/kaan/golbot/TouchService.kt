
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
        const val TAG = "GolBot"

        @Volatile
        var instance: TouchService? = null

        @Volatile
        var isRunning = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private val recognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile
    private var isProcessing = false

    private var loopScheduled = false
    private var lastActionTime = 0L
    private var lastScreenText = ""
    private var sameScreenCount = 0

    private val loopRunnable = object : Runnable {
        override fun run() {
            loopScheduled = false

            if (!isRunning) return

            if (!isProcessing) {
                captureAndAnalyze()
            }

            scheduleLoop(1000L)
        }
    }

    private val safeButtons = listOf(
        "PLAY MATCH",
        "NEXT MATCH",
        "KICK OFF",
        "MATCHDAY",
        "END THE DAY",
        "END DAY",
        "NEXT DAY",
        "ACCEPT THE GOAL",
        "ACCEPT GOAL",
        "CONTINUE MATCH",
        "RESUME MATCH",
        "PLAY ON",
        "NEXT",
        "CONTINUE",
        "RESUME",
        "PROCEED",
        "DONE"
    )

    private val dangerousKeywords = listOf(
        "GO TO THE CITY",
        "GO TO CITY",
        "SHOP",
        "BUY",
        "PURCHASE",
        "15 GOLD",
        "20 GOLD",
        "WATCH AD",
        "WATCH VIDEO",
        "DOUBLE IT",
        "GET GOLD",
        "FREE GOLD"
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        Log.i(TAG, "GolBot erişilebilirlik servisine bağlandı.")
        Log.i(TAG, "Android SDK: ${Build.VERSION.SDK_INT}")
    }

    fun startBot() {
        if (instance !== this) {
            Log.e(TAG, "Servis bağlantısı geçerli değil.")
            return
        }

        isRunning = true
        lastActionTime = 0L
        sameScreenCount = 0
        lastScreenText = ""

        Log.i(TAG, "BOT BAŞLATILDI")
        scheduleLoop(0L)
    }

    fun stopBot() {
        isRunning = false

        handler.removeCallbacks(loopRunnable)
        loopScheduled = false

        Log.i(TAG, "BOT DURDURULDU")
    }

    private fun scheduleLoop(delay: Long) {
        if (!loopScheduled && isRunning) {
            loopScheduled = true
            handler.postDelayed(loopRunnable, delay)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Ekran analizi screenshot ve OCR ile yapılır.
    }

    override fun onInterrupt() {
        stopBot()
        Log.w(TAG, "Erişilebilirlik servisi kesildi.")
    }

    override fun onDestroy() {
        stopBot()
        instance = null

        try {
            recognizer.close()
        } catch (e: Exception) {
            Log.e(TAG, "OCR kapatma hatası", e)
        }

        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    private fun captureAndAnalyze() {
        if (Build.VERSION.SDK_INT < 30) {
            Log.e(TAG, "Android 11 veya üzeri gerekli.")
            stopBot()
            return
        }

        if (isProcessing || !isRunning) return

        isProcessing = true

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {

                    override fun onSuccess(result: ScreenshotResult) {
                        var hardwareBitmap: Bitmap? = null
                        var bitmap: Bitmap? = null

                        try {
                            hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer,
                                result.colorSpace
                            )

                            if (hardwareBitmap == null) {
                                Log.e(TAG, "Ekran görüntüsü oluşturulamadı.")
                                return
                            }

                            bitmap = hardwareBitmap.copy(
                                Bitmap.Config.ARGB_8888,
                                false
                            )

                            if (bitmap == null) {
                                Log.e(TAG, "Bitmap kopyalanamadı.")
                                return
                            }

                            Log.d(
                                TAG,
                                "Ekran görüntüsü: ${bitmap.width} x ${bitmap.height}"
                            )

                        } catch (e: Exception) {
                            Log.e(TAG, "Screenshot işleme hatası", e)
                        } finally {
                            try {
                                hardwareBitmap?.recycle()
                            } catch (_: Exception) {
                            }

                            try {
                                result.hardwareBuffer.close()
                            } catch (_: Exception) {
                            }
                        }

                        if (bitmap == null) {
                            isProcessing = false
                            return
                        }

                        analyzeBitmap(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "Screenshot hatası: $errorCode")
                        isProcessing = false
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ekran görüntüsü alınamadı.", e)
            isProcessing = false
        }
    }

    private fun analyzeBitmap(bitmap: Bitmap) {
        try {
            val image = InputImage.fromBitmap(bitmap, 0)

            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    try {
                        if (!isRunning) return@addOnSuccessListener

                        val fullText =
                            visionText.text.uppercase().trim()

                        Log.i(TAG, "OKUNAN EKRAN: $fullText")

                        trackScreen(fullText)

                        if (fullText.isBlank()) {
                            Log.d(TAG, "Ekranda okunabilir yazı yok.")
                            return@addOnSuccessListener
                        }

                        if (isDangerousScreen(fullText)) {
                            Log.w(
                                TAG,
                                "Altın, reklam veya şehir ekranı algılandı. Dokunulmayacak."
                            )
                            return@addOnSuccessListener
                        }

                        val pitch = isLivePitchScreen(bitmap)

                        if (pitch) {
                            Log.i(
                                TAG,
                                "MAÇ SAHASI ALGILANDI. Şut ve rakip analizi bekleniyor."
                            )

                            // Bu sürümde rastgele şut veya çalım yapılmaz.
                            // Kale, top ve rakip algılama sonraki aşamada eklenecek.

                            return@addOnSuccessListener
                        }

                        if (isRecentAction()) {
                            Log.d(TAG, "Yeni işlem için bekleniyor.")
                            return@addOnSuccessListener
                        }

                        handleMenuScreen(visionText)

                    } catch (e: Exception) {
                        Log.e(TAG, "Ekran analizi hatası", e)
                    } finally {
                        if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }

                        isProcessing = false
                    }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "OCR hatası", e)

                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }

                    isProcessing = false
                }

        } catch (e: Exception) {
            Log.e(TAG, "OCR başlatılamadı.", e)

            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }

            isProcessing = false
        }
    }

    private fun trackScreen(text: String) {
        if (text == lastScreenText) {
            sameScreenCount++
        } else {
            lastScreenText = text
            sameScreenCount = 1
        }

        Log.d(TAG, "Aynı ekranda kalma sayısı: $sameScreenCount")
    }

    private fun isDangerousScreen(text: String): Boolean {
        return dangerousKeywords.any { text.contains(it) }
    }

    private fun isRecentAction(): Boolean {
        return System.currentTimeMillis() - lastActionTime < 1800L
    }

    private fun isLivePitchScreen(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height

        val xStart = (w * 0.15f).toInt()
        val xEnd = (w * 0.85f).toInt()
        val yStart = (h * 0.45f).toInt()
        val yEnd = (h * 0.78f).toInt()

        var greenCount = 0
        var totalCount = 0

        val hsv = FloatArray(3)
        val step = 12

        var y = yStart

        while (y < yEnd) {
            var x = xStart

            while (x < xEnd) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)

                if (
                    hsv[0] in 75f..165f &&
                    hsv[1] > 0.28f &&
                    hsv[2] > 0.20f
                ) {
                    greenCount++
                }

                totalCount++
                x += step
            }

            y += step
        }

        val ratio = if (totalCount > 0) {
            greenCount.toFloat() / totalCount
        } else {
            0f
        }

        Log.d(TAG, "Saha yeşil alan oranı: $ratio")

        return ratio > 0.50f
    }

    private fun handleMenuScreen(
        visionText: com.google.mlkit.vision.text.Text
    ) {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val text = line.text.uppercase().trim()

                if (text.isBlank()) continue

                if (dangerousKeywords.any { text.contains(it) }) {
                    Log.w(TAG, "Riskli buton atlandı: $text")
                    continue
                }

                val matched = safeButtons.firstOrNull {
                    text.contains(it)
                }

                if (matched != null) {
                    val rect = line.boundingBox

                    if (rect == null) {
                        Log.w(TAG, "Buton konumu bulunamadı: $text")
                        continue
                    }

                    Log.i(TAG, "GÜVENLİ BUTON BULUNDU: $text")

                    tap(
                        rect.exactCenterX(),
                        rect.exactCenterY()
                    )

                    return
                }
            }
        }

        Log.d(TAG, "Bu ekranda güvenli bir işlem bulunamadı.")
    }

    private fun tap(x: Float, y: Float) {
        if (!isRunning) return
        if (isRecentAction()) return

        lastActionTime = System.currentTimeMillis()

        Log.i(TAG, "DOKUNMA: x=$x y=$y")

        val path = Path().apply {
            moveTo(x, y)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(path, 0, 100)
            )
            .build()

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {

                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    Log.i(TAG, "DOKUNMA TAMAMLANDI")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    Log.e(TAG, "DOKUNMA İPTAL EDİLDİ")
                }
            },
            handler
        )

        Log.i(TAG, "Dokunma kabul edildi: $accepted")
    }
}
