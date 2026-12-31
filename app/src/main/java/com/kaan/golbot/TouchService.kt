package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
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
    }

    private enum class PositionType {
        NORMAL_SHOT,
        FIRST_TIME_SHOT,
        CHIP_SHOT,
        FREE_KICK,
        PENALTY,
        BICYCLE_KICK,
        DRIBBLE,
        PASS,
        CONTROL,
        TIMING,
        RUN,
        RESULT,
        UNKNOWN
    }

    private data class VisualAnalysis(
        val greenRatio: Double,
        val whiteCandidates: Int,
        val goalCandidates: Int,
        val keeperCandidates: Int,
        val likelyGoalRegion: Rect?,
        val likelyKeeperRegion: Rect?,
        val shotTargetX: Float?,
        val shotTargetY: Float?,
        val screenshotWidth: Int,
        val screenshotHeight: Int
    )

    private data class ScreenPoint(
        val x: Float,
        val y: Float,
        val screenWidth: Int,
        val screenHeight: Int
    )

    private data class GameDecision(
        val type: PositionType,
        val instruction: String,
        val action: String
    )

    private data class KeeperProfile(
        val lowShotsWeak: Boolean = false,
        val highShotsWeak: Boolean = false,
        val aerialStrong: Boolean = false,
        val aerialWeak: Boolean = false
    )

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private val recognizer = TextRecognition.getClient(
        TextRecognizerOptions.DEFAULT_OPTIONS
    )

    @Volatile private var screenshotBusy = false
    @Volatile private var openCvReady = false

    private var lastTapText = ""
    private var lastTapTime = 0L
    private var lastDecision = ""

    private var lastMenuTapTime = 0L
    private var menuTapCount = 0

    private val menuTapCooldown = 1400L
    private val maximumMenuTaps = 40

    private var stableShotFrames = 0
    private var previousTargetX: Float? = null
    private var previousTargetY: Float? = null

    private var actionTriggered = false
    private var instructionMisses = 0
    private var lastAutoActionTime = 0L

    private val requiredStableFrames = 2
    private val targetStabilityLimit = 28f
    private val autoActionCooldown = 2400L

    // ÇALIM ÖĞRENME SİSTEMİ
    private var lastDribbleTime = 0L
    private val dribbleCooldown = 3000L
    private var lastDribbleDirection = 0
    private var leftDribbleLosses = 0
    private var rightDribbleLosses = 0
    private var nextPreferredDirection = 1
    private var lastDribblePrompt = ""

    // SONUÇ EKRANI KİLİDİ
    private var lastHandledResult = ""
    private var lastHandledResultTime = 0L

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                takeGameScreenshot()
            } else {
                status = "Android sürümü desteklenmiyor (Android 11+ gerekli)"
            }

            handler.postDelayed(this, 450L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        openCvReady = try {
            OpenCVLoader.initLocal()
        } catch (e: Exception) {
            Log.e("GolBot", "OpenCV başlatılamadı", e)
            false
        }

        status = if (openCvReady) {
            "OCR ve OpenCV hazır"
        } else {
            "OCR hazır - OpenCV başlatılamadı"
        }

        Log.d("GolBot", status)
    }

    fun startBot() {
        if (instance !== this) return

        isRunning = true
        resetActionTracking()

        lastMenuTapTime = 0L
        menuTapCount = 0
        lastTapText = ""
        lastTapTime = 0L
        lastDecision = ""

        lastDribbleTime = 0L
        lastDribbleDirection = 0
        leftDribbleLosses = 0
        rightDribbleLosses = 0
        nextPreferredDirection = 1
        lastDribblePrompt = ""

        lastHandledResult = ""
        lastHandledResultTime = 0L

        handler.removeCallbacks(loopRunnable)
        status = "GolBot çalışıyor"
        handler.post(loopRunnable)

        Log.d("GolBot", "Bot başlatıldı")
    }

    fun stopBot() {
        isRunning = false
        handler.removeCallbacks(loopRunnable)
        resetActionTracking()
        status = "GolBot durduruldu"
    }

    // EKRAN GÖRÜNTÜSÜ
    private fun takeGameScreenshot() {
        if (screenshotBusy || !isRunning) return

        screenshotBusy = true

        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var bitmap: Bitmap? = null
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            screenshot.hardwareBuffer.close()

                            if (bitmap == null) {
                                status = "Ekran görüntüsü okunamadı"
                                screenshotBusy = false
                                return
                            }

                            analyzeScreen(bitmap)
                        } catch (e: Exception) {
                            try {
                                screenshot.hardwareBuffer.close()
                            } catch (_: Exception) {
                            }
                            Log.e("GolBot", "Görüntü hatası", e)
                            bitmap?.recycle()
                            screenshotBusy = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        status = "Ekran görüntüsü alınamadı: $errorCode"
                        screenshotBusy = false
                    }
                }
            )
        } catch (e: Exception) {
            Log.e("GolBot", "Screenshot hatası", e)
            screenshotBusy = false
        }
    }

    // ANA KARAR MOTORU
    private fun analyzeScreen(bitmap: Bitmap) {
        if (!isRunning) {
            bitmap.recycle()
            screenshotBusy = false
            return
        }

        val visual = if (openCvReady) analyzeVisualFrame(bitmap) else null
        val pitchDetected = visual?.greenRatio?.let { it > 0.20 } ?: looksLikePitch(bitmap)
        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (!isRunning) return@addOnSuccessListener

                val text = normalize(result.text)
                val decision = analyzeGameDecision(text)

                // 1) Önce güvenli menü, kart, PLAY ON, ACCEPT THE GOAL, karar butonları
                if (analyzeMenu(result, bitmap, pitchDetected, decision)) {
                    return@addOnSuccessListener
                }

                // Sonuç kilidi temizliği
                if (
                    decision?.type != PositionType.RESULT &&
                    System.currentTimeMillis() - lastHandledResultTime > 2500L
                ) {
                    lastHandledResult = ""
                    lastHandledResultTime = 0L
                }

                // 2) Saha içi oyun kararları
                if (decision != null) {
                    when (decision.type) {
                        PositionType.RESULT -> {
                            processResult(text)
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.DRIBBLE -> {
                            menuTapCount = 0
                            processDribble(bitmap, text)
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.CHIP_SHOT -> {
                            menuTapCount = 0
                            processChipShot(visual)
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.BICYCLE_KICK -> {
                            menuTapCount = 0
                            processBicycleKick(visual)
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.FREE_KICK -> {
                            menuTapCount = 0
                            processAutoShot(visual, text, isFreeKick = true, isWindy = text.contains("WIND"))
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.NORMAL_SHOT,
                        PositionType.FIRST_TIME_SHOT,
                        PositionType.PENALTY -> {
                            menuTapCount = 0
                            if (isExplicitShotInstruction(text) || decision.type == PositionType.PENALTY) {
                                processAutoShot(visual, text, isFreeKick = false, isWindy = text.contains("WIND"))
                            } else {
                                registerInstructionMiss()
                                status = "Şut: Açık vuruş talimatı bekleniyor"
                            }
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.PASS -> {
                            menuTapCount = 0
                            if (text.contains("SWIPE AT GOAL TO SHOOT")) {
                                processAutoShot(visual, text, isFreeKick = false, isWindy = false)
                            } else {
                                status = "Pas: Takım arkadaşı konumu bekleniyor"
                            }
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.TIMING -> {
                            menuTapCount = 0
                            processBicycleKick(visual)
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.CONTROL,
                        PositionType.RUN -> {
                            menuTapCount = 0
                            status = "${decision.instruction}: Hareket bekleniyor"
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        else -> Unit
                    }
                } else {
                    registerInstructionMiss()
                }

                if (pitchDetected) {
                    menuTapCount = 0
                    status = buildString {
                        append("3D saha algılandı")
                        if (visual != null) {
                            append(" | Kale: ${visual.goalCandidates}")
                            append(" | Kaleci: ${visual.keeperCandidates}")
                        }
                        append(" | Talimat bekleniyor")
                    }
                    return@addOnSuccessListener
                }

                status = "Menü veya oyun talimatı bekleniyor"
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

    // REKLAM / ALTIN / YATIRIM / MAÇI BİTİR TUZAĞI FİLTRESİ
    private fun isBlockedButtonText(text: String): Boolean {
        return text.contains("FINISH MATCH") ||
            text.contains("MACI BITIR") ||
            text.contains("MAÇI BİTİR") ||
            text.contains("WATCH AD") ||
            text.contains("WATCH VIDEO") ||
            text.contains("WATCH") ||
            text.contains("FREE AD") ||
            text.contains("REWARD") ||
            text.contains("VIDEO") ||
            text.contains("SKIP AD") ||
            text.contains("SPONSOR") ||
            text.contains("15 GOLD") ||
            text.contains("GOLD") ||
            text.contains("INVEST") ||
            Regex("\\bAD\\b").containsMatchIn(text) ||
            Regex("\\bADS\\b").containsMatchIn(text)
    }

    // SONUÇ ÖĞRENME VE POZİSYON SIFIRLAMA
    private fun processResult(text: String) {
        val now = System.currentTimeMillis()

        val resultKey = when {
            text.contains("YOU LOST THE BALL") -> "YOU LOST THE BALL"
            text.contains("YOU MISSED IT") -> "YOU MISSED IT"
            text.contains("YOU KICKED THIN AIR") -> "YOU KICKED THIN AIR"
            text.contains("GOAL") -> "GOAL"
            else -> "UNKNOWN_RESULT"
        }

        if (resultKey != lastHandledResult) {
            when (resultKey) {
                "YOU LOST THE BALL" -> {
                    if (lastDribbleDirection < 0) {
                        leftDribbleLosses++
                        status = "Top kaybı: Sol çalım yönü başarısız kaydedildi"
                    } else if (lastDribbleDirection > 0) {
                        rightDribbleLosses++
                        status = "Top kaybı: Sağ çalım yönü başarısız kaydedildi"
                    } else {
                        status = "Top kaybı: Yön bilgisi bulunamadı"
                    }
                }
                "YOU MISSED IT" -> status = "Şut kaçtı: Sonraki pozisyon bekleniyor"
                "YOU KICKED THIN AIR" -> status = "Topa temas edilemedi: Sonraki pozisyon bekleniyor"
                "GOAL" -> status = "GOL! Onay butonu bekleniyor"
                else -> status = "Pozisyon sonucu algılandı"
            }

            lastHandledResult = resultKey
            Log.d("GolBot", "Yeni sonuç kaydedildi: $resultKey")
        }

        lastHandledResultTime = now
        resetActionTracking()
        lastDribbleDirection = 0
        lastDribblePrompt = ""
        lastDecision = ""
    }

    // MENÜ, KART VE GÜVENLİ KARAR OTOMASYONU
    private fun analyzeMenu(
        result: Text,
        bitmap: Bitmap,
        pitchDetected: Boolean,
        decision: GameDecision?
    ): Boolean {
        val allText = normalize(result.text)
        val candidates = mutableListOf<Pair<String, android.graphics.Rect>>()

        for (block in result.textBlocks) {
            for (line in block.lines) {
                val normalized = normalize(line.text)
                val bounds = line.boundingBox ?: continue

                if (normalized.isBlank()) continue
                if (isBlockedButtonText(normalized)) {
                    Log.d("GolBot", "Engellenen buton: $normalized")
                    continue
                }

                val allowed = allowedButton(normalized, allText)
                if (allowed != null) {
                    candidates.add(Pair(allowed, bounds))
                }
            }
        }

        if (candidates.isEmpty()) {
            return false
        }

        val now = System.currentTimeMillis()
        if (now - lastMenuTapTime < menuTapCooldown) {
            status = "Menü: Bekleme süresi"
            return true
        }

        if (menuTapCount >= maximumMenuTaps) {
            status = "Menü güvenlik sınırı: Otomatik tıklama durduruldu"
            return true
        }

        val sortedCandidates = candidates.sortedByDescending { (btn, _) ->
            when (btn) {
                "ACCEPT THE GOAL" -> 110
                "PLAY ON" -> 105
                "HIT THE BACK OF THE NET", "RUN WITH IT", "FINISH IT", "START" -> 95
                "ASK JON FOR THE BALL", "SHOOT AGAIN" -> 90
                "I M OUT" -> 88
                "END THE DAY", "NEXT DAY" -> 85
                "NEXT MATCH", "PLAY MATCH", "START MATCH" -> 80
                "CONTINUE" -> 75
                else -> 50
            }
        }

        val nonGreenAllowed = setOf(
            "ACCEPT THE GOAL",
            "PLAY ON",
            "END THE DAY",
            "NEXT DAY",
            "ASK JON FOR THE BALL",
            "SHOOT AGAIN",
            "HOLD HIS FOOT STRETCH IT",
            "GET THE REFEREE TO STOP PLAY",
            "MATCH DAY TOMORROW I LL STAY IN",
            "WELL COOK TOGETHER AT HOME",
            "COME TO THE MATCH WE LL MEET AFTER"
        )

        for ((buttonText, bounds) in sortedCandidates) {
            if (!nonGreenAllowed.contains(buttonText) && !isGreenButton(bitmap, bounds)) {
                Log.d("GolBot", "Yeşil düğme doğrulanmadı: $buttonText")
                continue
            }

            if (buttonText == lastTapText && now - lastTapTime < 2800L) {
                status = "Menü: Aynı seçeneğe tekrar basılmıyor"
                return true
            }

            val centerX = (bounds.left + bounds.right) / 2f
            val centerY = (bounds.top + bounds.bottom) / 2f

            val point = mapScreenshotPointToScreen(
                centerX,
                centerY,
                bitmap.width,
                bitmap.height
            ) ?: continue

            status = "Tıklanıyor: $buttonText"

            if (tap(point.x, point.y)) {
                lastMenuTapTime = now
                lastTapTime = now
                lastTapText = buttonText
                menuTapCount++
                resetActionTracking()
                status = "Tıklandı: $buttonText"
                Log.d("GolBot", status)
            } else {
                status = "Dokunuş gönderilemedi: $buttonText"
            }

            return true
        }

        return false
    }

    // EKRAN BAĞLAMINA GÖRE GÜVENLİ DÜĞME SEÇİMİ
    private fun allowedButton(button: String, allText: String): String? {
        if (isBlockedButtonText(button)) return null

        val matchResult = isMatchResultScreen(allText)
        val tutorial = allText.contains("TUTORIAL") || allText.contains("NEW SITUATION")
        val dayEnd = isDayEndScreen(allText)

        return when {
            button.contains("ACCEPT THE GOAL") || button.contains("ACCEPT GOAL") ->
                "ACCEPT THE GOAL"

            button == "PLAY ON" || (allText.contains("ONE MORE CHANCE") && button.contains("PLAY ON")) ->
                "PLAY ON"

            button.contains("HIT THE BACK OF THE NET") ->
                "HIT THE BACK OF THE NET"

            button.contains("RUN WITH IT") && allText.contains("KEY MOMENT") ->
                "RUN WITH IT"

            button == "FINISH IT" && allText.contains("KEY MOMENT") ->
                "FINISH IT"

            button == "START" && tutorial ->
                "START"

            button.contains("ASK JON FOR THE BALL") ->
                "ASK JON FOR THE BALL"

            button == "SHOOT AGAIN" ->
                "SHOOT AGAIN"

            button.contains("HOLD HIS FOOT") ->
                "HOLD HIS FOOT STRETCH IT"

            button.contains("I M OUT") ->
                "I M OUT"

            button.contains("MATCH DAY TOMORROW") ->
                "MATCH DAY TOMORROW I LL STAY IN"

            button.contains("COOK TOGETHER AT HOME") ->
                "WELL COOK TOGETHER AT HOME"

            button.contains("COME TO THE MATCH") ->
                "COME TO THE MATCH WE LL MEET AFTER"

            button.contains("END THE DAY") && dayEnd ->
                "END THE DAY"

            button == "NEXT DAY" ->
                "NEXT DAY"

            (button == "START MATCH" || button == "PLAY MATCH") && !matchResult ->
                button

            button == "NEXT MATCH" ->
                "NEXT MATCH"

            button == "CONTINUE MATCH" || button == "RESUME MATCH" || button == "RESUME" ->
                button

            button == "CONTINUE" ->
                "CONTINUE"

            else -> null
        }
    }

    private fun isMatchResultScreen(text: String): Boolean {
        return text.contains("FULL TIME") ||
            text.contains("MATCH RESULT") ||
            text.contains("MATCH OVER") ||
            text.contains("MATCH COMPLETE") ||
            text.contains("END OF MATCH") ||
            text.contains("FINAL SCORE") ||
            text.contains("VICTORY") ||
            text.contains("DEFEAT") ||
            text.contains("YOU WON") ||
            text.contains("YOU WIN") ||
            text.contains("YOU LOSE") ||
            text.contains("YOU LOST") ||
            text.contains("DRAW")
    }

    private fun isDayEndScreen(text: String): Boolean {
        return text.contains("DAY COMPLETE") ||
            text.contains("END OF DAY") ||
            text.contains("DAILY SUMMARY") ||
            text.contains("DAY SUMMARY") ||
            text.contains("WEEK") ||
            text.contains("NIGHT") ||
            Regex("\\b23[:.]\\d{2}\\b").containsMatchIn(text)
    }

    private fun isGreenButton(bitmap: Bitmap, bounds: android.graphics.Rect): Boolean {
        if (bitmap.width < 2 || bitmap.height < 2) return false

        val centerX = (bounds.left + bounds.right) / 2
        val centerY = (bounds.top + bounds.bottom) / 2

        val halfWidth = max(45, bounds.width() * 2)
        val halfHeight = max(22, bounds.height() * 2)

        val left = (centerX - halfWidth).coerceIn(0, bitmap.width - 1)
        val right = (centerX + halfWidth).coerceIn(left + 1, bitmap.width)
        val top = (centerY - halfHeight).coerceIn(0, bitmap.height - 1)
        val bottom = (centerY + halfHeight).coerceIn(top + 1, bitmap.height)

        var greenPixels = 0
        var checkedPixels = 0

        val stepX = max(1, (right - left) / 30)
        val stepY = max(1, (bottom - top) / 20)

        for (y in top until bottom step stepY) {
            for (x in left until right step stepX) {
                val pixel = bitmap.getPixel(x, y)
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)

                if (green > 65 && green > red * 1.15 && green > blue * 1.10) {
                    greenPixels++
                }
                checkedPixels++
            }
        }

        return checkedPixels > 0 && greenPixels.toDouble() / checkedPixels >= 0.12
    }

    // POZİSYON TANIMA
    private fun analyzeGameDecision(text: String): GameDecision? {
        return when {
            text.contains("YOU MISSED IT") ||
                text.contains("YOU KICKED THIN AIR") ||
                text.contains("YOU LOST THE BALL") ->
                GameDecision(PositionType.RESULT, "Pozisyon sonucu", "Sonuç kaydediliyor")

            text.contains("CHIP") || text.contains("LOB") || text.contains("KEEPER IS OUT") ->
                GameDecision(PositionType.CHIP_SHOT, "Aşırtma", "Yavaş kaydırmalı aşırtma vuruşu")

            text.contains("BICYCLE KICK") || text.contains("OVERHEAD KICK") || text.contains("VOLLEY") ->
                GameDecision(PositionType.BICYCLE_KICK, "Rövaşata / Havadan şut", "Zamanlamalı üst köşe vuruşu")

            text.contains("PENALTY") || text.contains("SHOOTOUT") ->
                GameDecision(PositionType.PENALTY, "Penaltı", "Kale ve kaleci köşe analizi")

            text.contains("FREE KICK") || text.contains("OVER THE WALL") || text.contains("BEND IT") ->
                GameDecision(PositionType.FREE_KICK, "Frikik", "Baraj üstü köşe şutu")

            text.contains("CENTRAL DRIBBLE") ||
                text.contains("WITH A DRIBBLE") ||
                text.contains("HOLD AND DRAG LEFT OR RIGHT") ||
                text.contains("BEAT YOUR MAN") ||
                text.contains("BEAT THE DEFENDER") ||
                text.contains("DRIBBLE THE BALL") ||
                text.contains("DRIBBLE") ||
                text.contains("IT S YOUR TURN") ->
                GameDecision(PositionType.DRIBBLE, "Çalım", "Çalım yön analizi")

            text.contains("SWIPE AT GOAL TO SHOOT") ||
                text.contains("TAKE THE PASS AND SHOOT") ||
                text.contains("PASS TO YOUR TEAMMATE") ->
                GameDecision(PositionType.PASS, "Pas/Şut", "Kaleye şut veya pas analizi")

            text.contains("CONTROL IT") || text.contains("CONTROL THE BALL") ->
                GameDecision(PositionType.CONTROL, "Top kontrolü", "Kontrol hareketi bekleniyor")

            text.contains("TIMING") || text.contains("TIME IT") || text.contains("TAP NOW") ->
                GameDecision(PositionType.TIMING, "Zamanlama", "Zamanlama vuruşu")

            text.contains("RUN WITH IT") ->
                GameDecision(PositionType.RUN, "Topla ilerle", "İlerleme yönü bekleniyor")

            text.contains("HIT IT FIRST TIME") ->
                GameDecision(PositionType.FIRST_TIME_SHOT, "İlk seferde şut", "Kale köşe şutu")

            text.contains("SWIPE TOWARDS GOAL") ||
                text.contains("SWIPE TOWARD THE GOAL") ||
                text.contains("TAP WHERE YOU WANT TO SHOOT") ||
                text.contains("TAKE THE SHOT") ||
                text.contains("HIT THE BACK OF THE NET") ->
                GameDecision(PositionType.NORMAL_SHOT, "Normal şut", "Kale ve kaleci analizi")

            else -> null
        }
    }

    private fun isExplicitShotInstruction(text: String): Boolean {
        return text.contains("SWIPE TOWARDS GOAL") ||
            text.contains("SWIPE TOWARD THE GOAL") ||
            text.contains("TAP WHERE YOU WANT TO SHOOT") ||
            text.contains("OR TAP WHERE YOU WANT TO SHOOT") ||
            text.contains("TAKE THE SHOT") ||
            text.contains("HIT THE BACK OF THE NET") ||
            text.contains("HIT IT FIRST TIME")
    }

    private fun analyzeKeeperProfile(text: String): KeeperProfile {
        val lowWeak =
            text.contains("LOW SHOTS TROUBLE HIM") ||
                text.contains("LOW SHOTS TROUBLE") ||
                text.contains("LOW SHOTS") ||
                text.contains("SHOTS ALONG THE GROUND") ||
                text.contains("GROUND SHOTS") ||
                text.contains("STRUGGLES WITH LOW")

        val highWeak =
            text.contains("HIGH SHOTS TROUBLE HIM") ||
                text.contains("HIGH SHOTS TROUBLE") ||
                text.contains("STRUGGLES WITH HIGH") ||
                text.contains("WEAK AGAINST HIGH SHOTS")

        val aerialStrong =
            text.contains("TAKES EVERYTHING IN THE AIR") ||
                text.contains("GOOD IN THE AIR") ||
                text.contains("STRONG IN THE AIR") ||
                text.contains("DOMINATES IN THE AIR")

        val aerialWeak =
            text.contains("WEAK IN THE AIR") ||
                text.contains("STRUGGLES WITH CROSSES") ||
                text.contains("POOR IN THE AIR")

        return KeeperProfile(lowWeak, highWeak, aerialStrong, aerialWeak)
    }

    // AŞIRTMA (YAVAŞ KAYDIRMA)
    private fun processChipShot(visual: VisualAnalysis?) {
        if (!isRunning || actionTriggered || visual == null) return
        val goal = visual.likelyGoalRegion ?: return

        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return

        val start = mapScreenshotPointToScreen(
            visual.screenshotWidth * 0.50f,
            visual.screenshotHeight * 0.72f,
            visual.screenshotWidth,
            visual.screenshotHeight
        ) ?: return

        val end = mapScreenshotPointToScreen(
            (goal.x + goal.width * 0.50f),
            (goal.y + goal.height * 0.18f),
            visual.screenshotWidth,
            visual.screenshotHeight
        ) ?: return

        actionTriggered = true
        lastAutoActionTime = now
        status = "Aşırtma gönderiliyor"

        if (!swipe(start.x, start.y, end.x, end.y, 620L)) {
            actionTriggered = false
        }
    }

    // RÖVAŞATA / ZAMANLAMALI VURUŞ
    private fun processBicycleKick(visual: VisualAnalysis?) {
        if (!isRunning || actionTriggered || visual == null) return

        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return

        val targetX = visual.shotTargetX
            ?: visual.likelyGoalRegion?.let { it.x + it.width * 0.72f }
            ?: return

        val targetY = visual.likelyGoalRegion?.let { it.y + it.height * 0.25f }
            ?: visual.shotTargetY
            ?: return

        val point = mapScreenshotPointToScreen(
            targetX,
            targetY,
            visual.screenshotWidth,
            visual.screenshotHeight
        ) ?: return

        actionTriggered = true
        lastAutoActionTime = now
        status = "Rövaşata vuruşu gönderiliyor"

        if (!tap(point.x, point.y)) {
            actionTriggered = false
        }
    }

    // ŞUT, PENALTI VE FRİKİK HEDEFLEME
    private fun processAutoShot(
        visual: VisualAnalysis?,
        text: String,
        isFreeKick: Boolean,
        isWindy: Boolean
    ) {
        instructionMisses = 0
        if (!isRunning || visual == null) return

        val goal = visual.likelyGoalRegion ?: run {
            resetStableTarget()
            status = "Şut: Kale bölgesi doğrulanamadı"
            return
        }

        val profile = analyzeKeeperProfile(text)
        var targetX = visual.shotTargetX ?: (goal.x + goal.width * 0.74f)

        if (isWindy) {
            val windShift = goal.width * 0.12f
            targetX = (targetX - windShift).coerceIn(goal.x + goal.width * 0.16f, goal.x + goal.width * 0.84f)
        }

        val targetY = when {
            profile.lowShotsWeak -> goal.y + goal.height * 0.78f
            profile.highShotsWeak -> goal.y + goal.height * 0.24f
            isFreeKick -> goal.y + goal.height * 0.28f
            else -> visual.shotTargetY ?: (goal.y + goal.height * 0.48f)
        }

        val oldX = previousTargetX
        val oldY = previousTargetY

        stableShotFrames = if (oldX != null && oldY != null && abs(targetX - oldX) + abs(targetY - oldY) <= targetStabilityLimit) {
            stableShotFrames + 1
        } else {
            1
        }

        previousTargetX = targetX
        previousTargetY = targetY

        if (actionTriggered || stableShotFrames < requiredStableFrames) return

        val now = System.currentTimeMillis()
        if (now - lastAutoActionTime < autoActionCooldown) return

        val point = mapScreenshotPointToScreen(
            targetX,
            targetY,
            visual.screenshotWidth,
            visual.screenshotHeight
        ) ?: return

        actionTriggered = true
        lastAutoActionTime = now

        status = when {
            isFreeKick -> "Frikik köşeye gönderiliyor"
            isWindy -> "Rüzgarlı penaltı gönderiliyor"
            profile.lowShotsWeak -> "Alçak köşeye şut gönderiliyor"
            profile.highShotsWeak -> "Yüksek köşeye şut gönderiliyor"
            else -> "Şut gönderiliyor"
        }

        if (!tap(point.x, point.y)) {
            actionTriggered = false
        }
    }

    // ÇALIM KARAR MOTORU
    private fun processDribble(bitmap: Bitmap, text: String) {
        if (!isRunning) return

        val hasActionPrompt =
            text.contains("CENTRAL DRIBBLE") ||
                text.contains("WITH A DRIBBLE") ||
                text.contains("HOLD AND DRAG LEFT OR RIGHT") ||
                text.contains("DRIBBLE THE BALL") ||
                text.contains("BEAT YOUR MAN") ||
                text.contains("BEAT THE DEFENDER") ||
                text.contains("SWIPE LEFT") ||
                text.contains("SWIPE RIGHT") ||
                text.contains("DRAG LEFT") ||
                text.contains("DRAG RIGHT")

        if (text.contains("IT S YOUR TURN") && !hasActionPrompt) return

        val prompt = if (text.contains("HOLD AND DRAG")) "HOLD AND DRAG" else "DRIBBLE"
        if (prompt != lastDribblePrompt) {
            lastDribblePrompt = prompt
            actionTriggered = false
        }

        if (actionTriggered) return

        val now = System.currentTimeMillis()
        if (now - lastDribbleTime < dribbleCooldown) return

        val direction = when {
            text.contains("SWIPE LEFT") || text.contains("DRAG LEFT") -> -1
            text.contains("SWIPE RIGHT") || text.contains("DRAG RIGHT") -> 1
            else -> chooseDribbleDirection(bitmap)
        }

        if (direction == 0) return

        val centerX = bitmap.width / 2f
        val centerY = bitmap.height * 0.70f
        val endX = centerX + direction * bitmap.width * 0.22f

        val pointStart = mapScreenshotPointToScreen(centerX, centerY, bitmap.width, bitmap.height) ?: return
        val pointEnd = mapScreenshotPointToScreen(endX, centerY, bitmap.width, bitmap.height) ?: return

        actionTriggered = true
        status = if (direction > 0) "Çalım: Sağa kaydırılıyor" else "Çalım: Sola kaydırılıyor"

        if (swipe(pointStart.x, pointStart.y, pointEnd.x, pointEnd.y, 480L)) {
            lastDribbleTime = now
            lastDribbleDirection = direction
            nextPreferredDirection = -direction
        } else {
            actionTriggered = false
        }
    }

    private fun chooseDribbleDirection(bitmap: Bitmap): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 100 || height < 100) return 0

        var leftGreen = 0
        var rightGreen = 0
        var leftChecked = 0
        var rightChecked = 0

        val startY = (height * 0.48f).toInt()
        val endY = (height * 0.82f).toInt()

        for (y in startY until endY step 8) {
            for (x in (width * 0.12f).toInt() until (width * 0.43f).toInt() step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) leftGreen++
                leftChecked++
            }
            for (x in (width * 0.57f).toInt() until (width * 0.88f).toInt() step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) rightGreen++
                rightChecked++
            }
        }

        if (leftChecked == 0 || rightChecked == 0) return 0

        val leftScore = (leftGreen.toDouble() / leftChecked) - leftDribbleLosses * 0.08
        val rightScore = (rightGreen.toDouble() / rightChecked) - rightDribbleLosses * 0.08

        if (abs(leftScore - rightScore) < 0.025) {
            return if (lastDribbleDirection != 0) -lastDribbleDirection else nextPreferredDirection
        }
        return if (rightScore > leftScore) 1 else -1
    }

    private fun registerInstructionMiss() {
        instructionMisses++
        if (instructionMisses >= 3) resetActionTracking()
    }

    private fun resetActionTracking() {
        stableShotFrames = 0
        previousTargetX = null
        previousTargetY = null
        actionTriggered = false
        instructionMisses = 0
    }

    private fun resetStableTarget() {
        stableShotFrames = 0
        previousTargetX = null
        previousTargetY = null
    }

    // OPENCV GÖRSEL ANALİZİ
    private fun analyzeVisualFrame(bitmap: Bitmap): VisualAnalysis? {
        val rgba = Mat()
        val hsv = Mat()
        val greenMask = Mat()
        val whiteMask = Mat()
        val upperWhiteMask = Mat()
        val personMask = Mat()
        val notGreenMask = Mat()
        val notWhiteMask = Mat()
        val hierarchy = Mat()
        val keeperHierarchy = Mat()

        val contours = ArrayList<MatOfPoint>()
        val keeperContours = ArrayList<MatOfPoint>()
        var goalRegion: Mat? = null

        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)

            Core.inRange(hsv, Scalar(30.0, 35.0, 35.0), Scalar(100.0, 255.0, 255.0), greenMask)
            val totalPixels = greenMask.rows() * greenMask.cols()
            val greenRatio = if (totalPixels > 0) Core.countNonZero(greenMask).toDouble() / totalPixels else 0.0

            Core.inRange(hsv, Scalar(0.0, 0.0, 170.0), Scalar(180.0, 75.0, 255.0), whiteMask)
            val upperHeight = (whiteMask.rows() * 0.78).toInt().coerceAtLeast(1)
            val upperRegion = whiteMask.submat(0, upperHeight, 0, whiteMask.cols())
            upperRegion.copyTo(upperWhiteMask)
            upperRegion.release()

            Imgproc.findContours(upperWhiteMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

            val candidates = contours.mapNotNull { contour ->
                if (Imgproc.contourArea(contour) < 35.0) return@mapNotNull null
                val rect = Imgproc.boundingRect(contour)
                if (rect.width < 3 || rect.height < 3) return@mapNotNull null
                rect
            }

            val goalCandidates = candidates.filter { rect ->
                val ratio = rect.width.toDouble() / rect.height
                rect.width >= bitmap.width * 0.08 &&
                    rect.height >= bitmap.height * 0.015 &&
                    ratio in 1.2..7.5 &&
                    rect.x + rect.width / 2 in (bitmap.width * 0.12).toInt()..(bitmap.width * 0.88).toInt()
            }

            val goal = goalCandidates.maxByOrNull { it.width.toLong() * it.height.toLong() }

            var keeper: Rect? = null
            var targetX: Float? = null
            var targetY: Float? = null
            var keeperCount = 0

            if (goal != null) {
                Core.inRange(hsv, Scalar(0.0, 45.0, 35.0), Scalar(180.0, 255.0, 245.0), personMask)
                Core.bitwise_not(greenMask, notGreenMask)
                Core.bitwise_and(personMask, notGreenMask, personMask)
                Core.bitwise_not(whiteMask, notWhiteMask)
                Core.bitwise_and(personMask, notWhiteMask, personMask)

                val left = goal.x.coerceIn(0, bitmap.width - 1)
                val top = goal.y.coerceIn(0, bitmap.height - 1)
                val right = (goal.x + goal.width).coerceIn(left + 1, bitmap.width)
                val bottom = (goal.y + goal.height).coerceIn(top + 1, bitmap.height)
                val safeRect = Rect(left, top, right - left, bottom - top)

                goalRegion = personMask.submat(safeRect)
                Imgproc.findContours(goalRegion, keeperContours, keeperHierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

                val possibleKeepers = keeperContours.mapNotNull { contour ->
                    if (Imgproc.contourArea(contour) < 20.0) return@mapNotNull null
                    val rect = Imgproc.boundingRect(contour)
                    val ratio = rect.width.toDouble() / rect.height
                    if (rect.height < goal.height * 0.12 || ratio !in 0.20..1.50) return@mapNotNull null
                    Rect(rect.x + safeRect.x, rect.y + safeRect.y, rect.width, rect.height)
                }

                keeperCount = possibleKeepers.size
                keeper = possibleKeepers.maxByOrNull { it.width.toLong() * it.height.toLong() }

                val goalCenter = goal.x + goal.width / 2.0
                targetX = if (keeper != null) {
                    val keeperCenter = keeper.x + keeper.width / 2.0
                    val targetRatio = if (keeperCenter < goalCenter) 0.76 else 0.24
                    (goal.x + goal.width * targetRatio).toFloat()
                } else {
                    (goal.x + goal.width * 0.74).toFloat()
                }
                targetY = (goal.y + goal.height * 0.48).toFloat()
            }

            return VisualAnalysis(
                greenRatio,
                candidates.size,
                goalCandidates.size,
                keeperCount,
                goal,
                keeper,
                targetX,
                targetY,
                bitmap.width,
                bitmap.height
            )
        } catch (e: Exception) {
            Log.e("GolBot", "OpenCV analiz hatası", e)
            return null
        } finally {
            goalRegion?.release()
            rgba.release()
            hsv.release()
            greenMask.release()
            whiteMask.release()
            upperWhiteMask.release()
            personMask.release()
            notGreenMask.release()
            notWhiteMask.release()
            hierarchy.release()
            keeperHierarchy.release()
            contours.forEach { it.release() }
            keeperContours.forEach { it.release() }
        }
    }

    private fun mapScreenshotPointToScreen(
        x: Float,
        y: Float,
        screenshotWidth: Int,
        screenshotHeight: Int
    ): ScreenPoint? {
        if (screenshotWidth <= 0 || screenshotHeight <= 0 || x < 0f || y < 0f || x >= screenshotWidth || y >= screenshotHeight) return null
        return try {
            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val displaySize = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(displaySize)
            val screenWidth = displaySize.x
            val screenHeight = displaySize.y
            if (screenWidth <= 0 || screenHeight <= 0) return null

            val mappedX = x * screenWidth.toFloat() / screenshotWidth
            val mappedY = y * screenHeight.toFloat() / screenshotHeight
            if (mappedX < 0f || mappedY < 0f || mappedX >= screenWidth || mappedY >= screenHeight) return null

            ScreenPoint(mappedX, mappedY, screenWidth, screenHeight)
        } catch (e: Exception) {
            Log.e("GolBot", "Koordinat hatası", e)
            null
        }
    }

    private fun showDecision(decision: GameDecision, visual: VisualAnalysis?) {
        val key = decision.type.name
        if (lastDecision != key) {
            Log.d("GolBot", "YENİ KARAR: ${decision.instruction} | Kale=${visual?.goalCandidates ?: 0} | Kaleci=${visual?.keeperCandidates ?: 0}")
            lastDecision = key
        }
    }

    private fun normalize(value: String): String {
        return value.uppercase()
            .replace(Regex("[^A-Z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun looksLikePitch(bitmap: Bitmap): Boolean {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return false
        var greenPixels = 0
        var checkedPixels = 0
        for (y in height / 5 until height * 4 / 5 step 8) {
            for (x in width / 10 until width * 9 / 10 step 8) {
                val p = bitmap.getPixel(x, y)
                if (Color.green(p) > 65 && Color.green(p) > Color.red(p) * 1.18 && Color.green(p) > Color.blue(p) * 1.08) greenPixels++
                checkedPixels++
            }
        }
        return checkedPixels > 0 && greenPixels.toFloat() / checkedPixels > 0.20f
    }

    private fun tap(x: Float, y: Float): Boolean {
        if (!isRunning) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
            .build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { Log.d("GolBot", "Dokunma tamamlandı") }
            override fun onCancelled(gestureDescription: GestureDescription) { Log.e("GolBot", "Dokunma iptal edildi") }
        }, null)
    }

    private fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, duration: Long): Boolean {
        if (!isRunning) return false
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { Log.d("GolBot", "Kaydırma tamamlandı") }
            override fun onCancelled(gestureDescription: GestureDescription) { Log.e("GolBot", "Kaydırma iptal edildi") }
        }, null)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {
        stopBot()
        if (instance === this) instance = null
        recognizer.close()
        screenshotExecutor.shutdownNow()
        super.onDestroy()
    }
}
