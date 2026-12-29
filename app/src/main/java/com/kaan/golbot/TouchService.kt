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
