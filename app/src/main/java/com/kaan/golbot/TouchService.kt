package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning: Boolean = false

        fun startBot() {
            isRunning = true
            instance?.let { svc ->
                svc.isProcessing = false
                svc.handler.removeCallbacks(svc.loopRunnable)
                svc.handler.post(svc.loopRunnable)
            }
        }

        fun stopBot() {
            isRunning = false
            instance?.let { svc ->
                svc.isProcessing = false
                svc.handler.removeCallbacks(svc.loopRunnable)
            }
        }
    }

    internal val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    internal var isProcessing = false
    private var processingStartedAt = 0L
    private var currentPackage = ""
    private var shotAttempts = 0

    // Hedef oyun paket kilidi (sehir/baska uygulamalara tiklamayi engeller)
    private val targetPackageContains = listOf("starkick", "star")

    // --- KURALLAR ---
    private val ignoreKeywords = listOf(
        "STARTING", "XI", "GOLD", "COIN", "TRY AGAIN", "REPLAY IT", "REPLAY",
        "WATCH AD", "WATCH", "SHOP", "DUEL", "QUICK", "DOUBLE IT",
        "GO TO VAR", "VAR", "BUY", "OFFER", "GOLBOT", "15", "20", "30", "50",
        "CITY", "TOWN", "MAP", "TRAVEL", "STORE", "SETTINGS"
    )

    private val badKeywords = listOf(
        "GOLD", "COIN", "VAR", "REPLAY", "WATCH", "AD",
        "15", "20", "30", "50", "BUY", "SHOP", "TRY AGAIN"
    )

    private val buttonKeywords = listOf(
        "END THE DAY", "END DAY", "NEXT DAY",
        "START", "ACCEPT THE GOAL", "ACCEPT GOAL",
        "TAKE THE PASS AND SHOOT", "PASS AND SHOOT", "CONTROL IT",
        "HIT THE BACK OF THE NET", "BACK OF THE NET", "TAKE THE SHOT",
        "PLAY ON", "RESUME MATCH", "CONTINUE MATCH", "PLAY MATCH",
        "NEXT MATCH", "RESUME", "CONTINUE", "ACCEPT",
        "SKIP", "DONE", "PROCEED", "CLAIM",
        "RUN WITH IT", "FINISH IT"
    )

    private val choiceKeywords = listOf(
        "IN THE MATCH", "KEY MOMENT", "MOMENT", "PROFESSIONAL",
        "INTERVIEW", "DECISION", "CROSS?", "RUN",
        "FAMILY", "WARNING", "FATHER", "COACH", "AGENT"
    )

    private val dribbleKeywords = listOf(
        "HOLD AND DRAG", "BEAT YOUR MAN", "LEFT OR RIGHT",
        "WING DRIBBLE", "HOLD & DRAG", "BEAT"
    )

    internal val loopRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (isProcessing && now - processingStartedAt > 8000L) {
                isProcessing = false
            }
            if (isRunning && !isProcessing && isTargetGameActive()) {
                captureAndAnalyze()
            }
            handler.postDelayed(this, 650L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        handler.removeCallbacks(loopRunnable)
        handler.post(loopRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()?.lowercase()
        if (!pkg.isNullOrBlank()) {
            currentPackage = pkg
        }
    }

    override fun onInterrupt() {
        isRunning = false
        isProcessing = false
        handler.removeCallbacks(loopRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        isProcessing = false
        instance = null
        handler.removeCallbacks(loopRunnable)
        screenshotExecutor.shutdown()
    }

    private fun isTargetGameActive(): Boolean {
        val activePkg = (rootInActiveWindow?.packageName?.toString() ?: currentPackage).lowercase()
        if (activePkg.isBlank()) return false
        return targetPackageContains.any { activePkg.contains(it) }
    }

    private fun captureAndAnalyze() {
        isProcessing = true
        processingStartedAt = SystemClock.elapsedRealtime()

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            screenshotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                        result.hardwareBuffer,
                        result.colorSpace
                    )
                    result.hardwareBuffer.close()

                    val bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                    hardwareBitmap?.recycle()

                    if (bitmap == null) {
                        isProcessing = false
                        return
                    }

                    analyzeBitmap(bitmap)
                }

                override fun onFailure(errorCode: Int) {
                    isProcessing = false
                }
            }
        )
    }

    private fun analyzeBitmap(bitmap: Bitmap) {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                try {
                    if (!isTargetGameActive()) return@addOnSuccessListener

                    val fullText = visionText.text.uppercase()
                    val isPitch = isLivePitchScreen(bitmap)

                    // 0. 3D Saha kontrolu (Once calim mi diye bak)
                    if (isPitch) {
                        if (dribbleKeywords.any { fullText.contains(it) }) {
                            doDribble(w, h)
                            shotAttempts = 0
                        } else {
                            shotAttempts++
                            smart3dAction(w, h, shotAttempts)
                            if (shotAttempts >= 3) shotAttempts = 0
                        }
                        return@addOnSuccessListener
                    } else {
                        shotAttempts = 0
                    }

                    // 1. Tutorial / "NEW SITUATION"
                    if (fullText.contains("NEW SITUATION") ||
                        fullText.contains("DON'T SHOW TUTORIALS") ||
                        fullText.contains("THE KEEPER FUMBLES")
                    ) {
                        tap(w * 0.50f, h * 0.63f)
                        return@addOnSuccessListener
                    }

                    // 2. Reklamli / Altinli / VAR ekranlari -> ucretsiz gec
                    if (fullText.contains("ONE MORE CHANCE") ||
                        fullText.contains("MISSED CHANCE") ||
                        fullText.contains("REPLAY IT") ||
                        fullText.contains("15 GOLD") ||
                        fullText.contains("GO TO VAR") ||
                        fullText.contains("POSSIBLE OFFSIDE")
                    ) {
                        tap(w * 0.50f, h * 0.935f)
                        return@addOnSuccessListener
                    }

                    // 3. Ana Menu -> PLAY MATCH
                    if (fullText.contains("PLAY MATCH") ||
                        fullText.contains("NEXT MATCH") ||
                        fullText.contains("KICK OFF") ||
                        fullText.contains("MATCHDAY")
                    ) {
                        tap(w * 0.30f, h * 0.85f)
                        return@addOnSuccessListener
                    }

                    // 4. Gun sonu -> END THE DAY / END DAY
                    if (fullText.contains("END THE DAY") ||
                        fullText.contains("END DAY") ||
                        fullText.contains("NEXT DAY")
                    ) {
                        var clicked = false
                        for (block in visionText.textBlocks) {
                            val t = block.text.uppercase()
                            val rect = block.boundingBox
                            if ((t.contains("END") || t.contains("DAY")) && rect != null) {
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

                    // 5. Guvenli Buton Tiklama (STARTING XI ve ALTIN/VAR engelli)
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val t = line.text.uppercase()
                            val rect = line.boundingBox ?: continue
                            if (ignoreKeywords.any { t.contains(it) }) continue
                            if (badKeywords.any { t.contains(it) }) continue
                            if (buttonKeywords.any { t.contains(it) }) {
                                tap(rect.exactCenterX(), rect.exactCenterY())
                                return@addOnSuccessListener
                            }
                        }
                    }

                    // 6. Karar Ekranlari
                    if (choiceKeywords.any { fullText.contains(it) }) {
                        val targetY = when {
                            fullText.contains("PENALTY") || fullText.contains("STEP UP") ->
                                if (fullText.contains("GIVE IT TO")) 0.96f else 0.88f
                            fullText.contains("FINISH IT YOURSELF") ||
                                fullText.contains("GIVE IT TO JON") ||
                                fullText.contains("COUNTER-ATTACK") ||
                                fullText.contains("EASY PASS") ||
                                fullText.contains("REMOVE HIS HAND") -> 0.92f
                            else -> 0.84f
                        }
                        tap(w * 0.50f, h * targetY)
                    }
                } finally {
                    bitmap.recycle()
                    isProcessing = false
                }
            }
            .addOnFailureListener {
                bitmap.recycle()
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
                val valB = hsv[2]
                if (hue in 75f..165f && sat > 0.28f && valB > 0.20f) {
                    greenCount++
                }
                totalCount++
                x += step
            }
            y += step
        }
        return totalCount > 0 && (greenCount.toFloat() / totalCount.toFloat()) > 0.50f
    }

    private fun smart3dAction(w: Float, h: Float, attempt: Int) {
        val goalX = w * 0.36f
        val goalY = h * 0.39f
        when (attempt) {
            1 -> swipe(w * 0.50f, h * 0.72f, goalX, goalY, 180L)
            2 -> tap(goalX, goalY)
            else -> doDribble(w, h)
        }
    }

    private fun doDribble(w: Float, h: Float) {
        val startX = w * 0.50f
        val startY = h * 0.72f
        val goRight = (System.currentTimeMillis() % 2L == 0L)
        val endX = w * (if (goRight) 0.85f else 0.15f)
        val endY = h * 0.62f
        swipe(startX, startY, endX, endY, 550L)
    }

    private fun tap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
