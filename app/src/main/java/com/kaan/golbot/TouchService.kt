package com.kaan.golbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class TouchService : AccessibilityService() {

    companion object {
        var instance: TouchService? = null
        var isRunning: Boolean = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var shotAttempts = 0

    // --- KURALLAR (PC'deki son surumle birebir ayni) ---
    private val ignoreKeywords = listOf(
        "STARTING", "XI", "GOLD", "COIN", "TRY AGAIN", "REPLAY IT", "REPLAY",
        "WATCH AD", "WATCH", "SHOP", "DUEL", "QUICK", "DOUBLE IT",
        "GO TO VAR", "VAR", "BUY", "OFFER", "GOLBOT", "15", "20", "30", "50"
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
        "NEXT MATCH", "RESUME", "CONTINUE", "ACCEPT", "LATER",
        "SKIP", "NEXT", "DONE", "PROCEED", "CLAIM", "OK",
        "RUN WITH IT", "FINISH IT"
    )

    private val choiceKeywords = listOf(
        "IN THE MATCH", "KEY MOMENT", "MOMENT", "PROFESSIONAL",
        "INTERVIEW", "DECISION", "CROSS?", "RUN",
        "FAMILY", "VISIT", "WARNING", "FATHER", "COACH", "AGENT", "TEAM"
    )

    private val dribbleKeywords = listOf(
        "HOLD AND DRAG", "BEAT YOUR MAN", "LEFT OR RIGHT",
        "WING DRIBBLE", "HOLD & DRAG", "BEAT"
    )

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                handler.postDelayed(this, 500L)
                return
            }
            val delayMs = processScreen()
            handler.postDelayed(this, delayMs)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        handler.post(loopRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Tum kontrol zamanli dongude (loopRunnable) yapiliyor
    }

    override fun onInterrupt() {
        isRunning = false
        handler.removeCallbacks(loopRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        instance = null
        handler.removeCallbacks(loopRunnable)
    }

    private fun processScreen(): Long {
        val root = rootInActiveWindow ?: return 400L
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, allNodes)

        val fullText = allNodes
            .mapNotNull { it.text?.toString() }
            .joinToString(" ")
            .uppercase()

        // 0. 3D Saha / Calim / Sut Kontrolu
        val isDribble = dribbleKeywords.any { fullText.contains(it) }
        val isShootPrompt = fullText.contains("SWIPE") || fullText.contains("SHOOT") ||
                fullText.contains("TAP WHERE YOU WANT") || fullText.contains("GOAL")

        if (isDribble) {
            doDribble(w, h)
            shotAttempts = 0
            return 650L
        }

        if (isShootPrompt && !fullText.contains("ACCEPT THE GOAL") && !fullText.contains("FULL TIME")) {
            shotAttempts++
            smart3dAction(w, h, shotAttempts)
            if (shotAttempts >= 3) shotAttempts = 0
            return 450L
        } else {
            shotAttempts = 0
        }

        // 1. Tutorial / "NEW SITUATION"
        if (fullText.contains("NEW SITUATION") || fullText.contains("DON'T SHOW TUTORIALS") ||
            fullText.contains("THE KEEPER FUMBLES")) {
            tap(w * 0.50f, h * 0.63f)
            return 800L
        }

        // 2. Reklamli / Altinli / VAR ekranlari -> ALTIN HARCAMA, ucretsiz gec!
        if (fullText.contains("ONE MORE CHANCE") || fullText.contains("MISSED CHANCE") ||
            fullText.contains("REPLAY IT") || fullText.contains("15 GOLD") ||
            fullText.contains("GO TO VAR") || fullText.contains("POSSIBLE OFFSIDE")) {
            tap(w * 0.50f, h * 0.935f)
            return 1000L
        }

        // 3. Ana Menu -> PLAY MATCH (Otomatik yeni maca giris)
        if (fullText.contains("PLAY MATCH") || fullText.contains("NEXT MATCH") ||
            fullText.contains("KICK OFF") || fullText.contains("MATCHDAY")) {
            tap(w * 0.30f, h * 0.85f)
            return 1800L
        }

        // 4. Gun sonu -> END THE DAY / END DAY
        if (fullText.contains("END THE DAY") || fullText.contains("END DAY") || fullText.contains("NEXT DAY")) {
            val endNode = allNodes.firstOrNull {
                val t = it.text?.toString()?.uppercase() ?: ""
                t.contains("END") || t.contains("DAY")
            }
            if (endNode != null) {
                clickNodeCenter(endNode)
            } else {
                tap(w * 0.50f, h * 0.86f)
            }
            return 1200L
        }

        // 5. Guvenli Buton Tiklama (STARTING XI ve ALTIN/VAR engelli)
        for (node in allNodes) {
            val raw = node.text?.toString() ?: continue
            val t = raw.uppercase()
            if (ignoreKeywords.any { t.contains(it) }) continue
            if (badKeywords.any { t.contains(it) }) continue
            if (buttonKeywords.any { t.contains(it) }) {
                clickNodeCenter(node)
                return 800L
            }
        }

        // 6. Karar Ekranlari (Penalti / Counter-attack / Family Visit / Decision)
        if (choiceKeywords.any { fullText.contains(it) }) {
            val targetY = when {
                fullText.contains("PENALTY") || fullText.contains("STEP UP") ->
                    if (fullText.contains("GIVE IT TO")) 0.96f else 0.88f
                fullText.contains("FINISH IT YOURSELF") || fullText.contains("GIVE IT TO JON") ||
                        fullText.contains("COUNTER-ATTACK") || fullText.contains("EASY PASS") ||
                        fullText.contains("REMOVE HIS HAND") -> 0.92f
                else -> 0.84f
            }
            tap(w * 0.50f, h * targetY)
            return 850L
        }

        return 300L
    }

    private fun smart3dAction(w: Float, h: Float, attempt: Int) {
        val goalX = w * 0.36f
        val goalY = h * 0.39f
        when (attempt) {
            1 -> swipe(w * 0.50f, h * 0.72f, goalX, goalY, 180L) // Hizli kaydirma sut
            2 -> tap(goalX, goalY)                                // Koseye tiklama sut
            else -> doDribble(w, h)                               // Uzun calim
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

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out)
        }
    }

    private fun clickNodeCenter(node: AccessibilityNodeInfo) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            tap(rect.exactCenterX(), rect.exactCenterY())
        }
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
