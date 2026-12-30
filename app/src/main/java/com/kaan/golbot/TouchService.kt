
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

import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc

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

    private data class VisualAnalysis(
        val greenRatio: Double,
        val whiteCandidates: Int,
        val goalCandidates: Int,
        val likelyGoalRegion: Rect?
    )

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

    @Volatile
    private var openCvReady = false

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
        handler.removeCallbacks(loopRunnable)

        status = "GolBot çalışıyor"

        handler.post(loopRunnable)

        Log.d("GolBot", "Bot başlatıldı")
    }

    fun stopBot() {
        isRunning = false
        handler.removeCallbacks(loopRunnable)

        status = "GolBot durduruldu"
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
                            Log.e("GolBot", "Görüntü hatası", e)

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

                if (!isRunning) {
                    return@addOnSuccessListener
                }

                val decision = analyzeGameDecision(result.text)

                if (decision != null) {
                    showDecision(decision, visual)
                    return@addOnSuccessListener
                }

                if (pitchDetected) {
                    status = buildString {
                        append("Saha algılandı")

                        if (visual != null) {
                            append(" | Beyaz aday: ")
                            append(visual.whiteCandidates)
                            append(" | Kale adayı: ")
                            append(visual.goalCandidates)
                        }

                        append(" | Talimat bekleniyor")
                    }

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

    // OPEN CV GÖRÜNTÜ ANALİZİ

    private fun analyzeVisualFrame(
        bitmap: Bitmap
    ): VisualAnalysis? {

        val rgba = Mat()
        val hsv = Mat()
        val greenMask = Mat()
        val whiteMask = Mat()
        val upperWhiteMask = Mat()
        val hierarchy = Mat()

        val contours = ArrayList<MatOfPoint>()

        try {
            Utils.bitmapToMat(bitmap, rgba)

            Imgproc.cvtColor(
                rgba,
                hsv,
                Imgproc.COLOR_RGB2HSV
            )

            // Yeşil saha alanlarını ayır.
            Core.inRange(
                hsv,
                Scalar(30.0, 35.0, 35.0),
                Scalar(100.0, 255.0, 255.0),
                greenMask
            )

            val totalPixels =
                greenMask.rows() * greenMask.cols()

            val greenPixels =
                Core.countNonZero(greenMask)

            val greenRatio =
                if (totalPixels > 0) {
                    greenPixels.toDouble() / totalPixels
                } else {
                    0.0
                }

            // Beyaz alanları ayır.
            Core.inRange(
                hsv,
                Scalar(0.0, 0.0, 170.0),
                Scalar(180.0, 75.0, 255.0),
                whiteMask
            )

            // Üst bölümdeki beyaz bölgeleri incele.
            val upperHeight =
                (whiteMask.rows() * 0.80).toInt()
                    .coerceAtLeast(1)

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

                if (area < 35.0) {
                    return@mapNotNull null
                }

                val rect = Imgproc.boundingRect(contour)

                if (rect.width < 3 || rect.height < 3) {
                    return@mapNotNull null
                }

                rect
            }

            // Kale olabilecek bölgeleri filtrele.
            val goalCandidates = candidates.filter { rect ->

                val ratio =
                    rect.width.toDouble() / rect.height

                rect.width >= bitmap.width * 0.035 &&
                rect.height >= bitmap.height * 0.012 &&
                ratio in 1.15..8.0 &&
                rect.x + rect.width / 2 in
                    (bitmap.width * 0.10).toInt()..
                    (bitmap.width * 0.90).toInt()
            }

            val likelyGoal =
                goalCandidates.maxByOrNull {
                    it.width.toLong() * it.height.toLong()
                }

            Log.d(
                "GolBot",
                "Görüntü analizi: " +
                    "Yeşil=${"%.2f".format(greenRatio)}, " +
                    "Beyaz aday=${candidates.size}, " +
                    "Kale adayı=${goalCandidates.size}, " +
                    "Bölge=${likelyGoal?.toString()}"
            )

            return VisualAnalysis(
                greenRatio = greenRatio,
                whiteCandidates = candidates.size,
                goalCandidates = goalCandidates.size,
                likelyGoalRegion = likelyGoal
            )

        } catch (e: Exception) {
            Log.e("GolBot", "OpenCV analiz hatası", e)
            return null

        } finally {
            rgba.release()
            hsv.release()
            greenMask.release()
            whiteMask.release()
            upperWhiteMask.release()
            hierarchy.release()

            contours.forEach {
                it.release()
            }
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
                    "Normal şut",
                    "Kale ve kaleci analizi gerekli"
                )

            t.contains("FREE KICK") ->

                GameDecision(
                    PositionType.FREE_KICK,
                    "Frikik",
                    "Baraj ve kaleci analizi gerekli"
                )

            t.contains("PENALTY") ->

                GameDecision(
                    PositionType.PENALTY,
                    "Penaltı",
                    "Kaleci analizi gerekli"
                )

            t.contains("BICYCLE KICK") ||
            t.contains("OVERHEAD KICK") ->

                GameDecision(
                    PositionType.BICYCLE_KICK,
                    "Rövaşata",
                    "Zamanlama halkası analizi gerekli"
                )

            t.contains("DRIBBLE") ||
            t.contains("BEAT THE DEFENDER") ||
            t.contains("SWIPE LEFT") ||
            t.contains("SWIPE RIGHT") ->

                GameDecision(
                    PositionType.DRIBBLE,
                    "Çalım",
                    "Rakip konumları analizi gerekli"
                )

            t.contains("TAKE THE PASS AND SHOOT") ->

                GameDecision(
                    PositionType.PASS,
                    "Pas al ve şut çek",
                    "Pas ve şut aşaması"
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

    private fun showDecision(
        decision: GameDecision,
        visual: VisualAnalysis?
    ) {

        val key = decision.type.name

        status = buildString {
            append("Pozisyon: ")
            append(decision.instruction)
            append(" | ")
            append(decision.action)

            if (visual != null) {
                append(" | Beyaz aday: ")
                append(visual.whiteCandidates)
                append(" | Kale adayı: ")
                append(visual.goalCandidates)
            }
        }

        if (lastDecision != key) {
            Log.d("GolBot", "YENİ KARAR: $status")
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

        return greenPixels.toFloat() /
            checkedPixels > 0.20f
    }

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
