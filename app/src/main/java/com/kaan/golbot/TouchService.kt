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

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile private var screenshotBusy = false
    @Volatile private var openCvReady = false
    @Volatile private var isPaused = false

    private var dynamicBlockedWords: List<String> = emptyList()
    private var dribbleDurationMs: Long = 480L
    private var dribbleDistanceRatio: Float = 0.22f
    private var loopDelayMs: Long = 600L

    private var floatingView: View? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var statusDot: TextView? = null

    private var lastTapText = ""
    private var lastTapTime = 0L
    private var lastDecision = ""

    private var lastMenuTapTime = 0L
    private var menuTapCount = 0
    private val menuTapCooldown = 900L
    private val maximumMenuTaps = 300

    private var stableShotFrames = 0
    private var aerialFrames = 0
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
    private val autoActionCooldown = 1500L
    private val fastShotCooldown = 250L

    private var lastDribbleTime = 0L
    private val dribbleCooldown = 1600L
    private var lastDribbleDirection = 0
    private var leftDribbleLosses = 0
    private var rightDribbleLosses = 0
    private var nextPreferredDirection = 1
    private var lastDribblePrompt = ""

    private var lastHandledResult = ""
    private var lastHandledResultTime = 0L
    private var penaltySideToggle = 1
    private var pitchActionToggle = 0

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                updateDot(false)
                Log.w("GolBot", "Döngü durdu: isRunning=false | Sebep=$lastStopReason")
                return
            }
            updateDot(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) takeGameScreenshot()
            else stopBot("Android sürümü desteklenmiyor")
            handler.postDelayed(this, loopDelayMs)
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
            "FINISH,MACI BITIR,MAÇI BİTİR,WATCH AD,WATCH VIDEO,WATCH,FREE AD,REWARD,VIDEO,SKIP AD,SPONSOR,15 GOLD,GOLD,INVEST,CITY,TOWN,GO INTO TOWN,HEAD INTO TOWN,DOWNTOWN,MAP,TRAVEL,STORE,SETTINGS,GO TO VAR,VAR,REPLAY,DOUBLE IT,TRY AGAIN"
        ) ?: ""
        dynamicBlockedWords = raw.split(",").map { normalize(it) }.filter { it.isNotBlank() }
        dribbleDurationMs = prefs.getLong("dribble_duration", 480L).coerceIn(200L, 1200L)
        dribbleDistanceRatio = prefs.getFloat("dribble_distance", 0.22f).coerceIn(0.10f, 0.45f)
        loopDelayMs = prefs.getLong("loop_delay", 600L).coerceIn(250L, 2000L)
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
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12, 8, 12, 8)
                setBackgroundColor(Color.parseColor("#CC1A1A1A"))
            }
            val dot = TextView(this).apply {
                text = "●"
                textSize = 20f
                setPadding(8, 0, 12, 0)
                setTextColor(if (isRunning) Color.parseColor("#00E676") else Color.parseColor("#FF5252"))
            }
            statusDot = dot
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
            bar.addView(dot); bar.addView(btnPlay); bar.addView(btnPause); bar.addView(btnStop)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = 40; y = 140 }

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
        lastMenuTapTime = 0L; menuTapCount = 0; lastTapText = ""; lastTapTime = 0L; lastDecision = ""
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
        handler.postDelayed({ if (screenshotBusy) screenshotBusy = false }, 4000L)
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var rawBitmap: Bitmap? = null
                    var scaledBitmap: Bitmap? = null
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
        if (passToShotFastLane && now - lastPassOrControlTime > 2600L) passToShotFastLane = false
        val visual = if (openCvReady) analyzeVisualFrame(bitmap) else null
        val pitchDetected = visual?.greenRatio?.let { it > 0.20 } ?: looksLikePitch(bitmap)
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                if (!isRunning) return@addOnSuccessListener
                val text = normalize(result.text)
                val decision = analyzeGameDecision(text)
                if (analyzeMenu(result, bitmap, pitchDetected, decision)) return@addOnSuccessListener
                if (decision?.type != PositionType.RESULT && System.currentTimeMillis() - lastHandledResultTime > 2500L) {
                    lastHandledResult = ""; lastHandledResultTime = 0L
                }
                if (decision != null) {
                    when (decision.type) {
                        PositionType.RESULT -> { processResult(text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.DRIBBLE -> { menuTapCount = 0; processDribble(bitmap, text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.CHIP_SHOT -> { menuTapCount = 0; processChipShot(visual, bitmap); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.BICYCLE_KICK -> { menuTapCount = 0; processBicycleKick(visual, bitmap, false); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.FREE_KICK -> { menuTapCount = 0; processAutoShot(visual, bitmap, text, true, text.contains("WIND"), false); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.PENALTY -> { menuTapCount = 0; processPenaltyShot(visual, bitmap); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.NORMAL_SHOT, PositionType.FIRST_TIME_SHOT -> {
                            menuTapCount = 0
                            processAutoShot(visual, bitmap, text, false, text.contains("WIND"), passToShotFastLane)
                            showDecision(decision, visual); return@addOnSuccessListener
                        }
                        PositionType.PASS -> { menuTapCount = 0; processPassOrRing(bitmap, visual, text); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.TIMING -> { menuTapCount = 0; processBicycleKick(visual, bitmap, true); showDecision(decision, visual); return@addOnSuccessListener }
                        PositionType.CONTROL -> {
                            menuTapCount = 0; passToShotFastLane = true; lastPassOrControlTime = System.currentTimeMillis(); actionTriggered = false
                            if (visual?.likelyGoalRegion != null) processAutoShot(visual, bitmap, text, false, text.contains("WIND"), true)
                            showDecision(decision, visual); return@addOnSuccessListener
                        }
                        PositionType.RUN -> { menuTapCount = 0; showDecision(decision, visual); return@addOnSuccessListener }
                        else -> Unit
                    }
                } else {
                    registerInstructionMiss()
                }
                if (pitchDetected && (passToShotFastLane || visual?.likelyGoalRegion != null)) {
                    menuTapCount = 0
                    processPitchFallback(bitmap, visual, text)
                }
            }
            .addOnCompleteListener { bitmap.recycle(); screenshotBusy = false }
    }

    private fun processPitchFallback(bitmap: Bitmap, visual: VisualAnalysis?, text: String) {
        if (!isRunning || actionTriggered) return
        val now = System.currentTimeMillis()
        val effectiveCooldown = if (passToShotFastLane) fastShotCooldown else autoActionCooldown
        if (now - lastAutoActionTime < effectiveCooldown) return
        if (visual?.likelyGoalRegion != null) {
            if (passToShotFastLane || pitchActionToggle % 2 == 0) processAutoShot(visual, bitmap, text, false, false, passToShotFastLane)
            else processDribble(bitmap, text)
            pitchActionToggle++
        }
    }

    private fun isBlockedButtonText(text: String): Boolean {
        if (dynamicBlockedWords.isEmpty()) reloadSettings()
        if (dynamicBlockedWords.any { text.contains(it) }) return true
        return Regex("\\bAD\\b").containsMatchIn(text) || Regex("\\bADS\\b").containsMatchIn(text)
    }

    private fun isPassComment(text: String): Boolean =
        listOf("PASS", "TEAMMATE", "THROUGH BALL", "CROSS TO", "LAY IT OFF", "SQUARE IT").any { text.contains(it) }

    private fun hasGreenUpArrowNear(bitmap: Bitmap, bounds: android.graphics.Rect): Boolean {
        if (bitmap.width < 4 || bitmap.height < 4) return false
        val left = (bounds.left - 36).coerceIn(0, bitmap.width - 1)
        val right = (bounds.right + 120).coerceIn(left + 1, bitmap.width)
        val top = (bounds.top - 16).coerceIn(0, bitmap.height - 1)
        val bottom = (bounds.bottom + 48).coerceIn(top + 1, bitmap.height)
        var g = 0; var c = 0
        for (y in top until bottom step max(1, (bottom - top) / 14)) {
            for (x in left until right step max(1, (right - left) / 20)) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 95 && Color.green(p) > Color.red(p) * 1.25 && Color.green(p) > Color.blue(p) * 1.15) g++
                c++
            }
        }
        return c > 0 && g.toDouble() / c >= 0.06
    }

    private fun processResult(text: String) {
        val now = System.currentTimeMillis()
        val resultKey = when {
            text.contains("YOU LOST THE BALL") -> "YOU LOST THE BALL"
            text.contains("YOU MISSED IT") -> "YOU MISSED IT"
            text.contains("YOU KICKED THIN AIR") -> "YOU KICKED THIN AIR"
            text.contains("SAVED") -> "SAVED"
            text.contains("GOAL") -> "GOAL"
            else -> "UNKNOWN_RESULT"
        }
        if (resultKey != lastHandledResult) {
            if (resultKey == "YOU LOST THE BALL") {
                if (lastDribbleDirection < 0) leftDribbleLosses++ else if (lastDribbleDirection > 0) rightDribbleLosses++
            }
            if (resultKey == "SAVED" || resultKey == "YOU MISSED IT") {
                penaltySideToggle = -penaltySideToggle
                nextPreferredDirection = -nextPreferredDirection
            }
            lastHandledResult = resultKey
        }
        lastHandledResultTime = now
        resetActionTracking()
        lastDribbleDirection = 0; lastDribblePrompt = ""; lastDecision = ""
    }

    private fun analyzeMenu(result: Text, bitmap: Bitmap, pitchDetected: Boolean, decision: GameDecision?): Boolean {
        val allText = normalize(result.text)
        if (isMatchResultScreen(allText) || allText.contains("WEEKEND")) {
            menuTapCount = 0
        }
        val candidates = mutableListOf<Pair<String, android.graphics.Rect>>()
        for (block in result.textBlocks) for (line in block.lines) {
            val normalized = normalize(line.text)
            val bounds = line.boundingBox ?: continue
            if (normalized.isBlank() || isBlockedButtonText(normalized)) continue
            val allowed = allowedButton(normalized, allText)
            if (allowed != null) {
                candidates.add(Pair(allowed, bounds))
            } else if (!pitchDetected && decision == null && !isPassComment(normalized) &&
                (normalized.contains("TEAM") || normalized.contains("MOMENT") || normalized.contains("DECISION")) &&
                hasGreenUpArrowNear(bitmap, bounds)
            ) {
                candidates.add(Pair("TEAM_ARROW_CARD", bounds))
            }
        }
        if (candidates.isEmpty()) return false
        val now = System.currentTimeMillis()
        if (now - lastMenuTapTime < menuTapCooldown || menuTapCount >= maximumMenuTaps) return true

        val sorted = candidates.sortedByDescending { (btn, _) ->
            when (btn) {
                "TUTORIAL_DISMISS" -> 120
                "ACCEPT THE GOAL" -> 110; "PLAY ON" -> 105
                "GET THE FIRST TOUCH" -> 103
                "GRAB THE BALL AND TAKE THE SHOT", "STEP UP TO THE BALL", "GO FOR THE HEADER", "HIT THE BACK OF THE NET", "CONTROL IT" -> 100
                "COACH_TRUST_CARD", "BE PATIENT HOLD YOUR POSITION", "KEEP IT SIMPLE SEE IT OUT", "LEAVE IT TO CRISTIAN", "STEP UP", "TAKE ON THE DEFENDER" -> 96
                "RUN WITH IT", "FINISH IT" -> 95
                "ASK JON FOR THE BALL", "SHOOT AGAIN" -> 90; "I M OUT" -> 88
                "END THE DAY", "NEXT DAY" -> 85; "NEXT MATCH", "PLAY MATCH", "START MATCH" -> 80
                "TEAM_ARROW_CARD" -> 78
                "CONTINUE" -> 75; else -> 50
            }
        }
        val nonGreenAllowed = setOf(
            "TUTORIAL_DISMISS", "COACH_TRUST_CARD", "PLAY MATCH", "START MATCH", "TEAM_ARROW_CARD",
            "ACCEPT THE GOAL", "PLAY ON", "END THE DAY", "NEXT DAY", "ASK JON FOR THE BALL",
            "SHOOT AGAIN", "HOLD HIS FOOT STRETCH IT", "GET THE REFEREE TO STOP PLAY",
            "MATCH DAY TOMORROW I LL STAY IN", "WELL COOK TOGETHER AT HOME", "COME TO THE MATCH WE LL MEET AFTER",
            "BE PATIENT HOLD YOUR POSITION", "KEEP IT SIMPLE SEE IT OUT", "LEAVE IT TO CRISTIAN", "STEP UP", "TAKE ON THE DEFENDER"
        )
        for ((buttonText, bounds) in sorted) {
            if (!nonGreenAllowed.contains(buttonText) && !isGreenButton(bitmap, bounds)) continue
            if (buttonText == lastTapText && now - lastTapTime < 1400L) return true
            val point = mapScreenshotPointToScreen((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f, bitmap.width, bitmap.height) ?: continue
            if (tap(point.x, point.y)) {
                lastMenuTapTime = now; lastTapTime = now; lastTapText = buttonText; menuTapCount++
                resetActionTracking()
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
        val tutorial = listOf("TUTORIAL", "HOW TO PLAY", "NEW SITUATION", "TIP", "SWIPE").any { allText.contains(it) }
        val dayEnd = isDayEndScreen(allText)
        return when {
            tutorial && listOf("DON T SHOW AGAIN", "DO NOT SHOW AGAIN", "DONT SHOW", "NEVER SHOW", "GOT IT", "DISMISS", "CLOSE").any { button.contains(it) } -> "TUTORIAL_DISMISS"
            button.contains("ACCEPT THE GOAL") || button.contains("ACCEPT GOAL") -> "ACCEPT THE GOAL"
            button == "PLAY ON" || (allText.contains("ONE MORE CHANCE") && button.contains("PLAY ON")) -> "PLAY ON"
            button.contains("GET THE FIRST TOUCH") -> "GET THE FIRST TOUCH"
            button.contains("GRAB THE BALL") || (button.contains("TAKE THE SHOT") && allText.contains("KEY MOMENT")) -> "GRAB THE BALL AND TAKE THE SHOT"
            button.contains("STEP UP TO THE BALL") -> "STEP UP TO THE BALL"
            button.contains("GO FOR THE HEADER") -> "GO FOR THE HEADER"
            button.contains("HIT THE BACK OF THE NET") -> "HIT THE BACK OF THE NET"
            button == "CONTROL IT" && allText.contains("KEY MOMENT") -> "CONTROL IT"
            button.contains("BE PATIENT") || button.contains("HOLD YOUR POSITION") -> "BE PATIENT HOLD YOUR POSITION"
            button.contains("DO WHAT THE COACH SAYS") || button.contains("WAIT OUTSIDE THE BOX") || button.contains("WALK PAST") -> "COACH_TRUST_CARD"
            button.contains("KEEP IT SIMPLE") -> "KEEP IT SIMPLE SEE IT OUT"
            button.contains("LEAVE IT TO") && allText.contains("KEY MOMENT") -> "LEAVE IT TO CRISTIAN"
            button == "STEP UP" && allText.contains("KEY MOMENT") -> "STEP UP"
            button.contains("TAKE ON THE DEFENDER") -> "TAKE ON THE DEFENDER"
            button.contains("RUN WITH IT") && allText.contains("KEY MOMENT") -> "RUN WITH IT"
            button == "FINISH IT" && allText.contains("KEY MOMENT") -> "FINISH IT"
            button.contains("ASK JON FOR THE BALL") -> "ASK JON FOR THE BALL"
            button == "SHOOT AGAIN" -> "SHOOT AGAIN"
            button.contains("HOLD HIS FOOT") -> "HOLD HIS FOOT STRETCH IT"
            button.contains("I M OUT") -> "I M OUT"
            button.contains("MATCH DAY TOMORROW") -> "MATCH DAY TOMORROW I LL STAY IN"
            button.contains("COOK TOGETHER AT HOME") -> "WELL COOK TOGETHER AT HOME"
            button.contains("COME TO THE MATCH") -> "COME TO THE MATCH WE LL MEET AFTER"
            button.contains("END THE DAY") && dayEnd -> "END THE DAY"
            button == "NEXT DAY" -> "NEXT DAY"
            (button.contains("PLAY MATCH") || button.contains("START MATCH")) && !matchResult -> if (button.contains("PLAY MATCH")) "PLAY MATCH" else "START MATCH"
            button == "NEXT MATCH" -> "NEXT MATCH"
            button == "CONTINUE MATCH" || button == "RESUME MATCH" || button == "RESUME" -> button
            button == "CONTINUE" -> "CONTINUE"
            else -> null
        }
    }

    private fun isMatchResultScreen(text: String) =
        listOf("FULL TIME", "MATCH RESULT", "MATCH OVER", "MATCH COMPLETE", "END OF MATCH", "FINAL SCORE", "VICTORY", "DEFEAT", "YOU WON", "YOU WIN", "YOU LOSE", "YOU LOST", "DRAW").any { text.contains(it) }

    private fun isDayEndScreen(text: String) =
        listOf("DAY COMPLETE", "END OF DAY", "DAILY SUMMARY", "DAY SUMMARY", "WEEK", "NIGHT").any { text.contains(it) } || Regex("\\b23[:.]\\d{2}\\b").containsMatchIn(text)

    private fun isGreenButton(bitmap: Bitmap, bounds: android.graphics.Rect): Boolean {
        if (bitmap.width < 2 || bitmap.height < 2) return false
        val cx = (bounds.left + bounds.right) / 2; val cy = (bounds.top + bounds.bottom) / 2
        val hw = max(40, bounds.width() * 2); val hh = max(22, bounds.height() * 2)
        val left = (cx - hw).coerceIn(0, bitmap.width - 1); val right = (cx + hw).coerceIn(left + 1, bitmap.width)
        val top = (cy - hh).coerceIn(0, bitmap.height - 1); val bottom = (cy + hh).coerceIn(top + 1, bitmap.height)
        var g = 0; var c = 0
        for (y in top until bottom step max(1, (bottom - top) / 16)) for (x in left until right step max(1, (right - left) / 24)) {
            val p = bitmap.getPixel(x, y)
            if (Color.green(p) > 55 && Color.green(p) > Color.red(p) * 1.12 && Color.green(p) > Color.blue(p) * 1.08) g++
            c++
        }
        return c > 0 && g.toDouble() / c >= 0.08
    }

    private fun analyzeGameDecision(text: String): GameDecision? = when {
        listOf("YOU MISSED IT", "YOU KICKED THIN AIR", "YOU LOST THE BALL", "SAVED").any { text.contains(it) } -> GameDecision(PositionType.RESULT, "Pozisyon sonucu", "Sonuç")
        listOf("CHIP", "LOB", "KEEPER IS OUT").any { text.contains(it) } -> GameDecision(PositionType.CHIP_SHOT, "Aşırtma", "Aşırtma")
        listOf("BICYCLE KICK", "OVERHEAD KICK", "VOLLEY", "CROSS INCOMING", "GO FOR THE HEADER").any { text.contains(it) } -> GameDecision(PositionType.BICYCLE_KICK, "Rövaşata / Kafa", "Rövaşata")
        listOf("PENALTY", "SHOOTOUT").any { text.contains(it) } -> GameDecision(PositionType.PENALTY, "Penaltı", "Penaltı")
        listOf("FREE KICK", "OVER THE WALL", "BEND IT", "STEP UP TO THE BALL", "GRAB THE BALL").any { text.contains(it) } -> GameDecision(PositionType.FREE_KICK, "Frikik", "Frikik")
        listOf(
            "SLALOM", "SLALOM TIME", "CENTRAL DRIBBLE", "WITH A DRIBBLE", "HOLD AND DRAG LEFT OR RIGHT",
            "BEAT YOUR MAN", "BEAT THE DEFENDER", "DRIBBLE THE BALL", "DRIBBLE", "TAKE ON",
            "WEAVE", "NUTMEG", "STEP OVER", "FEINT", "SOLO RUN", "IT S YOUR TURN"
        ).any { text.contains(it) } -> GameDecision(PositionType.DRIBBLE, "Çalım", "Çalım")
        listOf("TAP THE RING YOUR TEAMMATE", "SWIPE TO GOAL SHOOT", "TAP TEAMMATE PASS", "SWIPE AT GOAL TO SHOOT", "TAKE THE PASS AND SHOOT", "PASS TO YOUR TEAMMATE").any { text.contains(it) } -> GameDecision(PositionType.PASS, "Pas/Şut", "Pas/Şut")
        listOf("CONTROL IT", "CONTROL THE BALL").any { text.contains(it) } -> GameDecision(PositionType.CONTROL, "Kontrol", "Kontrol")
        listOf("TIMING", "TIME IT", "TAP NOW").any { text.contains(it) } -> GameDecision(PositionType.TIMING, "Zamanlama", "Zamanlama")
        text.contains("RUN WITH IT") -> GameDecision(PositionType.RUN, "İlerle", "İlerle")
        text.contains("HIT IT FIRST TIME") -> GameDecision(PositionType.FIRST_TIME_SHOT, "İlk şut", "İlk şut")
        listOf("SWIPE TOWARDS GOAL", "SWIPE TOWARD THE GOAL", "TAP WHERE YOU WANT TO SHOOT", "TAKE THE SHOT", "HIT THE BACK OF THE NET", "ONE ON ONE").any { text.contains(it) } -> GameDecision(PositionType.NORMAL_SHOT, "Şut", "Şut")
        else -> null
    }

    private fun analyzeKeeperProfile(text: String) = KeeperProfile(
        lowShotsWeak = listOf("LOW SHOTS TROUBLE HIM", "LOW SHOTS TROUBLE", "LOW SHOTS", "SHOTS ALONG THE GROUND", "GROUND SHOTS", "STRUGGLES WITH LOW").any { text.contains(it) },
        highShotsWeak = listOf("HIGH SHOTS TROUBLE HIM", "HIGH SHOTS TROUBLE", "STRUGGLES WITH HIGH", "WEAK AGAINST HIGH SHOTS").any { text.contains(it) },
        aerialStrong = listOf("TAKES EVERYTHING IN THE AIR", "GOOD IN THE AIR", "STRONG IN THE AIR", "DOMINATES IN THE AIR").any { text.contains(it) },
        aerialWeak = listOf("WEAK IN THE AIR", "STRUGGLES WITH CROSSES", "POOR IN THE AIR").any { text.contains(it) }
    )

    private fun processPenaltyShot(visual: VisualAnalysis?, bitmap: Bitmap) {
        if (!isRunning || actionTriggered) return
        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return
        val goal = visual?.likelyGoalRegion
        val side = if (goal != null && visual.likelyKeeperRegion != null) {
            val gc = goal.x + goal.width / 2.0
            if (visual.likelyKeeperRegion.x + visual.likelyKeeperRegion.width / 2.0 < gc) 1 else -1
        } else penaltySideToggle
        penaltySideToggle = -side
        val tx = if (goal != null) goal.x + goal.width * (if (side > 0) 0.82f else 0.18f) else bitmap.width * (if (side > 0) 0.74f else 0.26f)
        val ty = if (goal != null) (goal.y + goal.height * 0.30f) else bitmap.height * 0.38f
        val end = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        val start = mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.75f, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; lastAutoActionTime = now; passToShotFastLane = false
        if (!swipe(start.x, start.y, end.x, end.y, 260L)) actionTriggered = false
    }

    private fun processPassOrRing(bitmap: Bitmap, visual: VisualAnalysis?, text: String) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        if (text.contains("SWIPE TO GOAL SHOOT") || text.contains("SWIPE AT GOAL TO SHOOT")) {
            passToShotFastLane = true; actionTriggered = false
            processAutoShot(visual, bitmap, text, false, false, true)
            return
        }
        if (actionTriggered && now - lastPassOrControlTime < 650L) return
        val ringPoint = findGreenRingPoint(bitmap)
        val target = ringPoint ?: Pair(bitmap.width * 0.56f, bitmap.height * 0.44f)
        val p = mapScreenshotPointToScreen(target.first, target.second, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; passToShotFastLane = true; lastPassOrControlTime = now
        if (!tap(p.x, p.y)) actionTriggered = false
        else handler.postDelayed({ if (isRunning) actionTriggered = false }, 420L)
    }

    private fun findGreenRingPoint(bitmap: Bitmap): Pair<Float, Float>? {
        val w = bitmap.width; val h = bitmap.height
        if (w < 100 || h < 100) return null
        var sumX = 0.0; var sumY = 0.0; var count = 0
        for (y in (h * 0.32f).toInt() until (h * 0.78f).toInt() step 8) {
            for (x in (w * 0.12f).toInt() until (w * 0.92f).toInt() step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 130 && Color.green(p) > Color.red(p) * 1.45 && Color.green(p) > Color.blue(p) * 1.35) {
                    sumX += x; sumY += y; count++
                }
            }
        }
        return if (count >= 6) Pair((sumX / count).toFloat(), (sumY / count).toFloat()) else null
    }

    private fun processChipShot(visual: VisualAnalysis?, bitmap: Bitmap) {
        if (!isRunning || actionTriggered) return
        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return
        val goal = visual?.likelyGoalRegion
        val start = mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.72f, bitmap.width, bitmap.height) ?: return
        val end = (if (goal != null) mapScreenshotPointToScreen(goal.x + goal.width * 0.50f, goal.y + goal.height * 0.18f, bitmap.width, bitmap.height)
        else mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.38f, bitmap.width, bitmap.height)) ?: return
        actionTriggered = true; lastAutoActionTime = now; passToShotFastLane = false
        if (!swipe(start.x, start.y, end.x, end.y, 620L)) actionTriggered = false
    }

    private fun processBicycleKick(visual: VisualAnalysis?, bitmap: Bitmap, isTiming: Boolean) {
        if (!isRunning || actionTriggered) return
        aerialFrames++
        if (aerialFrames < requiredAerialFrames) return
        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < (if (isTiming) 1100L else 1350L)) return
        val goal = visual?.likelyGoalRegion
        val keeper = visual?.likelyKeeperRegion
        val tx = if (goal != null) {
            val gc = goal.x + goal.width / 2.0
            val farRight = if (keeper != null) (keeper.x + keeper.width / 2.0) < gc else (penaltySideToggle > 0)
            goal.x + goal.width * (if (farRight) 0.80f else 0.20f)
        } else visual?.shotTargetX ?: (bitmap.width * (if (penaltySideToggle > 0) 0.72f else 0.28f))
        val ty = goal?.let { it.y + it.height * 0.28f } ?: visual?.shotTargetY ?: (bitmap.height * 0.42f)
        val end = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        val start = mapScreenshotPointToScreen(bitmap.width * 0.50f, bitmap.height * 0.74f, bitmap.width, bitmap.height) ?: return
        actionTriggered = true; lastAutoActionTime = now; passToShotFastLane = false
        if (!swipe(start.x, start.y, end.x, end.y, 320L)) actionTriggered = false
    }

    private fun processAutoShot(
        visual: VisualAnalysis?, bitmap: Bitmap, text: String,
        isFreeKick: Boolean, isWindy: Boolean, fastLane: Boolean
    ) {
        instructionMisses = 0
        if (!isRunning) return
        val goal = visual?.likelyGoalRegion
        val profile = analyzeKeeperProfile(text)
        val tight = visual?.isTightAngle == true

        var tx = if (goal != null) {
            val keeper = visual.likelyKeeperRegion
            val gc = goal.x + goal.width / 2.0
            if (tight) {
                val farSideRight = if (keeper != null) (keeper.x + keeper.width / 2.0) < gc else (gc < bitmap.width * 0.50)
                goal.x + goal.width * (if (farSideRight) 0.82f else 0.18f)
            } else {
                visual.shotTargetX ?: (goal.x + goal.width * 0.76f)
            }
        } else bitmap.width * (if (penaltySideToggle > 0) 0.74f else 0.26f)

        if (isWindy) {
            val minX = goal?.let { it.x + it.width * 0.20f } ?: (bitmap.width * 0.22f)
            val maxX = goal?.let { it.x + it.width * 0.80f } ?: (bitmap.width * 0.78f)
            val shift = goal?.let { it.width * 0.10f } ?: (bitmap.width * 0.06f)
            tx = (tx - shift).coerceIn(minX, maxX)
        }

        val ty = if (goal != null) {
            when {
                tight -> goal.y + goal.height * 0.26f
                profile.lowShotsWeak || profile.aerialStrong -> goal.y + goal.height * 0.74f
                profile.highShotsWeak || profile.aerialWeak -> goal.y + goal.height * 0.26f
                isFreeKick -> goal.y + goal.height * 0.28f
                else -> visual.shotTargetY ?: (goal.y + goal.height * 0.45f)
            }
        } else bitmap.height * (if (isFreeKick) 0.35f else 0.42f)

        val ox = previousTargetX; val oy = previousTargetY
        stableShotFrames = if (ox != null && oy != null && abs(tx - ox) + abs(ty - oy) <= targetStabilityLimit) stableShotFrames + 1 else 1
        previousTargetX = tx; previousTargetY = ty
        if (actionTriggered || (!fastLane && stableShotFrames < requiredStableFrames)) return
        val now = System.currentTimeMillis()
        val cooldown = if (fastLane) fastShotCooldown else autoActionCooldown
        if (now - lastAutoActionTime < cooldown) return
        val end = mapScreenshotPointToScreen(tx, ty, bitmap.width, bitmap.height) ?: return
        val startX = if (tight && goal != null) {
            val gc = goal.x + goal.width / 2.0
            bitmap.width * (if (gc < bitmap.width * 0.50) 0.38f else 0.62f)
        } else bitmap.width * 0.50f
        val start = mapScreenshotPointToScreen(startX, bitmap.height * 0.76f, bitmap.width, bitmap.height) ?: return
        val duration = when { fastLane -> 210L; tight -> 300L; else -> 240L }
        actionTriggered = true; lastAutoActionTime = now; passToShotFastLane = false
        if (!swipe(start.x, start.y, end.x, end.y, duration)) actionTriggered = false
    }

    private fun processDribble(bitmap: Bitmap, text: String) {
        if (!isRunning) return
        val prompt = when {
            text.contains("SLALOM") -> "SLALOM"
            text.contains("HOLD AND DRAG") -> "HOLD AND DRAG"
            else -> "DRIBBLE"
        }
        if (prompt != lastDribblePrompt) { lastDribblePrompt = prompt; actionTriggered = false }
        if (actionTriggered) return
        val now = System.currentTimeMillis()
        if (now - lastDribbleTime < dribbleCooldown) return
        val dir = when {
            text.contains("SWIPE LEFT") || text.contains("DRAG LEFT") -> -1
            text.contains("SWIPE RIGHT") || text.contains("DRAG RIGHT") -> 1
            else -> chooseDribbleDirection(bitmap).takeIf { it != 0 } ?: nextPreferredDirection
        }
        val cx = bitmap.width / 2f; val cy = bitmap.height * 0.72f
        val ratio = if (prompt == "SLALOM") (dribbleDistanceRatio * 1.15f).coerceAtMost(0.45f) else dribbleDistanceRatio
        val ex = (cx + dir * bitmap.width * ratio).coerceIn(bitmap.width * 0.12f, bitmap.width * 0.88f)
        val ps = mapScreenshotPointToScreen(cx, cy, bitmap.width, bitmap.height) ?: return
        val pe = mapScreenshotPointToScreen(ex, cy, bitmap.width, bitmap.height) ?: return
        actionTriggered = true
        val duration = if (prompt == "SLALOM") (dribbleDurationMs * 1.15f).toLong().coerceAtMost(1200L) else dribbleDurationMs
        if (swipe(ps.x, ps.y, pe.x, pe.y, duration)) {
            lastDribbleTime = now; lastDribbleDirection = dir; nextPreferredDirection = -dir
            handler.postDelayed({ if (isRunning && prompt == "SLALOM") actionTriggered = false }, 520L)
        } else actionTriggered = false
    }

    private fun chooseDribbleDirection(bitmap: Bitmap): Int {
        val w = bitmap.width; val h = bitmap.height
        if (w < 100 || h < 100) return 0
        var lg = 0; var rg = 0; var lc = 0; var rc = 0
        for (y in (h * 0.48f).toInt() until (h * 0.82f).toInt() step 8) {
            for (x in (w * 0.12f).toInt() until (w * 0.43f).toInt() step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) lg++; lc++
            }
            for (x in (w * 0.57f).toInt() until (w * 0.88f).toInt() step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) rg++; rc++
            }
        }
        if (lc == 0 || rc == 0) return 0
        val ls = (lg.toDouble() / lc) - leftDribbleLosses * 0.08
        val rs = (rg.toDouble() / rc) - rightDribbleLosses * 0.08
        if (abs(ls - rs) < 0.025) return if (lastDribbleDirection != 0) -lastDribbleDirection else nextPreferredDirection
        return if (rs > ls) 1 else -1
    }

    private fun registerInstructionMiss() { instructionMisses++; if (instructionMisses >= 3) resetActionTracking() }
    private fun resetActionTracking() {
        stableShotFrames = 0; aerialFrames = 0; previousTargetX = null; previousTargetY = null
        actionTriggered = false; passToShotFastLane = false; instructionMisses = 0
    }

    private fun analyzeVisualFrame(bitmap: Bitmap): VisualAnalysis? {
        val rgba = Mat(); val hsv = Mat(); val greenMask = Mat(); val whiteMask = Mat()
        val upperWhiteMask = Mat(); val personMask = Mat(); val notGreenMask = Mat(); val notWhiteMask = Mat()
        val hierarchy = Mat(); val keeperHierarchy = Mat()
        val contours = ArrayList<MatOfPoint>(); val keeperContours = ArrayList<MatOfPoint>()
        var goalRegion: Mat? = null
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(30.0, 35.0, 35.0), Scalar(100.0, 255.0, 255.0), greenMask)
            val total = greenMask.rows() * greenMask.cols()
            val greenRatio = if (total > 0) Core.countNonZero(greenMask).toDouble() / total else 0.0
            Core.inRange(hsv, Scalar(0.0, 0.0, 170.0), Scalar(180.0, 75.0, 255.0), whiteMask)
            val upper = whiteMask.submat(0, (whiteMask.rows() * 0.78).toInt().coerceAtLeast(1), 0, whiteMask.cols())
            upper.copyTo(upperWhiteMask); upper.release()
            Imgproc.findContours(upperWhiteMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val candidates = contours.mapNotNull { c ->
                if (Imgproc.contourArea(c) < 25.0) null else Imgproc.boundingRect(c).takeIf { it.width >= 3 && it.height >= 3 }
            }
            val goalCandidates = candidates.filter { r ->
                val ratio = r.width.toDouble() / r.height
                r.width >= bitmap.width * 0.08 && r.height >= bitmap.height * 0.015 && ratio in 1.2..7.5 &&
                    r.x + r.width / 2 in (bitmap.width * 0.12).toInt()..(bitmap.width * 0.88).toInt()
            }
            val goal = goalCandidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
            var keeper: Rect? = null; var tx: Float? = null; var ty: Float? = null; var kc = 0; var isTightAngle = false
            if (goal != null) {
                val aspect = goal.width.toDouble() / max(1, goal.height)
                val centerOffset = abs((goal.x + goal.width / 2.0) - bitmap.width / 2.0) / bitmap.width
                isTightAngle = aspect < 2.2 || centerOffset > 0.14

                Core.inRange(hsv, Scalar(0.0, 45.0, 35.0), Scalar(180.0, 255.0, 245.0), personMask)
                Core.bitwise_not(greenMask, notGreenMask); Core.bitwise_and(personMask, notGreenMask, personMask)
                Core.bitwise_not(whiteMask, notWhiteMask); Core.bitwise_and(personMask, notWhiteMask, personMask)
                val safeRect = Rect(goal.x.coerceIn(0, bitmap.width - 1), goal.y.coerceIn(0, bitmap.height - 1),
                    goal.width.coerceAtMost(bitmap.width - goal.x.coerceIn(0, bitmap.width - 1)),
                    goal.height.coerceAtMost(bitmap.height - goal.y.coerceIn(0, bitmap.height - 1)))
                goalRegion = personMask.submat(safeRect)
                Imgproc.findContours(goalRegion, keeperContours, keeperHierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                val possible = keeperContours.mapNotNull { c ->
                    if (Imgproc.contourArea(c) < 15.0) return@mapNotNull null
                    val r = Imgproc.boundingRect(c)
                    if (r.height < goal.height * 0.12 || r.width.toDouble() / r.height !in 0.20..1.50) null
                    else Rect(r.x + safeRect.x, r.y + safeRect.y, r.width, r.height)
                }
                kc = possible.size; keeper = possible.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val gc = goal.x + goal.width / 2.0
                tx = if (keeper != null) (goal.x + goal.width * (if (keeper.x + keeper.width / 2.0 < gc) 0.78 else 0.22)).toFloat() else (goal.x + goal.width * 0.74).toFloat()
                ty = (goal.y + goal.height * 0.44).toFloat()
            }
            return VisualAnalysis(greenRatio, candidates.size, goalCandidates.size, kc, goal, keeper, tx, ty, isTightAngle, bitmap.width, bitmap.height)
        } catch (_: Exception) { return null } finally {
            goalRegion?.release(); rgba.release(); hsv.release(); greenMask.release(); whiteMask.release()
            upperWhiteMask.release(); personMask.release(); notGreenMask.release(); notWhiteMask.release()
            hierarchy.release(); keeperHierarchy.release(); contours.forEach { it.release() }; keeperContours.forEach { it.release() }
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

    private fun normalize(value: String) = value.uppercase().replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun looksLikePitch(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height; if (w <= 0 || h <= 0) return false
        var g = 0; var c = 0
        for (y in h / 5 until h * 4 / 5 step 8) for (x in w / 10 until w * 9 / 10 step 8) {
            val p = bitmap.getPixel(x, y)
            if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) g++; c++
        }
        return c > 0 && g.toFloat() / c > 0.20f
    }

    private fun tap(x: Float, y: Float): Boolean {
        if (!isRunning) return false
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 100)).build()
        return dispatchGesture(g, null, null)
    }

    private fun swipe(sx: Float, sy: Float, ex: Float, ey: Float, duration: Long): Boolean {
        if (!isRunning) return false
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(sx, sy); lineTo(ex, ey) }, 0, duration)).build()
        return dispatchGesture(g, null, null)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopBot("onInterrupt") }
    override fun onDestroy() {
        stopBot("onDestroy"); hideFloatingControls()
        if (instance === this) instance = null
        recognizer.close(); screenshotExecutor.shutdownNow()
        super.onDestroy()
    }
}
