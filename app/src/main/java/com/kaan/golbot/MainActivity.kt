```kotlin
package com.kaan.golbot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var pendingStart: Runnable? = null

    private lateinit var statusText: TextView
    private lateinit var blockedWordsInput: EditText
    private lateinit var dribbleDurationInput: EditText
    private lateinit var dribbleDistanceInput: EditText
    private lateinit var loopDelayInput: EditText

    private val prefsName = "golbot_prefs"
    private val keyBlockedWords = "blocked_words"
    private val keyDribbleDuration = "dribble_duration"
    private val keyDribbleDistance = "dribble_distance"
    private val keyLoopDelay = "loop_delay"
    private val defaultBlocked =
        "FINISH MATCH,MACI BITIR,MAÇI BİTİR,WATCH AD,WATCH VIDEO,WATCH,FREE AD,REWARD,VIDEO,SKIP AD,SPONSOR,15 GOLD,GOLD,INVEST"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 48)
        }

        val title = TextView(this).apply {
            text = "GolBot Kontrol Paneli"
            textSize = 24f
            setPadding(0, 0, 0, 24)
        }

        statusText = TextView(this).apply {
            text = "Durum: Kontrol bekleniyor"
            textSize = 16f
            setPadding(0, 0, 0, 24)
        }

        val btnPermission = Button(this).apply {
            text = "1. Erişilebilirlik Ayarlarını Aç"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnStart = Button(this).apply {
            text = "2. Botu + Yüzen Butonu Başlat (5 sn)"
            setOnClickListener {
                val service = TouchService.instance
                if (service == null) {
                    statusText.text = "Durum: Servis bağlı değil"
                    Toast.makeText(
                        this@MainActivity,
                        "Önce GolBot erişilebilirlik iznini aç.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }

                pendingStart?.let { handler.removeCallbacks(it) }
                statusText.text = "Durum: Başlatılıyor..."
                Toast.makeText(
                    this@MainActivity,
                    "5 saniye içinde StarKick oyununa geç.",
                    Toast.LENGTH_LONG
                ).show()

                val task = Runnable {
                    if (TouchService.instance === service) {
                        service.reloadSettings()
                        service.showFloatingControls()
                        service.startBot()
                        statusText.text = "Durum: Bot ve yüzen çubuk çalışıyor"
                    } else {
                        statusText.text = "Durum: Servis bağlantısı kesildi"
                    }
                    pendingStart = null
                }

                pendingStart = task
                handler.postDelayed(task, 5000L)
            }
        }

        val btnStop = Button(this).apply {
            text = "3. Botu ve Yüzen Çubuğu Durdur"
            setOnClickListener {
                pendingStart?.let { handler.removeCallbacks(it) }
                pendingStart = null
                val service = TouchService.instance
                service?.stopBot()
                service?.hideFloatingControls()
                statusText.text = "Durum: Bot durduruldu"
                Toast.makeText(this@MainActivity, "Bot durduruldu.", Toast.LENGTH_SHORT).show()
            }
        }

        val btnCheck = Button(this).apply {
            text = "4. Servis Durumunu Kontrol Et"
            setOnClickListener {
                if (TouchService.instance != null) {
                    statusText.text = "Durum: Erişilebilirlik servisi bağlı"
                    Toast.makeText(this@MainActivity, "Servis bağlantısı başarılı.", Toast.LENGTH_SHORT).show()
                } else {
                    statusText.text = "Durum: Erişilebilirlik servisi bağlı değil"
                    Toast.makeText(this@MainActivity, "GolBot servisi bulunamadı.", Toast.LENGTH_LONG).show()
                }
            }
        }

        val blockedLabel = TextView(this).apply {
            text = "\nYasaklı Kelimeler (virgülle ayır):"
            textSize = 15f
            setPadding(0, 24, 0, 8)
        }

        blockedWordsInput = EditText(this).apply {
            setText(prefs.getString(keyBlockedWords, defaultBlocked))
            minLines = 3
        }

        val dribbleDurationLabel = TextView(this).apply {
            text = "\nÇalım Kaydırma Süresi (ms, ör: 480):"
            textSize = 15f
            setPadding(0, 16, 0, 4)
        }
        dribbleDurationInput = EditText(this).apply {
            setText(prefs.getLong(keyDribbleDuration, 480L).toString())
        }

        val dribbleDistanceLabel = TextView(this).apply {
            text = "\nÇalım Mesafesi (0.10 - 0.40, ör: 0.22):"
            textSize = 15f
            setPadding(0, 16, 0, 4)
        }
        dribbleDistanceInput = EditText(this).apply {
            setText(prefs.getFloat(keyDribbleDistance, 0.22f).toString())
        }

        val loopDelayLabel = TextView(this).apply {
            text = "\nTarama Hızı (ms, ör: 450):"
            textSize = 15f
            setPadding(0, 16, 0, 4)
        }
        loopDelayInput = EditText(this).apply {
            setText(prefs.getLong(keyLoopDelay, 450L).toString())
        }

        val btnSaveSettings = Button(this).apply {
            text = "Tüm Ayarları Kaydet (APK Gerekmez)"
            setOnClickListener {
                val blocked = blockedWordsInput.text.toString().trim()
                val duration = dribbleDurationInput.text.toString().toLongOrNull() ?: 480L
                val distance = dribbleDistanceInput.text.toString().toFloatOrNull()?.coerceIn(0.10f, 0.45f) ?: 0.22f
                val loopDelay = loopDelayInput.text.toString().toLongOrNull()?.coerceIn(200L, 2000L) ?: 450L

                prefs.edit()
                    .putString(keyBlockedWords, blocked)
                    .putLong(keyDribbleDuration, duration)
                    .putFloat(keyDribbleDistance, distance)
                    .putLong(keyLoopDelay, loopDelay)
                    .apply()

                TouchService.instance?.reloadSettings()
                Toast.makeText(this@MainActivity, "Tüm ayarlar anında güncellendi!", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(btnPermission)
        layout.addView(btnStart)
        layout.addView(btnStop)
        layout.addView(btnCheck)
        layout.addView(blockedLabel)
        layout.addView(blockedWordsInput)
        layout.addView(dribbleDurationLabel)
        layout.addView(dribbleDurationInput)
        layout.addView(dribbleDistanceLabel)
        layout.addView(dribbleDistanceInput)
        layout.addView(loopDelayLabel)
        layout.addView(loopDelayInput)
        layout.addView(btnSaveSettings)

        scroll.addView(layout)
        setContentView(scroll)
    }

    override fun onDestroy() {
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
        super.onDestroy()
    }
}
```
