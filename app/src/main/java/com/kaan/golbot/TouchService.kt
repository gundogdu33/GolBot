package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.net.URL

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning = false
        var isPaused = false
        private const val CONFIG_URL = "https://raw.githubusercontent.com/gundogdu33/GolBot/main/kurallar.json"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: TextRecognizer? = null
    private var windowManager: WindowManager? = null
    private var floatingBar: LinearLayout? = null

    // Kurallar (internetten kurallar.json ile güncellenir)
    private var shotKeywords = listOf("KALEYE", "VURACAGIN", "VURACAĞIN", "HALKA DOLUNCA")
    private var shotXLeft = 0.36f
    private var shotXRight = 0.64f
    private var shotY = 0.42f

    private var dribbleKeywords = listOf("SÜRÜKLE", "SURUKLE", "SAĞA SOLA", "SAGA SOLA", "TOP SÜR", "TOP SUR", "ÇALIM", "CALIM")

    private var buttonKeywords = listOf(
        "MAÇA ÇIK", "MACA CIK", "DEVAM", "MAÇA DEVAM ET", "MACA DEVAM ET",
        "GOLÜ KABUL ET", "GOLU KABUL ET", "BİTİR", "BITIR", "GEÇ", "GEC",
        "KAFAYLA VUR", "TOPA İLK SEN YETİŞ", "TOPA ILK SEN YETIS",
        "İLK DOKUNUŞU YAP", "ILK DOKUNUSU YAP",
        "RAKİPLERİN ÜSTÜNE YÜRÜ", "RAKIPLERIN USTUNE YURU",
        "TOPUN BAŞINA GEÇ", "TOPUN BASINA GEC", "TOPU SEN AL",
        "ATIŞI SEN YAP", "ATISI SEN YAP", "DİREKT BİTİR", "DIREKT BITIR",
        "YİNE ŞUT ÇEK", "YINE SUT CEK", "HAFTAYA HAZIRIM",
        "GÜNÜ BITIR", "GUNU BITIR", "GÜNÜ BİTİR", "GECEYİ BİTİR", "GECEYI BITIR"
    )
    private var scrollKeywords = listOf("MAÇ SONU", "MAC SONU", "KENDİ KARTINI YAP", "KENDI KARTINI YAP")
    private var choiceKeywords = listOf(
        "ŞEHİRDE", "SEHIRDE", "KARAR", "TARAFTAR", "TAKIM", "HOCA",
        "PROFESYONELL", "MEDYA", "KRİTİK AN", "KRITIK AN", "VAR'A", "VARA"
    )
    private var choiceTapX = 0.5f
    private var choiceTapY = 0.89f
    private var delayAfterAction = 1100L
    private var delayIdle = 750L
    private var showDebugToast = true
    private var lastToastTime = 0L

    private fun debugToast(msg: String) {
        if (!showDebugToast) return
        val now = System.currentTimeMillis()
        if (now - lastToastTime > 2500) {
            lastToastTime = now
            handler.post {
                Toast.makeText(applicationContext, "GolBot: $msg", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        fetchRemoteRules()
        handler.post { showFloatingBar() }
    }

    override fun onDestroy() {
        super.onDestroy()
        removeFloatingBar()
    }

    private fun showFloatingBar() {
        if (floatingBar != null) return
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = 120
            }

            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(12, 8, 12, 8)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CC1A1A2E"))
                    cornerRadius = 32f
                }
            }

            fun makeBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
                return Button(this).apply {
                    text = label
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setPadding(18, 6, 18, 6)
                    minimumWidth = 0
                    minWidth = 0
                    minimumHeight = 0
                    minHeight = 0
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(bgHex))
                        cornerRadius = 20f
                    }
                    setOnClickListener { onClick() }
                }
            }

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(6, 0, 6, 0) }

            val startBtn = makeBtn("▶ Başlat", "#2E7D32") {
                isRunning = true
                isPaused = false
                Toast.makeText(applicationContext, "GolBot Başlatıldı", Toast.LENGTH_SHORT).show()
                runGolSequence()
            }

            val pauseBtn = makeBtn("⏸ Beklet", "#F57C00") {
                if (isRunning) {
                    isPaused = !isPaused
                    Toast.makeText(
                        applicationContext,
                        if (isPaused) "GolBot Bekletildi" else "GolBot Devam Ediyor",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (!isPaused) runGolSequence()
                }
            }

            val stopBtn = makeBtn("⏹ Durdur", "#C62828") {
                isRunning = false
                isPaused = false
                Toast.makeText(applicationContext, "GolBot Durduruldu", Toast.LENGTH_SHORT).show()
            }

            bar.addView(startBtn, lp)
            bar.addView(pauseBtn, lp)
            bar.addView(stopBtn, lp)

            // Çubuğu parmakla sürükleyip taşıma
            var initialX = 0
            var initialY = 0
            var touchX = 0f
            var touchY = 0f
            bar.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - touchX).toInt()
                        params.y = initialY + (event.rawY - touchY).toInt()
                        windowManager?.updateViewLayout(bar, params)
                        true
                    }
                    else -> false
                }
            }

            windowManager?.addView(bar, params)
            floatingBar = bar
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun removeFloatingBar() {
        try {
            floatingBar?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        floatingBar = null
    }

    fun fetchRemoteRules() {
        Thread {
            try {
                val jsonText = URL(CONFIG_URL).readText()
                val obj = JSONObject(jsonText)

                obj.optJSONArray("shot_keywords")?.let { arr ->
                    shotKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                shotXLeft = obj.optDouble("shot_x_left", shotXLeft.toDouble()).toFloat()
                shotXRight = obj.optDouble("shot_x_right", shotXRight.toDouble()).toFloat()
                shotY = obj.optDouble("shot_y", shotY.toDouble()).toFloat()

                obj.optJSONArray("dribble_keywords")?.let { arr ->
                    dribbleKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }

                obj.optJSONArray("button_keywords")?.let { arr ->
                    buttonKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                obj.optJSONArray("scroll_keywords")?.let { arr ->
                    scrollKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                obj.optJSONArray("choice_keywords")?.let { arr ->
                    choiceKeywords = List(arr.length()) { arr.getString(it).uppercase() }
                }
                choiceTapX = obj.optDouble("choice_tap_x", choiceTapX.toDouble()).toFloat()
                choiceTapY = obj.optDouble("choice_tap_y", choiceTapY.toDouble()).toFloat()
                delayAfterAction = obj.optLong("delay_after_action_ms", delayAfterAction)
                delayIdle = obj.optLong("delay_idle_ms", delayIdle)
                showDebugToast = obj.optBoolean("show_debug_toast", showDebugToast)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }.start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun tap(x: Float, y: Float, onDone: (() -> Unit)? = null) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
        }, null)
    }

    fun swipeUp(w: Float, h: Float) {
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.78f)
            lineTo(w * 0.5f, h * 0.25f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        dispatchGesture(gesture, null, null)
    }
    fun swipeDribble(w: Float, h: Float) {
        val y = h * 0.72f
        val path = Path().apply {
            // 1. Rakip için en sağa
            moveTo(w * 0.50f, y)
            lineTo(w * 0.88f, y)
            // 2. Rakip için en sola
            lineTo(w * 0.12f, y)
            // 3. Rakip için tekrar en sağa
            lineTo(w * 0.88f, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 1200))
            .build()
        dispatchGesture(gesture, null, null)
    }

    
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 380))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun waitMs(ms: Long, next: () -> Unit) {
        handler.postDelayed(next, ms)
    }

    fun runGolSequence() {
        if (!isRunning || isPaused) return
        fetchRemoteRules()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val bitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                screenshot.hardwareBuffer.close()

                                if (bitmap != null) {
                                    processScreen(bitmap)
                                } else {
                                    debugToast("Ekran bos geldi")
                                    waitMs(delayIdle) { runGolSequence() }
                                }
                            } catch (e: Exception) {
                                debugToast("Bitmap hatasi")
                                waitMs(delayIdle) { runGolSequence() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            debugToast("Ekran alinamiyor (Kod: $errorCode)")
                            waitMs(delayIdle) { runGolSequence() }
                        }
                    }
                )
            } catch (e: Exception) {
                debugToast("Izin hatasi")
                waitMs(delayIdle) { runGolSequence() }
            }
        }
    }

    private fun processScreen(bitmap: Bitmap) {
        val rec = recognizer
        if (rec == null) {
            bitmap.recycle()
            try {
                recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (_: Exception) {}
            waitMs(delayIdle) { runGolSequence() }
            return
        }

        val image = InputImage.fromBitmap(bitmap, 0)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        rec.process(image)
            .addOnSuccessListener { visionText ->
                var actionTaken = false
                val fullText = visionText.text.uppercase()

                // 1. Öncelik: Top Sürme / Çalım (Sağa-Sola Kaydırma)
                if (dribbleKeywords.any { fullText.contains(it) }) {
                    debugToast("Top suruluyor!")
                    swipeDribble(w, h)
                    actionTaken = true
                }

                // 2. Öncelik: 3D Şut / Frikik / Penaltı Ekranı
                if (!actionTaken && shotKeywords.any { fullText.contains(it) }) {
                    val targetX = if (Math.random() > 0.5) w * shotXLeft else w * shotXRight
                    val targetY = h * shotY
                    debugToast("Sut cekiliyor!")
                    tap(targetX, targetY)
                    actionTaken = true
                }

                // 3. Öncelik: Doğrudan tıklanacak tüm yeşil ve beyaz buton yazıları
                if (!actionTaken) {
                    for (block in visionText.textBlocks) {
                        val t = block.text.uppercase()
                        if (buttonKeywords.any { t.contains(it) }) {
                            val box = block.boundingBox
                            if (box != null) {
                                debugToast("Tiklandi: ${block.text.take(15)}")
                                tap(box.centerX().toFloat(), box.centerY().toFloat())
                                actionTaken = true
                                break
                            }
                        }
                    }
                }

                // 4. Öncelik: Maç Sonu ekranı kaydırma
                if (!actionTaken && scrollKeywords.any { fullText.contains(it) }) {
                    debugToast("Asagi kaydiriliyor")
                    swipeUp(w, h)
                    actionTaken = true
                }

                // 5. Öncelik: Şehirde / Menajer / Maç İçi Karar Ekranı
                if (!actionTaken && choiceKeywords.any { fullText.contains(it) }) {
                    debugToast("Karar secildi")
                    tap(w * choiceTapX, h * choiceTapY)
                    actionTaken = true
                }

                if (!actionTaken) {
                    debugToast("Bekleniyor...")
                }

                bitmap.recycle()
                waitMs(if (actionTaken) delayAfterAction else delayIdle) { runGolSequence() }
            }
            .addOnFailureListener {
                debugToast("OCR hatasi")
                bitmap.recycle()
                waitMs(delayIdle) { runGolSequence() }
            }
    }
}
