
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

    private val menuTapCooldown = 2200L
    private val maximumMenuTaps = 12

    private var stableShotFrames = 0
    private var previousTargetX: Float? = null
    private var previousTargetY: Float? = null

    private var actionTriggered = false
    private var instructionMisses = 0
    private var lastAutoActionTime = 0L

    private val requiredStableFrames = 3
    private val targetStabilityLimit = 24f
    private val autoActionCooldown = 5000L

    // ÇALIM ÖĞRENME SİSTEMİ

    private var lastDribbleTime = 0L
    private val dribbleCooldown = 4500L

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
                status = "Android sürümü desteklenmiyor"
            }

            handler.postDelayed(this, 900L)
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

        val visual = if (openCvReady) {
            analyzeVisualFrame(bitmap)
        } else {
            null
        }

        val pitchDetected = visual?.greenRatio?.let {
            it > 0.20
        } ?: looksLikePitch(bitmap)

        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (!isRunning) return@addOnSuccessListener

                val text = normalize(result.text)

                // Her maçta rakip adı değişebilir.
                // Kararlar takım adına değil, ekran talimatlarına göre verilir.
                val decision = analyzeGameDecision(text)

                if (
                    analyzeMenu(
                        result,
                        bitmap,
                        pitchDetected,
                        decision
                    )
                ) {
                    return@addOnSuccessListener
                }

                // OCR bir karede metni kaçırdı diye sonuç kilidini hemen kaldırma.
                if (
                    decision?.type != PositionType.RESULT &&
                    System.currentTimeMillis() - lastHandledResultTime > 3000L
                ) {
                    lastHandledResult = ""
                    lastHandledResultTime = 0L
                }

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

                        PositionType.NORMAL_SHOT,
                        PositionType.FIRST_TIME_SHOT,
                        PositionType.PENALTY,
                        PositionType.FREE_KICK -> {
                            menuTapCount = 0

                            if (isExplicitShotInstruction(text)) {
                                processAutoShot(visual, text)
                            } else {
                                registerInstructionMiss()
                                status = "Şut: Açık vuruş talimatı bekleniyor"
                            }

                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.BICYCLE_KICK -> {
                            menuTapCount = 0
                            status = "Rövaşata: Zamanlama göstergesi analiz edilmeli"
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.PASS -> {
                            menuTapCount = 0
                            status = "Pas: Takım arkadaşı konumu bekleniyor"
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.CONTROL -> {
                            menuTapCount = 0
                            status = "Top kontrolü: Hareket talimatı bekleniyor"
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.TIMING -> {
                            menuTapCount = 0
                            status = "Zamanlama: Gösterge analiz edilmeli"
                            showDecision(decision, visual)
                            return@addOnSuccessListener
                        }

                        PositionType.RUN -> {
                            menuTapCount = 0
                            status = "Koşu: İlerleme yönü analiz edilmeli"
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
                            append(" | Beyaz aday: ${visual.whiteCandidates}")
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

    // SONUÇ ÖĞRENME VE POZİSYON SIFIRLAMA

    private fun processResult(text: String) {
        val now = System.currentTimeMillis()

        val resultKey = when {
            text.contains("YOU LOST THE BALL") -> "YOU LOST THE BALL"
            text.contains("YOU MISSED IT") -> "YOU MISSED IT"
            text.contains("YOU KICKED THIN AIR") -> "YOU KICKED THIN AIR"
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

                    Log.d(
                        "GolBot",
                        "Çalım kayıpları: Sol=$leftDribbleLosses Sağ=$rightDribbleLosses"
                    )
                }

                "YOU MISSED IT" -> {
                    status = "Şut kaçtı: Sonraki pozisyon bekleniyor"
                }

                "YOU KICKED THIN AIR" -> {
                    status = "Topa temas edilemedi: Sonraki pozisyon bekleniyor"
                }

                else -> {
                    status = "Pozisyon sonucu algılandı"
                }
            }

            lastHandledResult = resultKey
            Log.d("GolBot", "Yeni sonuç kaydedildi: $resultKey")
        }

        // Sonuç ekranda kaldığı sürece kilit süresi yenilenir.
        lastHandledResultTime = now

        resetActionTracking()
        lastDribbleDirection = 0
        lastDribblePrompt = ""
        lastDecision = ""

        Log.d("GolBot", "Pozisyon kapatıldı, yeni pozisyon bekleniyor")
    }

    // MENÜ VE ÖĞRETİCİ OTOMASYONU

    private fun analyzeMenu(
        result: Text,
        bitmap: Bitmap,
        pitchDetected: Boolean,
        decision: GameDecision?
    ): Boolean {

        val allText = normalize(result.text)

        val tutorialVisible =
            allText.contains("DONT SHOW THIS TUTORIAL AGAIN") ||
            allText.contains("SHOW THIS TUTORIAL AGAIN") ||
            allText.contains("TUTORIAL")

        // Oyun talimatları menü değildir.
        if (
            decision != null &&
            decision.type != PositionType.RESULT
        ) {
            return false
        }

        val candidates =
            mutableListOf<Pair<String, android.graphics.Rect>>()

        for (block in result.textBlocks) {
            for (line in block.lines) {
                val normalized = normalize(line.text)
                val bounds = line.boundingBox ?: continue

                if (normalized.isBlank()) continue

                val allowed = allowedButton(
                    normalized,
                    allText,
                    pitchDetected
                )

                if (allowed != null) {
                    candidates.add(Pair(allowed, bounds))
                }
            }
        }

        if (candidates.isEmpty()) {
            if (tutorialVisible) {
                status = "Öğretici penceresi algılandı: Güvenli devam düğmesi bekleniyor"
                return true
            }

            return false
        }

        val now = System.currentTimeMillis()

        if (now - lastMenuTapTime < menuTapCooldown) {
            status = "Menü: Dokunma bekleme süresi"
            return true
        }

        // Sınırsız otomatik menü tıklamasını önle.
        if (menuTapCount >= maximumMenuTaps) {
            status = "Menü güvenlik sınırı: Otomatik tıklama durduruldu"
            return true
        }

        for ((buttonText, bounds) in candidates) {

            // Maç içindeyken maçtan çıkış veya menü ilerletme yapılmaz.
            if (isActiveMatchScreen(allText)) {
                if (buttonText != "ACCEPT THE GOAL") {
                    continue
                }
            }

            if (buttonText == "ACCEPT THE GOAL" && !pitchDetected) {
                continue
            }

            if (!isGreenButton(bitmap, bounds)) {
                Log.d("GolBot", "Yeşil düğme doğrulanmadı: $buttonText")
                continue
            }

            if (
                buttonText == lastTapText &&
                now - lastTapTime < 4000L
            ) {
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
            )

            if (point == null) {
                status = "Menü: Koordinat doğrulanamadı"
                return true
            }

            status = "Menü tıklanıyor: $buttonText"

            if (tap(point.x, point.y)) {
                lastMenuTapTime = now
                lastTapTime = now
                lastTapText = buttonText
                menuTapCount++

                status = "Menü tıklandı: $buttonText"
                Log.d("GolBot", status)
            } else {
                status = "Menü dokunuşu gönderilemedi"
            }

            return true
        }

        if (tutorialVisible) {
            status = "Öğretici algılandı: Güvenli yeşil düğme bulunamadı"
            return true
        }

        return false
    }

    // EKRAN BAĞLAMINA GÖRE GÜVENLİ DÜĞME SEÇİMİ

    private fun allowedButton(
        button: String,
        allText: String,
        pitchDetected: Boolean
    ): String? {

        val activeMatch = isActiveMatchScreen(allText)
        val matchResult = isMatchResultScreen(allText)
        val dayEnd = isDayEndScreen(allText)
        val nextDayContext = isNextDayScreen(allText)
        val tutorial = allText.contains("TUTORIAL")

        return when (button) {

            "ACCEPT THE GOAL" -> {
                if (
                    pitchDetected &&
                    allText.contains("GOAL") &&
                    !allText.contains("FINISH MATCH")
                ) "ACCEPT THE GOAL" else null
            }

            "START MATCH",
            "PLAY MATCH" -> {
                if (
                    !activeMatch &&
                    !matchResult &&
                    (
                        allText.contains("MATCH PREVIEW") ||
                        allText.contains("UPCOMING MATCH") ||
                        allText.contains("MATCH DAY") ||
                        allText.contains("FORMATION") ||
                        allText.contains("KICK OFF") ||
                        allText.contains("OPPONENT")
                    )
                ) button else null
            }

            "NEXT MATCH" -> {
                if (!activeMatch && matchResult) "NEXT MATCH" else null
            }

            "CONTINUE MATCH",
            "RESUME MATCH",
            "RESUME" -> {
                if (
                    !activeMatch &&
                    (
                        allText.contains("PAUSED") ||
                        allText.contains("GAME PAUSED") ||
                        allText.contains("MATCH PAUSED")
                    )
                ) button else null
            }

            "CONTINUE" -> {
                if (
                    !activeMatch &&
                    (
                        tutorial ||
                        matchResult ||
                        allText.contains("YOU MISSED IT") ||
                        allText.contains("YOU LOST THE BALL") ||
                        allText.contains("YOU KICKED THIN AIR") ||
                        allText.contains("POSITION COMPLETE") ||
                        allText.contains("CHANCE OVER")
                    )
                ) "CONTINUE" else null
            }

            "PLAY ON" -> {
                if (
                    !activeMatch &&
                    (
                        allText.contains("15 GOLD") ||
                        allText.contains("15 COINS")
                    )
                ) "PLAY ON" else null
            }

            "END THE DAY" -> {
                if (!activeMatch && dayEnd) "END THE DAY" else null
            }

            "NEXT DAY" -> {
                if (!activeMatch && nextDayContext) "NEXT DAY" else null
            }

            else -> null
        }
    }

    private fun isActiveMatchScreen(text: String): Boolean {
        if (
            text.contains("FINISH MATCH") ||
            text.contains("KEY MOMENT") ||
            text.contains("ONE ON ONE") ||
            text.contains("HIT THE BACK OF THE NET") ||
            text.contains("HIT IT FIRST TIME") ||
            text.contains("RUN WITH IT") ||
            text.contains("DRIBBLE THE BALL") ||
            text.contains("WITH A DRIBBLE") ||
            text.contains("IT S YOUR TURN") ||
            text.contains("SWIPE TOWARDS GOAL") ||
            text.contains("SWIPE TOWARD THE GOAL") ||
            text.contains("TAKE THE SHOT")
        ) {
            return true
        }

        val hasScore = Regex("\\b\\d+\\s*[-:]\\s*\\d+\\b")
            .containsMatchIn(text)

        val hasMatchClock =
            text.contains("MINUTE") ||
            Regex("\\b\\d{1,2}\\s*MIN\\b").containsMatchIn(text)

        return hasScore && hasMatchClock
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
            text.contains("PHONE") ||
            Regex("\\b23[:.]\\d{2}\\b").containsMatchIn(text)
    }

    private fun isNextDayScreen(text: String): Boolean {
        return text.contains("DAY COMPLETE") ||
            text.contains("END OF DAY") ||
            text.contains("DAILY SUMMARY") ||
            text.contains("DAY SUMMARY") ||
            text.contains("NEW DAY") ||
            text.contains("DAY OVER")
    }

    private fun isGreenButton(
        bitmap: Bitmap,
        bounds: android.graphics.Rect
    ): Boolean {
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

                if (
                    green > 65 &&
                    green > red * 1.15 &&
                    green > blue * 1.10
                ) {
                    greenPixels++
                }

                checkedPixels++
            }
        }

        if (checkedPixels == 0) return false

        return greenPixels.toDouble() / checkedPixels >= 0.12
    }

    // POZİSYON TANIMA

    private fun analyzeGameDecision(text: String): GameDecision? {
        return when {

            text.contains("YOU MISSED IT") ||
                text.contains("YOU KICKED THIN AIR") ||
                text.contains("YOU LOST THE BALL") ->
                GameDecision(
                    PositionType.RESULT,
                    "Pozisyon sonucu",
                    "Sonuç kaydediliyor ve yeni pozisyon bekleniyor"
                )

            text.contains("BICYCLE KICK") ||
                text.contains("OVERHEAD KICK") ->
                GameDecision(
                    PositionType.BICYCLE_KICK,
                    "Rövaşata",
                    "Zamanlama göstergesi gerekli"
                )

            text.contains("PENALTY") ->
                GameDecision(
                    PositionType.PENALTY,
                    "Penaltı",
                    "Kaleci ve kale analizi gerekli"
                )

            text.contains("FREE KICK") ->
                GameDecision(
                    PositionType.FREE_KICK,
                    "Frikik",
                    "Baraj ve kaleci analizi gerekli"
                )

            text.contains("WITH A DRIBBLE") ||
                text.contains("HOLD AND DRAG LEFT OR RIGHT") ||
                text.contains("BEAT YOUR MAN") ||
                text.contains("BEAT THE DEFENDER") ||
                text.contains("DRIBBLE THE BALL") ||
                text.contains("DRIBBLE") ||
                text.contains("IT S YOUR TURN") ->
                GameDecision(
                    PositionType.DRIBBLE,
                    "Çalım",
                    "Çalım talimatı ve yön analizi"
                )

            text.contains("TAKE THE PASS AND SHOOT") ||
                text.contains("PASS TO YOUR TEAMMATE") ||
                text.contains("SWIPE AT GOAL TO SHOOT TAP OR SWIPE TO YOUR TEAMMATE") ->
                GameDecision(
                    PositionType.PASS,
                    "Pas",
                    "Takım arkadaşı konumu gerekli"
                )

            text.contains("CONTROL IT") ||
                text.contains("CONTROL THE BALL") ->
                GameDecision(
                    PositionType.CONTROL,
                    "Top kontrolü",
                    "Kontrol hareketi gerekli"
                )

            text.contains("TIMING") ||
                text.contains("TIME IT") ->
                GameDecision(
                    PositionType.TIMING,
                    "Zamanlama",
                    "Gösterge analizi gerekli"
                )

            text.contains("RUN WITH IT") ->
                GameDecision(
                    PositionType.RUN,
                    "Topla ilerle",
                    "İlerleme yönü gerekli"
                )

            text.contains("HIT IT FIRST TIME") ->
                GameDecision(
                    PositionType.FIRST_TIME_SHOT,
                    "İlk seferde şut",
                    "Kale ve kaleci analizi gerekli"
                )

            text.contains("SWIPE TOWARDS GOAL") ||
                text.contains("SWIPE TOWARD THE GOAL") ||
                text.contains("TAP WHERE YOU WANT TO SHOOT") ||
                text.contains("TAKE THE SHOT") ||
                text.contains("FINISH IT") ||
                text.contains("HIT THE BACK OF THE NET") ->
                GameDecision(
                    PositionType.NORMAL_SHOT,
                    "Normal şut",
                    "Kale ve kaleci analizi gerekli"
                )

            else -> null
        }
    }

    // ŞUT TALİMATI

    private fun isExplicitShotInstruction(text: String): Boolean {
        return text.contains("SWIPE TOWARDS GOAL") ||
            text.contains("SWIPE TOWARD THE GOAL") ||
            text.contains("TAP WHERE YOU WANT TO SHOOT") ||
            text.contains("OR TAP WHERE YOU WANT TO SHOOT") ||
            text.contains("TAKE THE SHOT") ||
            text.contains("FINISH IT") ||
            text.contains("HIT THE BACK OF THE NET") ||
            text.contains("HIT IT FIRST TIME")
    }

    // RAKİP KALECİSİNİN ZAYIFLIKLARINI METİNDEN ÖĞREN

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

        return KeeperProfile(
            lowShotsWeak = lowWeak,
            highShotsWeak = highWeak,
            aerialStrong = aerialStrong,
            aerialWeak = aerialWeak
        )
    }

    // ŞUT VE KALE HEDEFİ

    private fun processAutoShot(
        visual: VisualAnalysis?,
        text: String
    ) {
        instructionMisses = 0

        if (!isRunning) return

        if (visual == null) {
            resetStableTarget()
            status = "Şut: Görsel analiz bekleniyor"
            return
        }

        val goal = visual.likelyGoalRegion

        if (
            goal == null ||
            visual.likelyKeeperRegion == null ||
            visual.keeperCandidates <= 0 ||
            visual.shotTargetX == null
        ) {
            resetStableTarget()
            status = "Şut: Kale veya kaleci doğrulanamadı"
            return
        }

        val profile = analyzeKeeperProfile(text)

        // Kalecinin zayıflığı bu maçın OCR metninden çıkarılır.
        // Rakip takım adına veya belirli bir maça bağlı değildir.
        val targetX = visual.shotTargetX

        val targetY = when {
            profile.lowShotsWeak -> {
                Log.d("GolBot", "Kaleci analizi: Alçak şut zayıflığı bulundu")
                goal.y + goal.height * 0.78f
            }

            profile.highShotsWeak -> {
                Log.d("GolBot", "Kaleci analizi: Yüksek şut zayıflığı bulundu")
                goal.y + goal.height * 0.22f
            }

            else -> visual.shotTargetY
        } ?: run {
            resetStableTarget()
            status = "Şut: Hedef hesaplanamadı"
            return
        }

        val oldX = previousTargetX
        val oldY = previousTargetY

        if (oldX == null || oldY == null) {
            stableShotFrames = 1
        } else {
            val movement = abs(targetX - oldX) + abs(targetY - oldY)

            stableShotFrames = if (movement <= targetStabilityLimit) {
                stableShotFrames + 1
            } else {
                1
            }
        }

        previousTargetX = targetX
        previousTargetY = targetY

        if (actionTriggered) {
            status = "Şut: Bu talimat için hareket gönderildi"
            return
        }

        if (stableShotFrames < requiredStableFrames) {
            status = "Şut hedefi doğrulanıyor $stableShotFrames/$requiredStableFrames"
            return
        }

        val now = System.currentTimeMillis()

        if (now - lastAutoActionTime < autoActionCooldown) {
            status = "Şut: Güvenlik bekleme süresi"
            return
        }

        val point = mapScreenshotPointToScreen(
            targetX,
            targetY,
            visual.screenshotWidth,
            visual.screenshotHeight
        )

        if (point == null) {
            status = "Şut: Koordinat doğrulanamadı"
            return
        }

        actionTriggered = true
        lastAutoActionTime = now

        status = when {
            profile.lowShotsWeak ->
                "Kaleci alçak şutlarda zayıf: Alçak hedefe şut gönderiliyor"

            profile.highShotsWeak ->
                "Kaleci yüksek şutlarda zayıf: Yüksek hedefe şut gönderiliyor"

            else ->
                "Şut dokunuşu gönderiliyor"
        }

        if (!tap(point.x, point.y)) {
            actionTriggered = false
            status = "Şut dokunuşu gönderilemedi"
        }
    }

    // ÇALIM KARAR MOTORU

    private fun processDribble(bitmap: Bitmap, text: String) {
        if (!isRunning) return

        // "IT'S YOUR TURN" tek başına sonuç değildir.
        // Gerçek hareket talimatı gelmediyse bekle.
        val hasActionPrompt =
            text.contains("WITH A DRIBBLE") ||
            text.contains("HOLD AND DRAG LEFT OR RIGHT") ||
            text.contains("DRIBBLE THE BALL") ||
            text.contains("BEAT YOUR MAN") ||
            text.contains("BEAT THE DEFENDER") ||
            text.contains("SWIPE LEFT") ||
            text.contains("SWIPE RIGHT") ||
            text.contains("DRAG LEFT") ||
            text.contains("DRAG RIGHT")

        if (
            text.contains("IT S YOUR TURN") &&
            !hasActionPrompt
        ) {
            status = "Çalım sırası geldi: Hareket talimatı bekleniyor"
            return
        }

        val prompt = when {
            text.contains("HOLD AND DRAG LEFT OR RIGHT") ->
                "HOLD AND DRAG LEFT OR RIGHT"

            text.contains("WITH A DRIBBLE") ->
                "WITH A DRIBBLE"

            text.contains("DRIBBLE THE BALL") ->
                "DRIBBLE THE BALL"

            text.contains("BEAT YOUR MAN") ->
                "BEAT YOUR MAN"

            text.contains("BEAT THE DEFENDER") ->
                "BEAT THE DEFENDER"

            text.contains("SWIPE LEFT") ->
                "SWIPE LEFT"

            text.contains("SWIPE RIGHT") ->
                "SWIPE RIGHT"

            else -> "DRIBBLE"
        }

        if (prompt != lastDribblePrompt) {
            lastDribblePrompt = prompt
            actionTriggered = false
        }

        if (actionTriggered) {
            status = "Çalım: Bu talimat için hareket zaten gönderildi"
            return
        }

        val now = System.currentTimeMillis()

        if (now - lastDribbleTime < dribbleCooldown) {
            status = "Çalım: Bekleme süresi"
            return
        }

        val direction = when {
            text.contains("SWIPE LEFT") -> -1
            text.contains("SWIPE RIGHT") -> 1
            text.contains("DRAG LEFT") -> -1
            text.contains("DRAG RIGHT") -> 1
            else -> chooseDribbleDirection(bitmap)
        }

        if (direction == 0) {
            status = "Çalım: Yön güvenilir biçimde seçilemedi"
            return
        }

        val centerX = bitmap.width / 2f
        val centerY = bitmap.height * 0.70f

        val startX = centerX
        val endX = centerX + direction * bitmap.width * 0.22f

        val pointStart = mapScreenshotPointToScreen(
            startX,
            centerY,
            bitmap.width,
            bitmap.height
        )

        val pointEnd = mapScreenshotPointToScreen(
            endX,
            centerY,
            bitmap.width,
            bitmap.height
        )

        if (pointStart == null || pointEnd == null) {
            status = "Çalım: Koordinat doğrulanamadı"
            return
        }

        actionTriggered = true

        status = if (direction > 0) {
            "Çalım: Sağa kaydırılıyor"
        } else {
            "Çalım: Sola kaydırılıyor"
        }

        val accepted = swipe(
            pointStart.x,
            pointStart.y,
            pointEnd.x,
            pointEnd.y,
            550L
        )

        if (accepted) {
            lastDribbleTime = now
            lastDribbleDirection = direction
            nextPreferredDirection = -direction

            Log.d(
                "GolBot",
                "Çalım gönderildi: ${if (direction > 0) "SAĞ" else "SOL"}"
            )
        } else {
            actionTriggered = false
            status = "Çalım hareketi gönderilemedi"
        }
    }

    // SAĞ-SOL SEÇİMİ VE ÖĞRENME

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

        val leftStart = (width * 0.12f).toInt()
        val leftEnd = (width * 0.43f).toInt()
        val rightStart = (width * 0.57f).toInt()
        val rightEnd = (width * 0.88f).toInt()

        for (y in startY until endY step 8) {
            for (x in leftStart until leftEnd step 8) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                if (g > 65 && g > r * 1.18 && g > b * 1.08) {
                    leftGreen++
                }

                leftChecked++
            }

            for (x in rightStart until rightEnd step 8) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                if (g > 65 && g > r * 1.18 && g > b * 1.08) {
                    rightGreen++
                }

                rightChecked++
            }
        }

        if (leftChecked == 0 || rightChecked == 0) return 0

        val leftRatio = leftGreen.toDouble() / leftChecked
        val rightRatio = rightGreen.toDouble() / rightChecked

        val leftScore = leftRatio - leftDribbleLosses * 0.08
        val rightScore = rightRatio - rightDribbleLosses * 0.08

        Log.d(
            "GolBot",
            "Çalım analizi: Sol=$leftRatio Sağ=$rightRatio " +
                "Sol kayıp=$leftDribbleLosses Sağ kayıp=$rightDribbleLosses"
        )

        val difference = leftScore - rightScore

        if (abs(difference) < 0.025) {
            return if (lastDribbleDirection != 0) {
                -lastDribbleDirection
            } else {
                nextPreferredDirection
            }
        }

        return if (rightScore > leftScore) 1 else -1
    }

    // TALİMAT TAKİBİ

    private fun registerInstructionMiss() {
        instructionMisses++

        if (instructionMisses >= 3) {
            resetActionTracking()
        }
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

    // OPEN CV GÖRSEL ANALİZİ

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

            Imgproc.cvtColor(
                rgba,
                hsv,
                Imgproc.COLOR_RGB2HSV
            )

            Core.inRange(
                hsv,
                Scalar(30.0, 35.0, 35.0),
                Scalar(100.0, 255.0, 255.0),
                greenMask
            )

            val totalPixels = greenMask.rows() * greenMask.cols()
            val greenPixels = Core.countNonZero(greenMask)

            val greenRatio = if (totalPixels > 0) {
                greenPixels.toDouble() / totalPixels
            } else {
                0.0
            }

            Core.inRange(
                hsv,
                Scalar(0.0, 0.0, 170.0),
                Scalar(180.0, 75.0, 255.0),
                whiteMask
            )

            val upperHeight =
                (whiteMask.rows() * 0.80).toInt().coerceAtLeast(1)

            val upperRegion = whiteMask.submat(
                0,
                upperHeight,
                0,
                whiteMask.cols()
            )

            upperRegion.copyTo(upperWhiteMask)
            upperRegion.release()

            Imgproc.findContours(
                upperWhiteMask,
                contours,
                hierarchy,
                Imgproc.RETR_EXTERNAL,
                Imgproc.CHAIN_APPROX_SIMPLE
            )

            val candidates = contours.mapNotNull { contour ->
                val area = Imgproc.contourArea(contour)
                if (area < 35.0) return@mapNotNull null

                val rect = Imgproc.boundingRect(contour)

                if (rect.width < 3 || rect.height < 3) {
                    return@mapNotNull null
                }

                rect
            }

            val goalCandidates = candidates.filter { rect ->
                val ratio = rect.width.toDouble() / rect.height

                rect.width >= bitmap.width * 0.035 &&
                    rect.height >= bitmap.height * 0.012 &&
                    ratio in 1.15..8.0 &&
                    rect.x + rect.width / 2 in
                    (bitmap.width * 0.10).toInt()..
                    (bitmap.width * 0.90).toInt()
            }

            val goal = goalCandidates.maxByOrNull {
                it.width.toLong() * it.height.toLong()
            }

            var keeper: Rect? = null
            var targetX: Float? = null
            var targetY: Float? = null
            var keeperCount = 0

            if (goal != null) {
                Core.inRange(
                    hsv,
                    Scalar(0.0, 45.0, 35.0),
                    Scalar(180.0, 255.0, 245.0),
                    personMask
                )

                Core.bitwise_not(
                    greenMask,
                    notGreenMask
                )

                Core.bitwise_and(
                    personMask,
                    notGreenMask,
                    personMask
                )

                Core.bitwise_not(
                    whiteMask,
                    notWhiteMask
                )

                Core.bitwise_and(
                    personMask,
                    notWhiteMask,
                    personMask
                )

                val left = goal.x.coerceIn(0, bitmap.width - 1)
                val top = goal.y.coerceIn(0, bitmap.height - 1)

                val right = (goal.x + goal.width)
                    .coerceIn(left + 1, bitmap.width)

                val bottom = (goal.y + goal.height)
                    .coerceIn(top + 1, bitmap.height)

                val safeRect = Rect(
                    left,
                    top,
                    right - left,
                    bottom - top
                )

                goalRegion = personMask.submat(safeRect)

                Imgproc.findContours(
                    goalRegion,
                    keeperContours,
                    keeperHierarchy,
                    Imgproc.RETR_EXTERNAL,
                    Imgproc.CHAIN_APPROX_SIMPLE
                )

                val possibleKeepers = keeperContours.mapNotNull { contour ->
                    val area = Imgproc.contourArea(contour)
                    if (area < 20.0) return@mapNotNull null

                    val rect = Imgproc.boundingRect(contour)
                    val ratio = rect.width.toDouble() / rect.height

                    if (
                        rect.height < goal.height * 0.10 ||
                        ratio !in 0.20..1.50
                    ) {
                        return@mapNotNull null
                    }

                    Rect(
                        rect.x + safeRect.x,
                        rect.y + safeRect.y,
                        rect.width,
                        rect.height
                    )
                }

                keeperCount = possibleKeepers.size

                keeper = possibleKeepers.maxByOrNull {
                    it.width.toLong() * it.height.toLong()
                }

                if (keeper != null) {
                    val goalCenter = goal.x + goal.width / 2.0
                    val keeperCenter = keeper!!.x + keeper!!.width / 2.0

                    val targetRatio = if (keeperCenter < goalCenter) {
                        0.75
                    } else {
                        0.25
                    }

                    targetX = (goal.x + goal.width * targetRatio).toFloat()
                    targetY = (goal.y + goal.height * 0.50).toFloat()
                }
            }

            Log.d(
                "GolBot",
                "Görüntü: Yeşil=$greenRatio Beyaz=${candidates.size} " +
                    "Kale=${goalCandidates.size} Kaleci=$keeperCount"
            )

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

    // KOORDİNAT EŞLEŞTİRME

    private fun mapScreenshotPointToScreen(
        x: Float,
        y: Float,
        screenshotWidth: Int,
        screenshotHeight: Int
    ): ScreenPoint? {

        if (
            screenshotWidth <= 0 ||
            screenshotHeight <= 0 ||
            x < 0f ||
            y < 0f ||
            x >= screenshotWidth ||
            y >= screenshotHeight
        ) {
            return null
        }

        return try {
            val windowManager =
                getSystemService(WINDOW_SERVICE) as WindowManager

            val displaySize = Point()

            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(displaySize)

            val screenWidth = displaySize.x
            val screenHeight = displaySize.y

            if (screenWidth <= 0 || screenHeight <= 0) {
                return null
            }

            val screenshotRatio =
                screenshotWidth.toFloat() / screenshotHeight

            val screenRatio =
                screenWidth.toFloat() / screenHeight

            if (abs(screenshotRatio - screenRatio) > 0.03f) {
                Log.w("GolBot", "Ekran oranı uyuşmuyor")
                return null
            }

            val mappedX =
                x * screenWidth.toFloat() / screenshotWidth

            val mappedY =
                y * screenHeight.toFloat() / screenshotHeight

            if (
                mappedX < 0f ||
                mappedY < 0f ||
                mappedX >= screenWidth ||
                mappedY >= screenHeight
            ) {
                return null
            }

            ScreenPoint(
                mappedX,
                mappedY,
                screenWidth,
                screenHeight
            )

        } catch (e: Exception) {
            Log.e("GolBot", "Koordinat hatası", e)
            null
        }
    }

    // POZİSYON DURUMU

    private fun showDecision(
        decision: GameDecision,
        visual: VisualAnalysis?
    ) {
        val key = decision.type.name

        val message = buildString {
            append("Pozisyon: ${decision.instruction} | ${decision.action}")

            if (visual != null) {
                append(" | Kale: ${visual.goalCandidates}")
                append(" | Kaleci: ${visual.keeperCandidates}")
            }
        }

        // Burada status yeniden yazılmaz.
        // Böylece processAutoShot/processDribble mesajları kaybolmaz.
        if (lastDecision != key) {
            Log.d("GolBot", "YENİ KARAR: $message")
            lastDecision = key
        }
    }

    // METİN NORMALLEŞTİRME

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

        for (y in height / 5 until height * 4 / 5 step 8) {
            for (x in width / 10 until width * 9 / 10 step 8) {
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

        return greenPixels.toFloat() / checkedPixels > 0.20f
    }

    // DOKUNMA

    private fun tap(x: Float, y: Float): Boolean {
        if (!isRunning) return false

        val path = Path().apply {
            moveTo(x, y)
        }

        val gesture = GestureDescription.Builder()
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

    // BASILI TUTARAK KAYDIRMA

    private fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long
    ): Boolean {
        if (!isRunning) return false

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path,
                    0,
                    duration
                )
            )
            .build()

        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {

                override fun onCompleted(
                    gestureDescription: GestureDescription
                ) {
                    Log.d("GolBot", "Kaydırma tamamlandı")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription
                ) {
                    Log.e("GolBot", "Kaydırma iptal edildi")
                }
            },
            null
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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
