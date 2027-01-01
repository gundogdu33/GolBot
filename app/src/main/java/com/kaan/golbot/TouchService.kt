package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class TouchService : AccessibilityService() {

    companion object {
        @Volatile var instance: TouchService? = null
        @Volatile var isRunning = false
        @Volatile var status = "Servis bekleniyor"
        @Volatile var lastStopReason = "Henüz durmadı"
    }

    private enum class PositionType {
        NORMAL_SHOT, FIRST_TIME_SHOT, CHIP_SHOT, FREE_KICK, PENALTY,
        BICYCLE_KICK, DRIBBLE, PASS, CONTROL, TIMING, RUN, RESULT, UNKNOWN
    }

    private data class VisualAnalysis(
        val greenRatio: Double, val whiteCandidates: Int, val goalCandidates: Int,
        val keeperCandidates: Int, val likelyGoalRegion: Rect?, val likelyKeeperRegion: Rect?,
        val shotTargetX: Float?, val shotTargetY: Float?, val isTightAngle: Boolean,
        val screenshotWidth: Int, val screenshotHeight: Int
    )

    private data class ScreenPoint(val x: Float, val y: Float, val screenWidth: Int, val screenHeight: Int)
    private data class GameDecision(val type: PositionType, val instruction: String, val action: String)
    private data class KeeperProfile(
        val lowShotsWeak: Boolean = false, val highShotsWeak: Boolean = false,
        val aerialStrong: Boolean = false, val aerialWeak: Boolean = false
    )
    private data class CardBlock(val text: String, val bounds: android.graphics.Rect, val score: Int)

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile private var screenshotBusy = false
    @Volatile private var openCvReady = false
    @Volatile private var isPaused = false

    private var dynamicBlockedWords: List<String> = emptyList()
    private var dribbleDurationMs: Long = 480L
    private var dribbleDistanceRatio: Float = 0.22f
    private var loopDelayMs: Long = 500L

    private var floatingView: View? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var statusDot: TextView? = null

    private var lastTapText = ""
    private var lastTapTime = 0L
    private var lastProgressTime = 0L
    private var lastDecision = ""

    private var lastMenuTapTime = 0L
    private var menuTapCount = 0
    private val menuTapCooldown = 550L
    private val maximumMenuTaps = 400

    private var stableShotFrames = 0
    private var aerialFrames = 0
    private var aerialExtraDelayMs = 0L
    private var previousTargetX: Float? = null
    private var previousTargetY: Float? = null
    private var actionTriggered = false
    private var passToShotFastLane = false
    private var lastPassOrControlTime = 0L
    private var instructionMisses = 0
    private var lastAutoActionTime = 0L
    private val requiredStableFrames = 1
    private val requiredAerialFrames = 2
    private val targetStabilityLimit = 60f
    private val autoActionCooldown = 1200L
    private val fastShotCooldown = 180L

    private var lastDribbleTime = 0L
    private val dribbleCooldown = 1200L
    private var lastDribbleDirection = 0
    private var leftDribbleLosses = 0
    private var rightDribbleLosses = 0
    private var nextPreferredDirection = 1
    private var lastDribblePrompt = ""

    private var lastHandledResult = ""
    private var lastHandledResultTime = 0L
    private var penaltySideToggle = 1
    private var pitchActionToggle = 0
    @Volatile private var frameTime = 0L
    private var ringTapsScreen = false
    private var dribbleUntil = 0L
    private var forbidden: List<android.graphics.Rect> = emptyList()

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                updateDot(false)
                Log.w("GolBot", "Döngü durdu: isRunning=false | Sebep=$lastStopReason")
                return
            }
            updateDot(true)
            if (System.currentTimeMillis() - lastProgressTime > 6000L) {
                menuTapCount = 0; lastTapText = ""; ringTapPending = false; screenshotBusy = false
                resetActionTracking(); lastProgressTime = System.currentTimeMillis()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) takeGameScreenshot()
            else stopBot("Android sürümü desteklenmiyor")
            handler.postDelayed(this, loopDelayMs.coerceAtMost(350L))
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        reloadSettings()
        openCvReady = try { OpenCVLoader.initLocal() } catch (e: Exception) { false }
        status = if (openCvReady) "OCR ve OpenCV hazır" else "OCR hazır - OpenCV başlatılamadı"
    }

    fun reloadSettings() {
        val prefs = getSharedPreferences("golbot_prefs", MODE_PRIVATE)
        val raw = prefs.getString(
            "blocked_words",
            "FINISH MATCH,MACI BITIR,MAÇI BİTİR,WATCH AD,WATCH VIDEO,WATCH,FREE AD,REWARD,VIDEO,SKIP AD,SPONSOR,15 GOLD,GOLD,INVEST,CITY,TOWN,GO INTO TOWN,HEAD INTO TOWN,DOWNTOWN,MAP,TRAVEL,STORE,SETTINGS,GO TO VAR,VAR,REPLAY,DOUBLE IT,TRY AGAIN"
        ) ?: ""
        val merged = (raw.split(",") + listOf(
            "FINISH MATCH", "CITY", "TOWN", "HEADING TO", "PREPARING THE CITY", "TRAVEL", "MAP",
            "WATCH AD", "WATCH AN AD", "AN AD", "15 GOLD", "GOLD", "QUIT", "FORFEIT"
        )).map { normalize(it) }.filter { it.isNotBlank() }.distinct()
        dynamicBlockedWords = merged
        dribbleDurationMs = prefs.getLong("dribble_duration", 480L).coerceIn(200L, 1200L)
        dribbleDistanceRatio = prefs.getFloat("dribble_distance", 0.22f).coerceIn(0.10f, 0.45f)
        loopDelayMs = prefs.getLong("loop_delay", 500L).coerceIn(250L, 2000L)
    }

    private fun updateDot(running: Boolean) {
        handler.post {
            statusDot?.setTextColor(if (running) Color.parseColor("#00E676") else Color.parseColor("#FF5252"))
            statusDot?.text = "●"
        }
    }

    fun showFloatingControls() {
        handler.post {
            if (floatingView != null) { updateDot(isRunning); return@post }
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(4, 4, 4, 4)
                setBackgroundColor(Color.parseColor("#CC1A1A1A"))
            }
            val dot = TextView(this).apply {
                text = "●"
                textSize = 10f
                setPadding(4, 0, 4, 0)
                setTextColor(if (isRunning) Color.parseColor("#00E676") else Color.parseColor("#FF5252"))
            }
            statusDot = dot
            val version = TextView(this).apply { text = "v10"; textSize = 10f; setTextColor(Color.WHITE) }
            val btnPlay = Button(this).apply {
                text = "Başlat"
                setOnClickListener { isPaused = false; reloadSettings(); startBot() }
            }
            val btnPause = Button(this).apply {
                text = "Beklet"
                setOnClickListener { isPaused = true; stopBot("Yüzen çubuktan Beklet"); status = "Bekletildi" }
            }
            val btnStop = Button(this).apply {
                text = "Durdur"
                setOnClickListener { isPaused = false; stopBot("Yüzen çubuktan Durdur"); hideFloatingControls() }
            }
            bar.addView(version); bar.addView(dot)
            for (button in listOf(btnPlay, btnPause, btnStop)) {
                button.textSize = 10f; button.minWidth = 0; button.minimumWidth = 0; button.minHeight = 0; button.minimumHeight = 0
                button.setPadding(8, 8, 8, 8); bar.addView(button)
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = 0; y = (resources.displayMetrics.heightPixels * 0.24f).toInt() }

            var initialX = 0; var initialY = 0; var touchX = 0f; var touchY = 0f
            bar.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> { initialX = params.x; initialY = params.y; touchX = event.rawX; touchY = event.rawY; false }
                    MotionEvent.ACTION_MOVE -> { params.x = initialX + (event.rawX - touchX).toInt(); params.y = initialY + (event.rawY - touchY).toInt(); wm.updateViewLayout(bar, params); true }
                    else -> false
                }
            }
            try { wm.addView(bar, params); floatingView = bar; floatingParams = params } catch (e: Exception) { Log.e("GolBot", "Yüzen çubuk eklenemedi", e) }
        }
    }

    fun hideFloatingControls() {
        handler.post {
            val view = floatingView ?: return@post
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) } catch (_: Exception) {}
            floatingView = null; floatingParams = null; statusDot = null
        }
    }

    fun startBot() {
        if (instance !== this) return
        reloadSettings()
        isRunning = true; isPaused = false; lastStopReason = "Çalışıyor"
        resetMatchCycleCounters()
        handler.removeCallbacks(loopRunnable)
        updateDot(true)
        status = "GolBot çalışıyor"
        handler.post(loopRunnable)
    }

    fun stopBot(reason: String = "Manuel durduruldu") {
        lastStopReason = reason
        isRunning = false
        handler.removeCallbacks(loopRunnable)
        resetActionTracking()
        updateDot(false)
        status = "GolBot durduruldu ($reason)"
    }

    private fun resetMatchCycleCounters() {
        resetActionTracking()
        aerialExtraDelayMs = 0L
        lastMenuTapTime = 0L; menuTapCount = 0; lastTapText = ""; lastTapTime = 0L; lastDecision = ""
        lastProgressTime = System.currentTimeMillis()
        lastDribbleTime = 0L; lastDribbleDirection = 0; leftDribbleLosses = 0; rightDribbleLosses = 0; nextPreferredDirection = 1; lastDribblePrompt = ""
        lastHandledResult = ""; lastHandledResultTime = 0L; penaltySideToggle = 1; pitchActionToggle = 0
    }

    private fun scaleDownBitmap(src: Bitmap, maxWidth: Int = 720): Bitmap {
        if (src.width <= maxWidth) return src
        val ratio = maxWidth.toFloat() / src.width.toFloat()
        val newH = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, maxWidth, newH, true)
    }

    private fun takeGameScreenshot() {
        if (screenshotBusy || !isRunning) return
        screenshotBusy = true
        handler.postDelayed({ if (screenshotBusy) screenshotBusy = false }, 2800L)
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var rawBitmap: Bitmap? = null
                    var scaledBitmap: Bitmap? = null
                    frameTime = System.currentTimeMillis()
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        rawBitmap = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        screenshot.hardwareBuffer.close()
                        if (rawBitmap == null) { screenshotBusy = false; return }
                        scaledBitmap = scaleDownBitmap(rawBitmap, 720)
                        if (scaledBitmap !== rawBitmap) { rawBitmap.recycle(); rawBitmap = null }
                        analyzeScreen(scaledBitmap)
                    } catch (e: Exception) {
                        try { screenshot.hardwareBuffer.close() } catch (_: Exception) {}
                        rawBitmap?.recycle(); scaledBitmap?.recycle(); screenshotBusy = false
                    }
                }
                override fun onFailure(errorCode: Int) { status = "Ekran görüntüsü alınamadı: $errorCode"; screenshotBusy = false }
            })
        } catch (_: Exception) { screenshotBusy = false }
    }

    private fun analyzeScreen(bitmap: Bitmap) {
        if (!isRunning) { bitmap.recycle(); screenshotBusy = false; return }
        val now = System.currentTimeMillis()
        if (now - lastProgressTime > 4500L) {
            actionTriggered = false; lastTapText = ""; screenshotBusy = false
        }
        val fastLaneActive = passToShotFastLane && (now - lastPassOrControlTime <= 3500L)
        if (!fastLaneActive) passToShotFastLane = false
        val visual = if (openCvReady) analyzeVisualFrame(bitmap) else null
        val pitchDetected = visual?.greenRatio?.let { it > 0.18 } ?: looksLikePitch(bitmap)
        if (pitchDetected) findRing(bitmap)?.let { ring ->
            val goal = visual?.likelyGoalRegion
            val keeper = visual?.likelyKeeperRegion
            if (ringTapsScreen) scheduleRingTap(ring, ring.x, ring.y, bitmap.width, bitmap.height)
            else if (goal != null) {
                val right = keeper == null || keeper.x + keeper.width / 2 < goal.x + goal.width / 2
                scheduleRingTap(ring, goal.x + goal.width * (if (right) 0.84f else 0.16f), goal.y + goal.height * 0.65f, bitmap.width, bitmap.height)
            }
        }
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                if (!isRunning) return@addOnSuccessListener
                val text = normalize(result.text)
                if (containsFuzzy(text, "HEADING TO THE CITY") || containsFuzzy(text, "PREPARING THE CITY")) return@addOnSuccessListener
                if (isMatchResultScreen(text) || containsFuzzy(text, "WEEKEND")) { menuTapCount = 0; lastTapText = ""; actionTriggered = false }
                if (handleUiScreen(result, bitmap, text)) return@addOnSuccessListener
                forbidden = result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                    val t = normalize(l.text); val b = l.boundingBox
                    if (b != null && (containsFuzzy(t, "GOLD") || containsFuzzy(t, "WATCH AN AD") || containsFuzzy(t, "WATCH AD")))
                        android.graphics.Rect(b.left - b.width() * 8 / 10, b.top - b.height() * 2, b.right + b.width() * 8 / 10, b.bottom + b.height() * 2)
                    else null
                }
                if (containsFuzzy(text, "RING FILLS") || containsFuzzy(text, "HALKA DOLUNCA") || containsFuzzy(text, "RING IS FULL")) {
                    ringTapsScreen = !(containsFuzzy(text, "WHERE") || containsFuzzy(text, "GOAL") || containsFuzzy(text, "VURACAGIN"))
                    dribbleUntil = 0L
                    return@addOnSuccessListener
                }
                val decision = analyzeGameDecision(text)
                if (analyzeMenu(result, bitmap, pitchDetected, decision)) return@addOnSuccessListener
                if (decision?.type != PositionType.RESULT && System.currentTimeMillis() - lastHandledResultTime > 2200L) {
                    lastHandledResult = ""; lastHandledResultTime = 0L
                }
                if (decision != null && decision.type != PositionType.DRIBBLE) dribbleUntil = 0L
                if (decision == null && pitchDetected && System.currentTimeMillis() < dribbleUntil) { continueDribble(bitmap, visual); return@addOnSuccessListener }
                if (decision != null && decision.type != PositionType.RESULT && !pitchDetected) return@addOnSuccessListener
                if (decision != null) {
                    when (decision.type) {
                        PositionType.RESULT -> { processResult(text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.DRIBBLE -> { menuTapCount = 0; processDribble(bitmap, text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.CHIP_SHOT -> { menuTapCount = 0; processChipShot(visual, bitmap); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.BICYCLE_KICK -> { menuTapCount = 0; ringTapsScreen = false; showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.FREE_KICK -> { menuTapCount = 0; processAutoShot(visual, bitmap, text, true, containsFuzzy(text, "WIND"), false); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.PENALTY -> { menuTapCount = 0; processPenaltyShot(visual, bitmap, canTapGoal(text)); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.NORMAL_SHOT, PositionType.FIRST_TIME_SHOT -> {
                            menuTapCount = 0; processAutoShot(visual, bitmap, text, false, containsFuzzy(text, "WIND"), fastLaneActive)
                            showDecision(decision, visual); return@addOnSuccessListener
                        }
                        PositionType.PASS -> { menuTapCount = 0; processPassOrRing(bitmap, visual, text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.TIMING -> { menuTapCount = 0; showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.CONTROL -> {
                            menuTapCount = 0; passToShotFastLane = true; lastPassOrControlTime = System.currentTimeMillis(); actionTriggered = false
                            processAutoShot(visual, bitmap, text, false, containsFuzzy(text, "WIND"), true)
                            showDecision(decision, visual); return@addOnSuccessListener
                        }
                        PositionType.RUN -> { menuTapCount = 0; showDecision(decision, visual); return@addOnSuccessListener }
                        else -> Unit
                    }
                } else registerInstructionMiss()
            }
            .addOnCompleteListener { bitmap.recycle(); screenshotBusy = false }
    }

    // Menü ve karar ekranları: burada şut/çalım hareketi yapılmaz
    private fun handleUiScreen(result: Text, bitmap: Bitmap, text: String): Boolean {
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { l -> l.boundingBox?.let { normalize(l.text) to it } }
        if (containsFuzzy(text, "DRESSING ROOM")) {
            tapUi(bitmap, bitmap.width * 0.078f, bitmap.height * 0.078f) // geri oku
            return true
        }
        fun press(line: Pair<String, android.graphics.Rect>?): Boolean {
            if (line == null) return false
            tapUi(bitmap, line.second.exactCenterX(), line.second.exactCenterY())
            return true
        }
        val onNavBar = lines.firstOrNull { (t, b) -> t == "HOME" && b.centerY() > bitmap.height * 0.93f }
        if (onNavBar != null && (containsFuzzy(text, "LEAGUE") || containsFuzzy(text, "SHOP")) && !containsFuzzy(text, "PLAY MATCH")) return press(onNavBar)
        // Altin/reklam teklifi: alttaki yaziyla gec, yesil dugmeye basma
        if (containsFuzzy(text, "ONE MORE CHANCE") || containsFuzzy(text, "OFFSIDE CHECK") || containsFuzzy(text, "TO VAR") || containsFuzzy(text, "15 GOLD")) {
            dribbleUntil = 0L
            val pass = lines.filter { (t, b) -> b.centerY() > bitmap.height * 0.80f && (containsFuzzy(t, "PLAY ON") || t == "CONTINUE" || t.startsWith("ACCEPT")) }
                .maxByOrNull { it.second.centerY() }
            if (!press(pass) && containsFuzzy(text, "ONE MORE CHANCE")) tapUi(bitmap, bitmap.width * 0.5f, bitmap.height * 0.944f)
            return true // bu ekranda baska hicbir yere basilmaz
        }
        if (press(lines.firstOrNull { it.first == "NO THANKS" || it.first == "THANKS" })) return true
        if (press(lines.firstOrNull { it.first.endsWith("END THE DAY") })) return true
        // Sehir/arkadas secimi karti
        if (!containsFuzzy(text, "DECISION") && (containsFuzzy(text, "PROFESSIONALISM") || containsFuzzy(text, "IN TOWN"))) {
            val opts = lines.filter { (t, b) -> b.centerY() > bitmap.height * 0.6f && b.left < bitmap.width * 0.14f && t.length >= 8 }.sortedBy { it.second.top }
            val pro = opts.indexOfFirst { containsFuzzy(it.first, "PROFESSIONALISM") }
            if (press(if (pro > 0) opts[pro - 1] else opts.firstOrNull())) return true
        }
        if (press(lines.firstOrNull { (t, b) -> (t == "CONTINUE" || t == "START") && b.centerY() > bitmap.height * 0.55f })) return true
        val green = findGreenButton(bitmap)
        if (green != null) {
            val inside = lines.filter { green.contains(it.second.centerX(), it.second.centerY()) }
            if (inside.none { isBlockedButtonText(it.first) }) {
                tapUi(bitmap, green.exactCenterX(), green.exactCenterY())
                return true
            }
        }
        if (containsFuzzy(text, "DECISION") || containsFuzzy(text, "KEY MOMENT")) {
            val options = lines.filter { it.second.centerY() > bitmap.height * 0.55f }
            val header = lines.firstOrNull { containsFuzzy(it.first, "KEY MOMENT") || containsFuzzy(it.first, "DECISION") }?.second
            val boxed = options.filter { (t, b) ->
                header != null && b.top > header.bottom && b.left < bitmap.width * 0.14f && t.length >= 4 && !isBlockedButtonText(t)
            }.sortedBy { it.second.top }
            // once hoca guveni artan, sonra sut secenegi, sonra ilk secenek
            val trust = options.firstOrNull { containsFuzzy(it.first, "COACH TRUST") && hasGreenText(bitmap, it.second) }
            val shoot = boxed.firstOrNull { (t, _) -> listOf("STEP UP", "SHOOT AGAIN", "ASK JON", "TAKE ON", "FINISH", "SHOOT IT").any { t.startsWith(it) } }
            if (press(if (containsFuzzy(text, "KEY MOMENT")) shoot ?: trust ?: boxed.firstOrNull() else trust ?: boxed.firstOrNull())) return true
        }
        val start = lines.firstOrNull { (t, b) -> (t == "BASLA" || (containsFuzzy(text, "KEY MOMENT") && b.centerY() > bitmap.height * 0.80f && !isBlockedButtonText(t))) && isGreenButton(bitmap, b) }
        if (start != null) {
            tapUi(bitmap, start.second.exactCenterX(), start.second.exactCenterY())
            return true
        }
        val cont = lines.firstOrNull { it.first == "CONTINUE" && isGreenButton(bitmap, it.second) }
        if (cont != null) {
            tapUi(bitmap, cont.second.exactCenterX(), cont.second.exactCenterY())
            return true
        }
        if (listOf("FINISH MATCH", "NEXT MATCH", "GOAL CELEBRATION", "VAR CHECK").any { containsFuzzy(text, it) }) {
            analyzeMenu(result, bitmap, false, null)
            return true
        }
        return false
    }

    // Geniş, düz yeşil dikdörtgen = ana düğme (CONTINUE, PLAY MATCH vb.)
    private fun findGreenButton(bitmap: Bitmap): android.graphics.Rect? {
        val rgba = Mat(); val hsv = Mat(); val mask = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(60.0, 150.0, 80.0), Scalar(95.0, 255.0, 200.0), mask)
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours) {
                val r = Imgproc.boundingRect(c)
                if (r.width >= bitmap.width * 0.44 && r.x > bitmap.width / 72 && r.x + r.width < bitmap.width - bitmap.width / 72 && isFlat(hsv, r) && r.height >= bitmap.height * 0.04 && r.height <= bitmap.height * 0.09 &&
                    Imgproc.contourArea(c) / (r.width * r.height) >= 0.9
                ) return android.graphics.Rect(r.x, r.y, r.x + r.width, r.y + r.height)
            }
            return null
        } catch (_: Exception) { return null } finally {
            rgba.release(); hsv.release(); mask.release(); hierarchy.release(); contours.forEach { it.release() }
        }
    }

    private fun hasGreenText(bitmap: Bitmap, b: android.graphics.Rect): Boolean {
        for (y in b.top.coerceAtLeast(0) until b.bottom.coerceAtMost(bitmap.height)) for (x in b.left.coerceAtLeast(0) until b.right.coerceAtMost(bitmap.width) step 2) {
            val p = bitmap.getPixel(x, y)
            if (Color.green(p) > 140 && Color.green(p) > Color.red(p) * 1.4) return true
        }
        return false
    }

    // Dugme duz renklidir, cim degildir
    private fun isFlat(hsv: Mat, r: Rect): Boolean {
        val values = ArrayList<Double>()
        for (y in r.y + 8 until r.y + r.height - 8 step 4) for (x in r.x + 8 until r.x + r.width - 8 step 4) hsv.get(y, x)?.let { values.add(it[2]) }
        if (values.isEmpty()) return false
        val median = values.sorted()[values.size / 2]
        return values.count { abs(it - median) <= 6 } >= values.size * 0.75
    }

    private fun tapUi(bitmap: Bitmap, x: Float, y: Float) {
        val now = System.currentTimeMillis()
        if (now - lastMenuTapTime < 900L) return
        val p = mapScreenshotPointToScreen(x, y, bitmap.width, bitmap.height) ?: return
        if (tap(p.x, p.y)) { lastMenuTapTime = now; lastProgressTime = now; resetActionTracking() }
    }

    private var ringTapPending = false
    private var ringOffsetMs = 0L

    private data class Ring(val x: Float, val y: Float, val filled: Float)

    private fun findRing(bitmap: Bitmap): Ring? {
        val rgba = Mat(); val hsv = Mat(); val mask = Mat(); val work = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(0.0, 0.0, 170.0), Scalar(180.0, 75.0, 255.0), mask)
            mask.copyTo(work)
            Imgproc.findContours(work, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            val k = bitmap.width / 720.0
            for (c in contours) {
                val r = Imgproc.boundingRect(c)
                if (r.width < 80 * k || r.width > 210 * k || r.width.toDouble() / r.height !in 0.9..3.8 ||
                    r.y <= bitmap.height * 0.25 || r.y >= bitmap.height * 0.88) continue
                val box = (r.width * r.height).toDouble()
                if (Imgproc.contourArea(c) / box !in 0.70..0.86) continue
                val part = mask.submat(r); val fill = Core.countNonZero(part) / box; part.release()
                if (fill > 0.55) continue
                val cx = r.x + r.width / 2; val cy = r.y + r.height / 2
                var bright = 0
                for (dy in -2..2) for (dx in -2..2) {
                    val p = bitmap.getPixel(cx + dx, cy + dy)
                    if (max(Color.red(p), Color.green(p)) > 150) bright++
                }
                if (bright >= 15) {
                    // ic sari halkanin dis halkaya orani = doluluk
                    var left = r.x + r.width; var right = r.x
                    for (x in r.x until r.x + r.width) {
                        val p = bitmap.getPixel(x, cy)
                        if (Color.red(p) > 150 && Color.green(p) > 130 && Color.blue(p) < Color.green(p) * 0.65) { if (x < left) left = x; if (x > right) right = x }
                    }
                    val filled = if (right > left) (right - left).toFloat() / r.width else 0f
                    return Ring(cx.toFloat(), cy.toFloat(), filled)
                }
            }
            return null
        } catch (_: Exception) { return null } finally {
            rgba.release(); hsv.release(); mask.release(); work.release(); hierarchy.release(); contours.forEach { it.release() }
        }
    }

    // Halka görününce, dolmasını bekleyip dokun
    private fun scheduleRingTap(ring: Ring, x: Float, y: Float, w: Int, h: Int) {
        if (ringTapPending || System.currentTimeMillis() - lastAutoActionTime < 1500L) return
        val p = mapScreenshotPointToScreen(x, y, w, h) ?: return
        // halka yaklasik 650 ms'de dolar; goruntunun yasi dusulur
        val age = System.currentTimeMillis() - frameTime
        val wait = (((1f - ring.filled.coerceIn(0f, 0.9f) / 0.9f) * 650f).toLong() - age + ringOffsetMs).coerceIn(0L, 900L)
        ringTapPending = true
        handler.postDelayed({
            ringTapPending = false
            if (isRunning && tap(p.x, p.y)) { lastAutoActionTime = System.currentTimeMillis(); lastProgressTime = lastAutoActionTime }
        }, wait)
    }

    private fun processPitchFallback(bitmap: Bitmap, visual: VisualAnalysis?, text: String, fastLane: Boolean) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        val effectiveCooldown = if (fastLane) fastShotCooldown else autoActionCooldown
        if (now - lastAutoActionTime < effectiveCooldown) return
        if (fastLane || visual?.likelyGoalRegion != null) {
            actionTriggered = false
            if (fastLane || pitchActionToggle % 2 == 0) processAutoShot(visual, bitmap, text, false, false, fastLane)
            else processDribble(bitmap, text)
            pitchActionToggle++
        }
    }

    private fun isBlockedButtonText(text: String): Boolean {
        if (dynamicBlockedWords.isEmpty()) reloadSettings()
        if (dynamicBlockedWords.any { text.contains(it) }) return true
        return Regex("\\bAD\\b").containsMatchIn(text) || Regex("\\bADS\\b").containsMatchIn(text)
    }

    private fun isCityZoneBounds(bounds: android.graphics.Rect, bitmapHeight: Int) =
        bounds.bottom > bitmapHeight * 0.90f && bounds.height() < bitmapHeight * 0.08f

    private fun isPassComment(text: String) =
        listOf("PASS", "TEAMMATE", "THROUGH BALL", "CROSS TO", "LAY IT OFF", "SQUARE IT").any { containsFuzzy(text, it) }

    private fun hasGreenUpArrowNear(bitmap: Bitmap, bounds: android.graphics.Rect): Boolean {
        if (bitmap.width < 4 || bitmap.height < 4) return false
        val left = (bounds.left - 36).coerceIn(0, bitmap.width - 1); val right = (bounds.right + 120).coerceIn(left + 1, bitmap.width)
        val top = (bounds.top - 16).coerceIn(0, bitmap.height - 1); val bottom = (bounds.bottom + 48).coerceIn(top + 1, bitmap.height)
        var g = 0; var c = 0
        for (y in top until bottom step max(1, (bottom - top) / 14)) for (x in left until right step max(1, (right - left) / 20)) {
            val p = bitmap.getPixel(x, y)
            if (Color.green(p) > 95 && Color.green(p) > Color.red(p) * 1.25 && Color.green(p) > Color.blue(p) * 1.15) g++; c++
        }
        return c > 0 && g.toDouble() / c >= 0.06
    }

    private fun processResult(text: String) {
        val now = System.currentTimeMillis()
        val resultKey = when {
            containsFuzzy(text, "LOST THE BALL") -> "YOU LOST THE BALL"
            containsFuzzy(text, "MISSED IT") -> "YOU MISSED IT"
            containsFuzzy(text, "THIN AIR") -> "YOU KICKED THIN AIR"
            containsFuzzy(text, "SAVED") -> "SAVED"
            containsFuzzy(text, "GOAL") -> "GOAL"
            else -> "UNKNOWN_RESULT"
        }
        if (resultKey != lastHandledResult && containsFuzzy(text, "EARLY")) ringOffsetMs = (ringOffsetMs + 80L).coerceAtMost(320L)
        if (resultKey != lastHandledResult && containsFuzzy(text, "LATE")) ringOffsetMs = (ringOffsetMs - 80L).coerceAtLeast(-320L)
        if (resultKey != lastHandledResult) {
            if (resultKey == "YOU LOST THE BALL") { if (lastDribbleDirection < 0) leftDribbleLosses++ else if (lastDribbleDirection > 0) rightDribbleLosses++ }
            if (resultKey == "SAVED" || resultKey == "YOU MISSED IT") { penaltySideToggle = -penaltySideToggle; nextPreferredDirection = -nextPreferredDirection }
            lastHandledResult = resultKey
        }
        lastHandledResultTime = now; lastProgressTime = now; resetActionTracking()
        lastDribbleDirection = 0; lastDribblePrompt = ""; lastDecision = ""
    }

    private fun buildCardBlocks(allLines: List<Pair<String, android.graphics.Rect>>, bitmapHeight: Int): List<CardBlock> {
        val usable = allLines.filter { (t, b) -> !isBlockedButtonText(t) && !isCityZoneBounds(b, bitmapHeight) && b.centerY() > bitmapHeight * 0.25f }
        val groups = mutableListOf<MutableList<Pair<String, android.graphics.Rect>>>()
        for (item in usable.sortedBy { it.second.centerY() }) {
            val existing = groups.firstOrNull { grp ->
                val ref = grp.last().second
                abs(item.second.centerY() - ref.centerY()) < 130 && abs(item.second.centerX() - ref.centerX()) < 260
            }
            if (existing != null) existing.add(item) else groups.add(mutableListOf(item))
        }
        return groups.mapNotNull { grp ->
            val joined = grp.joinToString(" ") { it.first }.trim()
            if (joined.length < 4 || isBlockedButtonText(joined)) return@mapNotNull null
            val rect = android.graphics.Rect(grp.minOf { it.second.left }, grp.minOf { it.second.top }, grp.maxOf { it.second.right }, grp.maxOf { it.second.bottom })
            var score = 0
            if (containsFuzzy(joined, "COACH TRUST") || containsFuzzy(joined, "TRUST")) score += 115
            if (containsFuzzy(joined, "PLAY ON") || containsFuzzy(joined, "CONTINUE") || containsFuzzy(joined, "NEXT MATCH") || containsFuzzy(joined, "PLAY MATCH")) score += 95
            if (containsFuzzy(joined, "SHOW AGAIN") || containsFuzzy(joined, "DISMISS") || containsFuzzy(joined, "GOT IT")) score += 120
            if (containsFuzzy(joined, "ENERGY") && joined.contains("DOWN")) score -= 35
            if (containsFuzzy(joined, "MORALE") && joined.contains("DOWN")) score -= 20
            if (isPassComment(joined)) score -= 50
            CardBlock(joined, rect, score)
        }
    }

    private fun analyzeMenu(result: Text, bitmap: Bitmap, pitchDetected: Boolean, decision: GameDecision?): Boolean {
        val allText = normalize(result.text)
        if (isMatchResultScreen(allText) || containsFuzzy(allText, "WEEKEND") || containsFuzzy(allText, "FULL TIME")) { menuTapCount = 0; lastTapText = "" }
        val allLines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val norm = normalize(line.text); val b = line.boundingBox ?: return@mapNotNull null
            if (norm.isBlank()) null else Pair(norm, b)
        }
        val cardBlocks = buildCardBlocks(allLines, bitmap.height)
        val candidates = mutableListOf<Triple<String, android.graphics.Rect, Int>>()
        for ((normalized, bounds) in allLines) {
            if (isBlockedButtonText(normalized) || isCityZoneBounds(bounds, bitmap.height)) continue
            val allowed = allowedButton(normalized, allText)
            if (allowed != null) {
                val baseScore = when (allowed) {
                    "TUTORIAL_DISMISS" -> 125; "ACCEPT THE GOAL" -> 112; "PLAY ON" -> 108; "GET THE FIRST TOUCH" -> 105
                    "GRAB THE BALL AND TAKE THE SHOT", "STEP UP TO THE BALL", "GO FOR THE HEADER", "HIT THE BACK OF THE NET", "CONTROL IT" -> 102
                    "COACH_TRUST_CARD", "BE PATIENT HOLD YOUR POSITION", "KEEP IT SIMPLE SEE IT OUT", "LEAVE IT TO CRISTIAN", "STEP UP", "TAKE ON THE DEFENDER" -> 100
                    "RUN WITH IT", "FINISH IT" -> 95; "ASK JON FOR THE BALL", "SHOOT AGAIN" -> 90; "I M OUT" -> 88
                    "END THE DAY", "NEXT DAY" -> 86; "NEXT MATCH", "PLAY MATCH", "START MATCH" -> 84; "TEAM_ARROW_CARD" -> 78; "CONTINUE" -> 78; else -> 55
                }
                candidates.add(Triple(allowed, bounds, baseScore))
            } else if (!pitchDetected && decision == null && !isPassComment(normalized) &&
                (normalized.contains("TEAM") || normalized.contains("MOMENT") || normalized.contains("DECISION")) && hasGreenUpArrowNear(bitmap, bounds)
            ) candidates.add(Triple("TEAM_ARROW_CARD", bounds, 78))
        }
        if (!pitchDetected && decision == null) for (block in cardBlocks) if (block.score >= 95) candidates.add(Triple("SMART_CARD", block.bounds, block.score))
        val now = System.currentTimeMillis(); val watchdogUnlock = now - lastProgressTime > 3200L
        if (candidates.isEmpty()) return false // tanımadığı yere basma
        if (!watchdogUnlock && (now - lastMenuTapTime < menuTapCooldown || menuTapCount >= maximumMenuTaps)) return true
        val nonGreenAllowed = setOf(
            "TUTORIAL_DISMISS", "COACH_TRUST_CARD", "SMART_CARD", "PLAY MATCH", "START MATCH", "TEAM_ARROW_CARD",
            "ACCEPT THE GOAL", "END THE DAY", "NEXT DAY", "ASK JON FOR THE BALL", "SHOOT AGAIN",
            "HOLD HIS FOOT STRETCH IT", "GET THE REFEREE TO STOP PLAY", "MATCH DAY TOMORROW I LL STAY IN",
            "WELL COOK TOGETHER AT HOME", "COME TO THE MATCH WE LL MEET AFTER", "BE PATIENT HOLD YOUR POSITION",
            "KEEP IT SIMPLE SEE IT OUT", "LEAVE IT TO CRISTIAN", "STEP UP", "TAKE ON THE DEFENDER", "CONTINUE", "NEXT MATCH"
        )
        for ((buttonText, bounds, _) in candidates.sortedByDescending { it.third }) {
            if (!nonGreenAllowed.contains(buttonText) && !isGreenButton(bitmap, bounds)) continue
            if (!watchdogUnlock && buttonText == lastTapText && now - lastTapTime < 900L) continue
            val point = mapScreenshotPointToScreen(bounds.centerX().toFloat(), bounds.centerY().toFloat(), bitmap.width, bitmap.height) ?: continue
            if (tap(point.x, point.y)) {
                lastMenuTapTime = now; lastTapTime = now; lastProgressTime = now; lastTapText = buttonText; menuTapCount++; resetActionTracking()
                if (buttonText == "PLAY MATCH" || buttonText == "NEXT MATCH") lastHandledResult = ""
                status = "Tıklandı: $buttonText"
            }
            return true
        }
        return false
    }

    private fun allowedButton(button: String, allText: String): String? {
        if (isBlockedButtonText(button)) return null
        val matchResult = isMatchResultScreen(allText)
        val tutorial = listOf("TUTORIAL", "HOW TO PLAY", "NEW SITUATION", "TIP", "SWIPE").any { containsFuzzy(allText, it) }
        val dayEnd = isDayEndScreen(allText)
        return when {
            tutorial && listOf("DON T SHOW", "DO NOT SHOW", "DONT SHOW", "NEVER SHOW", "GOT IT", "DISMISS", "CLOSE").any { containsFuzzy(button, it) } -> "TUTORIAL_DISMISS"
            containsFuzzy(button, "ACCEPT THE GOAL") || containsFuzzy(button, "ACCEPT GOAL") -> "ACCEPT THE GOAL"
            button == "PLAY ON" || (containsFuzzy(allText, "ONE MORE CHANCE") && containsFuzzy(button, "PLAY ON")) -> "PLAY ON"
            containsFuzzy(button, "GET THE FIRST TOUCH") -> "GET THE FIRST TOUCH"
            containsFuzzy(button, "GRAB THE BALL") || (containsFuzzy(button, "TAKE THE SHOT") && containsFuzzy(allText, "KEY MOMENT")) -> "GRAB THE BALL AND TAKE THE SHOT"
            containsFuzzy(button, "STEP UP TO THE BALL") -> "STEP UP TO THE BALL"
            containsFuzzy(button, "GO FOR THE HEADER") -> "GO FOR THE HEADER"
            containsFuzzy(button, "HIT THE BACK OF THE NET") -> "HIT THE BACK OF THE NET"
            button == "CONTROL IT" && containsFuzzy(allText, "KEY MOMENT") -> "CONTROL IT"
            containsFuzzy(button, "BE PATIENT") || containsFuzzy(button, "HOLD YOUR POSITION") -> "BE PATIENT HOLD YOUR POSITION"
            containsFuzzy(button, "DO WHAT THE COACH") || containsFuzzy(button, "WAIT OUTSIDE") || containsFuzzy(button, "WALK PAST") || containsFuzzy(button, "WARMING UP") -> "COACH_TRUST_CARD"
            containsFuzzy(button, "KEEP IT SIMPLE") -> "KEEP IT SIMPLE SEE IT OUT"
            containsFuzzy(button, "LEAVE IT TO") && containsFuzzy(allText, "KEY MOMENT") -> "LEAVE IT TO CRISTIAN"
            button == "STEP UP" && containsFuzzy(allText, "KEY MOMENT") -> "STEP UP"
            containsFuzzy(button, "TAKE ON THE DEFENDER") -> "TAKE ON THE DEFENDER"
            containsFuzzy(button, "RUN WITH IT") && containsFuzzy(allText, "KEY MOMENT") -> "RUN WITH IT"
            button == "FINISH IT" && containsFuzzy(allText, "KEY MOMENT") -> "FINISH IT"
            containsFuzzy(button, "ASK JON") -> "ASK JON FOR THE BALL"
            button == "SHOOT AGAIN" -> "SHOOT AGAIN"
            containsFuzzy(button, "HOLD HIS FOOT") -> "HOLD HIS FOOT STRETCH IT"
            containsFuzzy(button, "I M OUT") -> "I M OUT"
            containsFuzzy(button, "MATCH DAY TOMORROW") -> "MATCH DAY TOMORROW I LL STAY IN"
            containsFuzzy(button, "COOK TOGETHER") -> "WELL COOK TOGETHER AT HOME"
            containsFuzzy(button, "COME TO THE MATCH") -> "COME TO THE MATCH WE LL MEET AFTER"
            containsFuzzy(button, "END THE DAY") && dayEnd -> "END THE DAY"
            containsFuzzy(button, "NEXT DAY") -> "NEXT DAY"
            (containsFuzzy(button, "PLAY MATCH") || containsFuzzy(button, "START MATCH")) && !matchResult -> if (containsFuzzy(button, "PLAY MATCH")) "PLAY MATCH" else "START MATCH"
            containsFuzzy(button, "CONTINUE MATCH") || containsFuzzy(button, "RESUME MATCH") || button == "RESUME" -> button
            containsFuzzy(button, "CONTINUE") -> "CONTINUE"
            else -> null
        }
    }

    private fun isMatchResultScreen(text: String) =
        listOf("FULL TIME", "MATCH RESULT", "MATCH OVER", "MATCH COMPLETE", "END OF MATCH", "FINAL SCORE", "VICTORY", "DEFEAT", "YOU WON", "YOU WIN", "YOU LOSE", "YOU LOST", "DRAW").any { containsFuzzy(text, it) }

    private fun isDayEndScreen(text: String) =
        listOf("DAY COMPLETE", "END OF DAY", "DAILY SUMMARY", "DAY SUMMARY", "WEEK", "NIGHT").any { containsFuzzy(text, it) } || Regex("\\b23[:.]\\d{2}\\b").containsMatchIn(text)

    private fun isGreenButton(bitmap: Bitmap, bounds: android.graphics.Rect): Boolean {
        if (bitmap.width < 2 || bitmap.height < 2) return false
        val cx = (bounds.left + bounds.right) / 2; val cy = (bounds.top + bounds.bottom) / 2
        val hw = max(40, bounds.width() * 2); val hh = max(22, bounds.height() * 2)
        val left = (cx - hw).coerceIn(0, bitmap.width - 1); val right = (cx + hw).coerceIn(left + 1, bitmap.width)
        val top = (cy - hh).coerceIn(0, bitmap.height - 1); val bottom = (cy + hh).coerceIn(top + 1, bitmap.height)
        var g = 0; var c = 0
        for (y in top until bottom step max(1, (bottom - top) / 16)) for (x in left until right step max(1, (right - left) / 24)) {
            val p = bitmap.getPixel(x, y)
            if (Color.green(p) > 55 && Color.green(p) > Color.red(p) * 1.12 && Color.green(p) > Color.blue(p) * 1.08) g++; c++
        }
        return c > 0 && g.toDouble() / c >= 0.08
    }

    private fun analyzeGameDecision(text: String): GameDecision? = when {
        listOf("MISSED IT", "THIN AIR", "LOST THE BALL", "SAVED").any { containsFuzzy(text, it) } -> GameDecision(PositionType.RESULT, "Pozisyon sonucu", "Sonuç")
        containsFuzzy(text, "SWIPE TO GOAL") -> GameDecision(PositionType.NORMAL_SHOT, "Şut", "Şut")
        listOf("CHIP", "LOB", "KEEPER IS OUT").any { containsFuzzy(text, it) } -> GameDecision(PositionType.CHIP_SHOT, "Aşırtma", "Aşırtma")
        listOf("BICYCLE", "OVERHEAD", "VOLLEY", "CROSS INCOMING", "HEADER").any { containsFuzzy(text, it) } -> GameDecision(PositionType.BICYCLE_KICK, "Rövaşata / Kafa", "Rövaşata")
        listOf("PENALTY", "SHOOTOUT").any { containsFuzzy(text, it) } -> GameDecision(PositionType.PENALTY, "Penaltı", "Penaltı")
        listOf("FREE KICK", "OVER THE WALL", "BEND IT", "STEP UP TO THE BALL", "GRAB THE BALL").any { containsFuzzy(text, it) } -> GameDecision(PositionType.FREE_KICK, "Frikik", "Frikik")
        listOf("SLALOM", "DRIBBLE", "SWIPE SIDEWAYS", "HOLD AND DRAG", "BEAT YOUR MAN", "BEAT THE DEFENDER", "TAKE ON", "WEAVE", "NUTMEG", "STEP OVER", "FEINT", "SOLO RUN", "YOUR TURN").any { containsFuzzy(text, it) } -> GameDecision(PositionType.DRIBBLE, "Çalım", "Çalım")
        listOf("TAP THE RING", "SWIPE TO GOAL", "TEAMMATE PASS", "SWIPE AT GOAL", "TAKE THE PASS", "PASS TO YOUR").any { containsFuzzy(text, it) } -> GameDecision(PositionType.PASS, "Pas/Şut", "Pas/Şut")
        listOf("CONTROL IT", "CONTROL THE BALL").any { containsFuzzy(text, it) } -> GameDecision(PositionType.CONTROL, "Kontrol", "Kontrol")
        listOf("TIMING", "TIME IT", "TAP NOW").any { containsFuzzy(text, it) } -> GameDecision(PositionType.TIMING, "Zamanlama", "Zamanlama")
        containsFuzzy(text, "RUN WITH IT") -> GameDecision(PositionType.RUN, "İlerle", "İlerle")
        containsFuzzy(text, "FIRST TIME") -> GameDecision(PositionType.FIRST_TIME_SHOT, "İlk şut", "İlk şut")
        listOf("SWIPE TOWARDS GOAL", "SWIPE TOWARD", "TAP WHERE YOU WANT", "TAKE THE SHOT", "BACK OF THE NET", "ONE ON ONE", "SWIPE TO GOAL").any { containsFuzzy(text, it) } -> GameDecision(PositionType.NORMAL_SHOT, "Şut", "Şut")
        else -> null
    }

    private fun analyzeKeeperProfile(text: String) = KeeperProfile(
        lowShotsWeak = listOf("LOW SHOTS", "GROUND SHOTS", "STRUGGLES WITH LOW").any { containsFuzzy(text, it) },
        highShotsWeak = listOf("HIGH SHOTS", "STRUGGLES WITH HIGH", "WEAK AGAINST HIGH").any { containsFuzzy(text, it) },
        aerialStrong = listOf("TAKES EVERYTHING", "GOOD IN THE AIR", "STRONG IN THE AIR", "DOMINATES").any { containsFuzzy(text, it) },
        aerialWeak = listOf("WEAK IN THE AIR", "STRUGGLES WITH CROSSES", "POOR IN THE AIR").any { containsFuzzy(text, it) }
    )

    private fun canTapGoal(text: String) = containsFuzzy(text, "TAP WHERE YOU WANT") || containsFuzzy(text, "TAP THE SPOT")

    private fun processPenaltyShot(visual: VisualAnalysis?, bitmap: Bitmap, tapGoal: Boolean) {
        if (!isRunning || actionTriggered) return
        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return
        val goal = visual?.likelyGoalRegion
        val side = if (visual != null && goal != null && visual.likelyKeeperRegion != null) {
            val gc = goal.x + goal.width / 2.0
            if (visual.likelyKeeperRegion.x + visual.likelyKeeperRegion.width / 2.0 < gc) 1 else -1
        } else penaltySideToggle
        penaltySideToggle = -side
        val tx = if (goal != null) goal.x + goal.width * (if (side > 0) 0.82f else 0.18f) else bitmap.width * (if (side > 0) 0.74f else 0.26f)
        val ty = if (goal != null) (goal.y + goal.height * 0.30f) else bitmap.height * 0.38f
        val end = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        val start = mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.75f, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; lastAutoActionTime = now; lastProgressTime = now; passToShotFastLane = false
        if (!(if (tapGoal) tap(end.x, end.y) else swipe(start.x, start.y, end.x, end.y, 260L))) actionTriggered = false
    }

    private fun processPassOrRing(bitmap: Bitmap, visual: VisualAnalysis?, text: String) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        if (containsFuzzy(text, "SWIPE TO GOAL") || containsFuzzy(text, "SWIPE AT GOAL")) {
            passToShotFastLane = true; actionTriggered = false; processAutoShot(visual, bitmap, text, false, false, true); return
        }
        if (actionTriggered && now - lastPassOrControlTime < 550L) return
        val target = findGreenRingPoint(bitmap) ?: Pair(bitmap.width * 0.56f, bitmap.height * 0.44f)
        val p = mapScreenshotPointToScreen(target.first, target.second, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; passToShotFastLane = true; lastPassOrControlTime = now; lastProgressTime = now
        if (!tap(p.x, p.y)) actionTriggered = false
        else handler.postDelayed({ if (isRunning) actionTriggered = false }, 220L)
    }

    private fun findGreenRingPoint(bitmap: Bitmap): Pair<Float, Float>? {
        val rgba = Mat(); val hsv = Mat(); val mask = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(45.0, 70.0, 175.0), Scalar(80.0, 220.0, 255.0), mask)
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val r = contours.map { Imgproc.boundingRect(it) }.filter {
                it.width >= bitmap.width * 0.07 && it.width.toDouble() / it.height in 2.0..6.0 && it.y > bitmap.height * 0.3 && it.y < bitmap.height * 0.8
            }.maxByOrNull { it.width } ?: return null
            return Pair(r.x + r.width / 2f, r.y + r.height / 2f)
        } catch (_: Exception) { return null } finally {
            rgba.release(); hsv.release(); mask.release(); hierarchy.release(); contours.forEach { it.release() }
        }
    }

    private fun processChipShot(visual: VisualAnalysis?, bitmap: Bitmap) {
        if (!isRunning || actionTriggered) return
        val now = System.currentTimeMillis(); if (now - lastAutoActionTime < autoActionCooldown) return
        val goal = visual?.likelyGoalRegion
        val start = mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.72f, bitmap.width, bitmap.height) ?: return
        val end = (if (goal != null) mapScreenshotPointToScreen(goal.x + goal.width * 0.50f, goal.y + goal.height * 0.18f, bitmap.width, bitmap.height)
        else mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.38f, bitmap.width, bitmap.height)) ?: return
        actionTriggered = true; lastAutoActionTime = now; lastProgressTime = now; passToShotFastLane = false
        if (!swipe(start.x, start.y, end.x, end.y, 620L)) actionTriggered = false
    }

    private fun processBicycleKick(visual: VisualAnalysis?, bitmap: Bitmap, isTiming: Boolean) {
        if (!isRunning || actionTriggered) return
        aerialFrames++; if (aerialFrames < requiredAerialFrames) return
        val now = System.currentTimeMillis(); val baseWait = if (isTiming) 1500L else 1750L
        if (now - lastAutoActionTime < baseWait + aerialExtraDelayMs) return
        val goal = visual?.likelyGoalRegion; val keeper = visual?.likelyKeeperRegion
        val tx = if (goal != null) {
            val gc = goal.x + goal.width / 2.0
            val farRight = if (keeper != null) (keeper.x + keeper.width / 2.0) < gc else (penaltySideToggle > 0)
            goal.x + goal.width * (if (farRight) 0.82f else 0.18f)
        } else visual?.shotTargetX ?: (bitmap.width * (if (penaltySideToggle > 0) 0.74f else 0.26f))
        val ty = goal?.let { it.y + it.height * 0.26f } ?: visual?.shotTargetY ?: (bitmap.height * 0.40f)
        val p = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; lastAutoActionTime = now; lastProgressTime = now; passToShotFastLane = false
        if (!tap(p.x, p.y)) actionTriggered = false
        else handler.postDelayed({ if (isRunning) actionTriggered = false }, 550L)
    }

    private fun processAutoShot(visual: VisualAnalysis?, bitmap: Bitmap, text: String, isFreeKick: Boolean, isWindy: Boolean, fastLane: Boolean) {
        instructionMisses = 0; if (!isRunning) return
        val goal = visual?.likelyGoalRegion; val profile = analyzeKeeperProfile(text); val tight = visual?.isTightAngle == true
        var tx = if (goal != null) {
            val keeper = visual?.likelyKeeperRegion; val gc = goal.x + goal.width / 2.0
            if (tight) {
                val farSideRight = if (keeper != null) (keeper.x + keeper.width / 2.0) < gc else (gc < bitmap.width * 0.50)
                goal.x + goal.width * (if (farSideRight) 0.82f else 0.18f)
            } else if (isFreeKick) {
                val right = keeper == null || keeper.x + keeper.width / 2.0 < gc
                goal.x + goal.width * (if (right) 0.88f else 0.12f)
            } else visual?.shotTargetX ?: (goal.x + goal.width * 0.76f)
        } else bitmap.width * (if (penaltySideToggle > 0) 0.74f else 0.26f)
        if (isWindy) {
            val minX = goal?.let { it.x + it.width * 0.20f } ?: (bitmap.width * 0.22f)
            val maxX = goal?.let { it.x + it.width * 0.80f } ?: (bitmap.width * 0.78f)
            val shift = goal?.let { it.width * 0.10f } ?: (bitmap.width * 0.06f)
            tx = (tx - shift).coerceIn(minX, maxX)
        }
        val ty = if (goal != null) when {
            containsFuzzy(text, "ONE ON ONE") -> goal.y + goal.height * 0.80f
            tight -> goal.y + goal.height * 0.26f; profile.lowShotsWeak || profile.aerialStrong -> goal.y + goal.height * 0.74f
            profile.highShotsWeak || profile.aerialWeak -> goal.y + goal.height * 0.26f; isFreeKick -> goal.y + goal.height * 0.28f
            else -> visual?.shotTargetY ?: (goal.y + goal.height * 0.45f)
        } else bitmap.height * (if (isFreeKick) 0.35f else 0.42f)
        val ox = previousTargetX; val oy = previousTargetY
        stableShotFrames = if (ox != null && oy != null && abs(tx - ox) + abs(ty - oy) <= targetStabilityLimit) stableShotFrames + 1 else 1
        previousTargetX = tx; previousTargetY = ty
        if (actionTriggered || (!fastLane && stableShotFrames < requiredStableFrames)) return
        val now = System.currentTimeMillis(); val cooldown = if (fastLane) fastShotCooldown else autoActionCooldown
        if (now - lastAutoActionTime < cooldown) return
        val end = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        val startX = if (tight && goal != null) bitmap.width * (if (goal.x + goal.width / 2.0 < bitmap.width * 0.50) 0.38f else 0.62f) else bitmap.width * 0.50f
        val ball = findBall(bitmap)
        val start = mapScreenshotPointToScreen(ball?.first ?: startX, ball?.second ?: (bitmap.height * 0.82f), bitmap.width, bitmap.height) ?: return
        val duration = when { fastLane -> 190L; tight -> 300L; else -> 240L }
        actionTriggered = true; lastAutoActionTime = now; lastProgressTime = now; passToShotFastLane = false
        if (!(if (canTapGoal(text)) tap(end.x, end.y) else swipe(start.x, start.y, end.x, end.y, duration))) actionTriggered = false
        else handler.postDelayed({ actionTriggered = false }, 1100L)
    }

    private fun processDribble(bitmap: Bitmap, text: String) {
        if (!isRunning) return
        dribbleUntil = System.currentTimeMillis() + 10000L
        val dir = when {
            containsFuzzy(text, "LEFT") && !containsFuzzy(text, "RIGHT") -> -1
            containsFuzzy(text, "RIGHT") && !containsFuzzy(text, "LEFT") -> 1
            else -> opponentSide(bitmap)?.let { -it } ?: return // rakip yaklasmadan dokunma
        }
        quickSwipe(bitmap, dir)
    }

    private fun continueDribble(bitmap: Bitmap, visual: VisualAnalysis?) {
        val side = opponentSide(bitmap)
        if (side != null) { quickSwipe(bitmap, -side); return }
        // yalniz kaleci kaldi: uzak alt koseye sut
        val goal = visual?.likelyGoalRegion ?: return
        if (goal.width < bitmap.width * 0.55) return
        dribbleUntil = 0L; actionTriggered = false
        processAutoShot(visual, bitmap, "ONE ON ONE", false, false, true)
    }

    // Basili tutmadan hizli saga/sola kaydirma
    private fun quickSwipe(bitmap: Bitmap, dir: Int) {
        val now = System.currentTimeMillis(); if (now - lastDribbleTime < 900L) return
        val cx = bitmap.width * 0.5f; val cy = bitmap.height * 0.75f
        val from = mapScreenshotPointToScreen(cx, cy, bitmap.width, bitmap.height) ?: return
        val to = mapScreenshotPointToScreen(cx + dir * bitmap.width * 0.30f, cy, bitmap.width, bitmap.height) ?: return
        if (swipe(from.x, from.y, to.x, to.y, 130L)) {
            lastDribbleTime = now; lastProgressTime = now; lastDribbleDirection = dir
            dribbleUntil = now + 6000L
        }
    }

    // Yakindaki rakip oyuncumuzun solunda (-1) mi sagunda (1) mi
    private fun opponentSide(bitmap: Bitmap): Int? {
        val rgba = Mat(); val hsv = Mat(); val mask = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(13.0, 13.0))
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(35.0, 90.0, 20.0), Scalar(90.0, 255.0, 255.0), mask)
            Core.bitwise_not(mask, mask)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, kernel)
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val people = contours.map { Imgproc.boundingRect(it) }.filter {
                it.height > bitmap.height * 0.07 && it.height < bitmap.height * 0.35 && it.width < bitmap.width * 0.45 &&
                    it.y + it.height > bitmap.height * 0.50 && it.y + it.height < bitmap.height * 0.92
            }
            val own = people.filter { abs(it.x + it.width / 2 - bitmap.width * 0.55) < bitmap.width * 0.25 }
                .maxByOrNull { it.y + it.height } ?: return null
            val near = people.filter { it != own && abs((it.y + it.height) - (own.y + own.height)) < bitmap.height * 0.16 }
                .minByOrNull { abs(it.x - own.x) } ?: return null
            return if (near.x + near.width / 2 < own.x + own.width / 2) -1 else 1
        } catch (_: Exception) { return null } finally {
            rgba.release(); hsv.release(); mask.release(); hierarchy.release(); kernel.release(); contours.forEach { it.release() }
        }
    }

    // Top: ekranin altinda cimin ustundeki yuvarlak beyaz nesne
    private fun findBall(bitmap: Bitmap): Pair<Float, Float>? {
        val rgba = Mat(); val hsv = Mat(); val mask = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, org.opencv.core.Size(9.0, 9.0))
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(0.0, 0.0, 150.0), Scalar(180.0, 90.0, 255.0), mask)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val balls = contours.mapNotNull { c ->
                val r = Imgproc.boundingRect(c)
                if (r.width !in 20..60 || r.height !in 20..60 || r.width.toDouble() / r.height !in 0.75..1.3 ||
                    r.y < bitmap.height * 0.60 || r.y > bitmap.height * 0.90 || Imgproc.contourArea(c) / (r.width * r.height) < 0.55
                ) return@mapNotNull null
                var dark = 0
                for (y in r.y until r.y + r.height step 2) for (x in r.x until r.x + r.width step 2) {
                    val p = bitmap.getPixel(x, y)
                    if (maxOf(Color.red(p), Color.green(p), Color.blue(p)) < 110) dark++
                }
                if (dark * 25 > r.width * r.height / 4) r else null
            }
            val ball = balls.maxByOrNull { it.y } ?: return null
            return Pair(ball.x + ball.width / 2f, ball.y + ball.height / 2f)
        } catch (_: Exception) { return null } finally {
            rgba.release(); hsv.release(); mask.release(); hierarchy.release(); kernel.release(); contours.forEach { it.release() }
        }
    }

    // Botun kendi dugmelerine ve altin/reklam alanina dokunma
    private fun isOffLimits(x: Float, y: Float): Boolean {
        floatingView?.let { v ->
            val at = IntArray(2); v.getLocationOnScreen(at)
            if (x >= at[0] && x <= at[0] + v.width && y >= at[1] && y <= at[1] + v.height) return true
        }
        val size = Point()
        @Suppress("DEPRECATION") (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(size)
        val k = if (size.x > 720) 720f / size.x else 1f
        return forbidden.any { it.contains((x * k).toInt(), (y * k).toInt()) }
    }

    private fun chooseDribbleDirection(bitmap: Bitmap): Int {
        val w = bitmap.width; val h = bitmap.height; if (w < 100 || h < 100) return 0
        var lg = 0; var rg = 0; var lc = 0; var rc = 0
        for (y in (h * 0.48f).toInt() until (h * 0.82f).toInt() step 8) {
            for (x in (w * 0.12f).toInt() until (w * 0.43f).toInt() step 8) {
                val p = bitmap.getPixel(x, y); if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) lg++; lc++
            }
            for (x in (w * 0.57f).toInt() until (w * 0.88f).toInt() step 8) {
                val p = bitmap.getPixel(x, y); if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) rg++; rc++
            }
        }
        if (lc == 0 || rc == 0) return 0
        val ls = (lg.toDouble() / lc) - leftDribbleLosses * 0.08; val rs = (rg.toDouble() / rc) - rightDribbleLosses * 0.08
        if (abs(ls - rs) < 0.025) return if (lastDribbleDirection != 0) -lastDribbleDirection else nextPreferredDirection
        return if (rs > ls) 1 else -1
    }

    private fun registerInstructionMiss() { instructionMisses++; if (instructionMisses >= 3) resetActionTracking() }
    private fun resetActionTracking() { stableShotFrames = 0; aerialFrames = 0; previousTargetX = null; previousTargetY = null; actionTriggered = false; passToShotFastLane = false; instructionMisses = 0 }

    private fun analyzeVisualFrame(bitmap: Bitmap): VisualAnalysis? {
        val rgba = Mat(); val hsv = Mat(); val greenMask = Mat(); val whiteMask = Mat(); val upperWhiteMask = Mat()
        val personMask = Mat(); val notGreenMask = Mat(); val notWhiteMask = Mat(); val hierarchy = Mat(); val keeperHierarchy = Mat()
        val contours = ArrayList<MatOfPoint>(); val keeperContours = ArrayList<MatOfPoint>(); var goalRegion: Mat? = null
        try {
            Utils.bitmapToMat(bitmap, rgba); Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(30.0, 35.0, 35.0), Scalar(100.0, 255.0, 255.0), greenMask)
            val total = greenMask.rows() * greenMask.cols(); val greenRatio = if (total > 0) Core.countNonZero(greenMask).toDouble() / total else 0.0
            Core.inRange(hsv, Scalar(0.0, 0.0, 170.0), Scalar(180.0, 75.0, 255.0), whiteMask)
            val upper = whiteMask.submat(0, (whiteMask.rows() * 0.78).toInt().coerceAtLeast(1), 0, whiteMask.cols())
            upper.copyTo(upperWhiteMask); upper.release()
            Imgproc.findContours(upperWhiteMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val candidates = contours.mapNotNull { c -> if (Imgproc.contourArea(c) < 25.0) null else Imgproc.boundingRect(c).takeIf { it.width >= 3 && it.height >= 3 } }
            val goalCandidates = candidates.filter { r ->
                val ratio = r.width.toDouble() / r.height
                r.width >= bitmap.width * 0.08 && r.height >= bitmap.height * 0.015 && ratio in 1.2..7.5 && r.x + r.width / 2 in (bitmap.width * 0.12).toInt()..(bitmap.width * 0.88).toInt()
            }
            val goal = findGoalFrame(whiteMask) ?: goalCandidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
            var keeper: Rect? = null; var tx: Float? = null; var ty: Float? = null; var kc = 0; var isTightAngle = false
            if (goal != null) {
                val aspect = goal.width.toDouble() / max(1, goal.height); val centerOffset = abs((goal.x + goal.width / 2.0) - bitmap.width / 2.0) / bitmap.width
                isTightAngle = aspect < 2.2 || centerOffset > 0.14
                Core.inRange(hsv, Scalar(0.0, 45.0, 35.0), Scalar(180.0, 255.0, 245.0), personMask)
                Core.bitwise_not(greenMask, notGreenMask); Core.bitwise_and(personMask, notGreenMask, personMask)
                Core.bitwise_not(whiteMask, notWhiteMask); Core.bitwise_and(personMask, notWhiteMask, personMask)
                val safeRect = Rect(goal.x.coerceIn(0, bitmap.width - 1), goal.y.coerceIn(0, bitmap.height - 1), goal.width.coerceAtMost(bitmap.width - goal.x.coerceIn(0, bitmap.width - 1)), goal.height.coerceAtMost(bitmap.height - goal.y.coerceIn(0, bitmap.height - 1)))
                goalRegion = personMask.submat(safeRect)
                Imgproc.findContours(goalRegion, keeperContours, keeperHierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                val possible = keeperContours.mapNotNull { c ->
                    if (Imgproc.contourArea(c) < 15.0) return@mapNotNull null; val r = Imgproc.boundingRect(c)
                    if (r.height < goal.height * 0.12 || r.width.toDouble() / r.height !in 0.20..1.50) null else Rect(r.x + safeRect.x, r.y + safeRect.y, r.width, r.height)
                }
                kc = possible.size; keeper = possible.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val gc = goal.x + goal.width / 2.0
                tx = if (keeper != null) (goal.x + goal.width * (if (keeper.x + keeper.width / 2.0 < gc) 0.78 else 0.22)).toFloat() else (goal.x + goal.width * 0.74).toFloat()
                ty = (goal.y + goal.height * 0.44).toFloat()
            }
            return VisualAnalysis(greenRatio, candidates.size, goalCandidates.size, kc, goal, keeper, tx, ty, isTightAngle, bitmap.width, bitmap.height)
        } catch (_: Exception) { return null } finally {
            goalRegion?.release(); rgba.release(); hsv.release(); greenMask.release(); whiteMask.release(); upperWhiteMask.release()
            personMask.release(); notGreenMask.release(); notWhiteMask.release(); hierarchy.release(); keeperHierarchy.release()
            contours.forEach { it.release() }; keeperContours.forEach { it.release() }
        }
    }

    // Kale = iki dik direk ve aralarinda beyaz ust direk
    private fun findGoalFrame(white: Mat): Rect? {
        val w = white.cols(); val h = white.rows()
        val vertical = Mat(); val band = Mat(); val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        val tall = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(1.0, 45.0 * w / 720))
        val thick = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(1.0, 7.0))
        try {
            Imgproc.morphologyEx(white, vertical, Imgproc.MORPH_OPEN, tall)
            Imgproc.dilate(white, band, thick)
            Imgproc.findContours(vertical, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            val posts = contours.map { Imgproc.boundingRect(it) }.filter {
                it.width <= w / 30 && it.height >= w * 55 / 720 && it.height <= h * 0.22 && it.y > h * 0.25 && it.y < h * 0.62
            }
            var best: Rect? = null
            for (a in posts) for (b in posts) {
                val x1 = a.x + a.width / 2; val x2 = b.x + b.width / 2; val gw = x2 - x1
                val gh = (a.height + b.height) / 2
                if (gw < w * 0.2 || gw > w * 0.95 || abs(a.y - b.y) > gw * 0.15 || abs(a.height - b.height) > 0.4 * max(a.height, b.height) || gw.toDouble() / gh !in 1.5..5.0) continue
                var covered = 0
                for (x in x1 until x2) {
                    val y = a.y + (b.y - a.y) * (x - x1) / gw
                    if ((-2..8).any { d -> (band.get(y + d, x)?.get(0) ?: 0.0) > 0 }) covered++
                }
                if (covered > gw * 0.9 && gw * gh > (best?.let { it.width * it.height } ?: 0)) best = Rect(x1, minOf(a.y, b.y), gw, gh)
            }
            return best
        } finally {
            vertical.release(); band.release(); hierarchy.release(); tall.release(); thick.release(); contours.forEach { it.release() }
        }
    }

    private fun mapScreenshotPointToScreen(x: Float, y: Float, w: Int, h: Int): ScreenPoint? {
        if (w <= 0 || h <= 0 || x < 0f || y < 0f || x >= w || y >= h) return null
        return try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager; val size = Point()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(size)
            if (size.x <= 0 || size.y <= 0) return null
            val mx = x * size.x.toFloat() / w; val my = y * size.y.toFloat() / h
            if (mx < 0f || my < 0f || mx >= size.x || my >= size.y) null else ScreenPoint(mx, my, size.x, size.y)
        } catch (_: Exception) { null }
    }

    private fun showDecision(decision: GameDecision, visual: VisualAnalysis?) {
        if (lastDecision != decision.type.name) {
            Log.d("GolBot", "KARAR: ${decision.instruction} | Kale=${visual?.goalCandidates ?: 0} | Kaleci=${visual?.keeperCandidates ?: 0}")
            lastDecision = decision.type.name
        }
    }

    private fun normalize(value: String): String {
        var t = value.uppercase().replace('İ', 'I').replace('Ş', 'S').replace('Ğ', 'G').replace('Ü', 'U').replace('Ö', 'O').replace('Ç', 'C')
            .replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        t = " $t "
        for ((tr, en) in turkish) t = t.replace(" $tr ", " $en ")
        return t.trim()
    }
    private val turkish = listOf(
        "MACA DEVAM ET" to "CONTINUE", "BOYLE KABUL ET" to "CONTINUE", "SAG OL" to "CONTINUE", "DEVAM" to "CONTINUE",
        "MACI BITIR" to "FINISH MATCH", "MACA CIK" to "PLAY MATCH", "SEHRE IN" to "CITY", "15 ALTIN" to "15 GOLD",
        "VAR A GOTUR" to "GO TO VAR", "TEKRAR OYNA" to "REPLAY", "IKIYE KATLA" to "DOUBLE IT",
        "KALEYE DOGRU KAYDIR" to "SWIPE TOWARD", "KALEYE KAYDIR" to "SWIPE TOWARD", "VURACAGIN YERE DOKUN" to "TAP WHERE YOU WANT",
        "GOLU KABUL ET" to "CONTINUE", "BIR SANS DAHA" to "ONE MORE CHANCE", "VAR A GIDILSIN MI" to "OFFSIDE CHECK",
        "KALECI CIKTI" to "KEEPER IS OUT", "YAVASCA KAYDIR" to "CHIP", "KRITIK AN" to "KEY MOMENT", "KARAR" to "DECISION", "HOCA GUVENI" to "COACH TRUST",
        "TOPU KAPTIRDIN" to "LOST THE BALL", "ERKEN" to "EARLY", "GEC" to "LATE"
    )
    // Kelimelerin tamamı, sırayla ve yan yana geçmeli (küçük OCR hatasına izin verilir)
    private fun containsFuzzy(text: String, needle: String): Boolean {
        val words = text.split(" ")
        val tokens = needle.split(" ")
        if (tokens.size > words.size) return false
        return (0..words.size - tokens.size).any { start ->
            tokens.indices.all { i -> wordMatches(words[start + i], tokens[i]) }
        }
    }
    private fun wordMatches(word: String, token: String): Boolean {
        if (word == token) return true
        if (token.length < 4) return false
        if (token.length >= 5 && word.startsWith(token)) return true
        return token.length >= 5 && abs(word.length - token.length) <= 1 && levenshteinDistance(word, token) <= 1
    }
    private fun levenshteinDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { var prev = dp[0]; dp[0] = i; for (j in 1..b.length) { val temp = dp[j]; dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + minOf(prev, dp[j], dp[j - 1]); prev = temp } }
        return dp[b.length]
    }
    private fun looksLikePitch(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height; if (w <= 0 || h <= 0) return false
        var g = 0; var c = 0
        for (y in h / 5 until h * 4 / 5 step 8) for (x in w / 10 until w * 9 / 10 step 8) { val p = bitmap.getPixel(x, y); if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) g++; c++ }
        return c > 0 && g.toFloat() / c > 0.18f
    }
    private fun tap(x: Float, y: Float): Boolean {
        if (!isRunning || isOffLimits(x, y)) return false
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 100)).build(), null, null)
    }
    private fun swipe(sx: Float, sy: Float, ex: Float, ey: Float, duration: Long): Boolean {
        if (!isRunning || isOffLimits(sx, sy)) return false
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(sx, sy); lineTo(ex, ey) }, 0, duration)).build(), null, null)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopBot("onInterrupt") }
    override fun onDestroy() { stopBot("onDestroy"); hideFloatingControls(); if (instance === this) instance = null; recognizer.close(); screenshotExecutor.shutdownNow(); super.onDestroy() }
}
