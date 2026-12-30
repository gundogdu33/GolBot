package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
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
        var instance: TouchService? = null
        var isRunning = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val recognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var isProcessing = false
    private var loopScheduled = false
    private var shotAttempts = 0

    private val ignoreKeywords = listOf(
        "STARTING", "XI", "GOLD", "COIN", "TRY AGAIN", "REPLAY IT",
        "REPLAY", "WATCH AD", "WATCH", "SHOP", "DUEL", "QUICK",
        "DOUBLE IT", "GO TO VAR", "VAR", "BUY", "OFFER", "GOLBOT",
        "15", "20", "30", "50"
    )

    private val badKeywords = listOf(
        "GOLD", "COIN", "VAR", "REPLAY", "WATCH", "AD",
        "15", "20", "30", "50", "BUY", "SHOP", "TRY AGAIN"
    )

    private val buttonKeywords = listOf(
        "END THE DAY", "END DAY", "NEXT DAY", "START",
        "ACCEPT THE GOAL", "ACCEPT GOAL",
        "TAKE THE PASS AND SHOOT", "PASS AND SHOOT",
        "CONTROL IT", "HIT THE BACK OF THE NET",
        "BACK OF THE NET", "TAKE THE SHOT", "PLAY ON",
        "RESUME MATCH", "CONTINUE MATCH", "PLAY MATCH",
        "NEXT MATCH", "RESUME", "CONTINUE", "ACCEPT",
        "LATER", "SKIP", "NEXT", "DONE", "PROCEED",
        "CLAIM", "OK", "RUN WITH IT", "FINISH IT"
    )

    private val choiceKeywords = listOf(
        "IN THE MATCH", "KEY MOMENT", "MOMENT",
        "PROFESSIONAL", "INTERVIEW", "DECISION", "CROSS?",
        "RUN", "FAMILY", "VISIT", "WARNING", "FATHER",
        "COACH", "AGENT", "TEAM"
    )

    private val dribbleKeywords = listOf(
        "HOLD AND DRAG", "BEAT YOUR MAN", "LEFT OR RIGHT",
        "WING DRIBBLE", "HOLD & DRAG", "BEAT"
    )

    private val loopRunnable = object : Runnable {
        override fun run() {
            loopScheduled = false

            if (!isRunning) return

            if (!isProcessing) {
                captureAndAnalyze()
            }

            scheduleLoop(650L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        Log.i(TAG, "Erişilebilirlik servisi bağlandı.")
        Log.i(TAG, "Android SDK: ${android.os.Build.VERSION.SDK_INT}")

        // Servis bağlanınca bot otomatik başlamaz.
    }

    fun startBot() {
        if (instance !== this) {
            Log.e(TAG, "Servis örneği geçerli değil.")
            return
        }

        isRunning = true
        shotAttempts = 0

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
        // Ekran kontrolü screenshot döngüsünde yapılır.
    }

    override fun onInterrupt() {
        stopBot()
        Log.w(TAG, "Accessibility servisi kesildi.")
    }

    override fun onDestroy() {
        stopBot()
        instance = null

        try {
            recognizer.close()
        } catch (e: Exception) {
            Log.e(TAG, "Recognizer kapatma hatası", e)
        }

        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    private fun captureAndAnalyze() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            Log.e(TAG, "Ekran görüntüsü için Android 11 veya üzeri gerekli.")
            stopBot()
            return
        }

        isProcessing = true
        Log.d(TAG, "Ekran görüntüsü isteniyor...")

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {

                    override fun onSuccess(result: ScreenshotResult) {
                        Log.i(TAG, "EKRAN GÖRÜNTÜSÜ BAŞARILI")

                        var hardwareBitmap: Bitmap? = null
                        var bitmap: Bitmap? = null

                        try {
                            hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer,
                                result.colorSpace
                            )

                            result.hardwareBuffer.close()

                            if (hardwareBitmap == null) {
                                Log.e(TAG, "Hardware bitmap oluşturulamadı.")
                                isProcessing = false
                                return
                            }

                            bitmap = hardwareBitmap.copy(
                                Bitmap.Config.ARGB_8888,
                                false
                            )

                            hardwareBitmap.recycle()
                            hardwareBitmap = null

                            if (bitmap == null) {
                                Log.e(TAG, "Software bitmap oluşturulamadı.")
                                isProcessing = false
                                return
                            }

                            analyzeBitmap(bitmap)

                        } catch (e: Exception) {
                            Log.e(TAG, "Screenshot işleme hatası", e)
                            try {
                                hardwareBitmap?.recycle()
                                bitmap?.recycle()
                            } catch (_: Exception) {
                            }
                            isProcessing = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(
                            TAG,
                            "SCREENSHOT BAŞARISIZ. Hata kodu: $errorCode"
                        )
                        isProcessing = false
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot çağrısı başarısız", e)
            isProcessing = false
        }
    }

    private fun analyzeBitmap(bitmap: Bitmap) {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        Log.d(TAG, "Ekran boyutu: ${bitmap.width} x ${bitmap.height}")

        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                try {
                    val fullText = visionText.text.uppercase()
                    val isPitch = isLivePitchScreen(bitmap)

                    Log.i(TAG, "OCR METNİ: $fullText")
                    Log.i(TAG, "SAHA ALGILANDI: $isPitch")

                    if (isPitch) {
                        if (dribbleKeywords.any { fullText.contains(it) }) {
                            Log.i(TAG, "ÇALIM HAREKETİ")
                            doDribble(w, h)
                            shotAttempts = 0
                        } else {
                            shotAttempts++
                            Log.i(TAG, "3D hareket denemesi: $shotAttempts")
                            smart3dAction(w, h, shotAttempts)

                            if (shotAttempts >= 3) shotAttempts = 0
                        }

                        return@addOnSuccessListener
                    } else {
                        shotAttempts = 0
                    }

                    if (
                        fullText.contains("NEW SITUATION") ||
                        fullText.contains("DON'T SHOW TUTORIALS") ||
                        fullText.contains("THE KEEPER FUMBLES")
                    ) {
                        tap(w * 0.50f, h * 0.63f)
                        return@addOnSuccessListener
                    }

                    if (
                        fullText.contains("ONE MORE CHANCE") ||
                        fullText.contains("MISSED CHANCE") ||
                        fullText.contains("REPLAY IT") ||
                        fullText.contains("15 GOLD") ||
                        fullText.contains("GO TO VAR") ||
                        fullText.contains("POSSIBLE OFFSIDE")
                    ) {
                        tap(w * 0.50f, h * 0.935f)
                        return@addOnSuccessListener
                    }

                    if (
                        fullText.contains("PLAY MATCH") ||
                        fullText.contains("NEXT MATCH") ||
                        fullText.contains("KICK OFF") ||
                        fullText.contains("MATCHDAY")
                    ) {
                        tap(w * 0.30f, h * 0.85f)
                        return@addOnSuccessListener
                    }

                    if (
                        fullText.contains("END THE DAY") ||
                        fullText.contains("END DAY") ||
                        fullText.contains("NEXT DAY")
                    ) {
                        var clicked = false

                        for (block in visionText.textBlocks) {
                            val t = block.text.uppercase()

                            if (
                                (t.contains("END") || t.contains("DAY")) &&
                                block.boundingBox != null
                            ) {
                                val rect = block.boundingBox!!
                                tap(rect.exactCenterX(), rect.exactCenterY())
                                clicked = true
                                break
                            }
                        }

                        if (!clicked) {
                            tap(w * 0.50f, h * 0.86f)
                        }

                        return@addOnSuccessListener
                    }

                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val t = line.text.uppercase()

                            if (ignoreKeywords.any { t.contains(it) }) continue
                            if (badKeywords.any { t.contains(it) }) continue

                            if (
                                buttonKeywords.any { t.contains(it) } &&
                                line.boundingBox != null
                            ) {
                                val rect = line.boundingBox!!
                                Log.i(TAG, "BUTON BULUNDU: $t")

                                tap(
                                    rect.exactCenterX(),
                                    rect.exactCenterY()
                                )
                                return@addOnSuccessListener
                            }
                        }
                    }

                    if (choiceKeywords.any { fullText.contains(it) }) {
                        val targetY = when {
                            fullText.contains("PENALTY") ||
                            fullText.contains("STEP UP") ->
                                if (fullText.contains("GIVE IT TO")) 0.96f
                                else 0.88f

                            fullText.contains("FINISH IT YOURSELF") ||
                            fullText.contains("GIVE IT TO JON") ||
                            fullText.contains("COUNTER-ATTACK") ||
                            fullText.contains("EASY PASS") ||
                            fullText.contains("REMOVE HIS HAND") -> 0.92f

                            else -> 0.84f
                        }

                        tap(w * 0.50f, h * targetY)
                    } else {
                        Log.d(TAG, "Eşleşen buton veya karar bulunamadı.")
                    }

                } catch (e: Exception) {
                    Log.e(TAG, "Ekran analiz hatası", e)
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    isProcessing = false
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "ML Kit OCR hatası", e)

                if (!bitmap.isRecycled) bitmap.recycle()
                isProcessing = false
            }
    }

    private fun isLivePitchScreen(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height

        val xStart = (w * 0.15).toInt()
        val xEnd = (w * 0.85).toInt()
        val yStart = (h * 0.45).toInt()
        val yEnd = (h * 0.72).toInt()

        var greenCount = 0
        var totalCount = 0

        val step = 12
        val hsv = FloatArray(3)

        var y = yStart

        while (y < yEnd) {
            var x = xStart

            while (x < xEnd) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)

                val hue = hsv[0]
                val sat = hsv[1]
                val value = hsv[2]

                if (
                    hue in 75f..165f &&
                    sat > 0.28f &&
                    value > 0.20f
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

        Log.d(TAG, "Yeşil alan oranı: $ratio")

        return totalCount > 0 && ratio > 0.50f
    }

    private fun smart3dAction(w: Float, h: Float, attempt: Int) {
        val goalX = w * 0.36f
        val goalY = h * 0.39f

        when (attempt) {
            1 -> swipe(
                w * 0.50f, h * 0.72f,
                goalX, goalY, 180L
            )

            2 -> tap(goalX, goalY)

            else -> doDribble(w, h)
        }
    }

    private fun doDribble(w: Float, h: Float) {
        val startX = w * 0.50f
        val startY = h * 0.72f

        val goRight = System.currentTimeMillis() % 2L == 0L
        val endX = w * (if (goRight) 0.85f else 0.15f)
        val endY = h * 0.62f

        swipe(startX, startY, endX, endY, 550L)
    }

    private fun tap(x: Float, y: Float) {
        if (!isRunning) return

        Log.i(TAG, "DOKUNMA İSTENDİ: x=$x y=$y")

        val path = Path().apply {
            moveTo(x, y)
        }

        val stroke = GestureDescription.StrokeDescription(
            path, 0, 100
        )

        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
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

        Log.i(TAG, "Dokunma komutu kabul edildi: $accepted")
    }

    private fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ) {
        if (!isRunning) return

        Log.i(
            TAG,
            "KAYDIRMA İSTENDİ: ($x1,$y1) -> ($x2,$y2)"
        )

        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }

        val stroke = GestureDescription.StrokeDescription(
            path, 0, durationMs
        )

        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    Log.i(TAG, "KAYDIRMA TAMAMLANDI")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    Log.e(TAG, "KAYDIRMA İPTAL EDİLDİ")
                }
            },
            handler
        )

        Log.i(TAG, "Kaydırma komutu kabul edildi: $accepted")
    }
}
