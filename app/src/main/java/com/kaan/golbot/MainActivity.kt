package com.kaan.golbot

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 120, 64, 64)
        }

        val title = TextView(this).apply {
            text = "GolBot Kontrol Paneli"
            textSize = 24f
            setPadding(0, 0, 0, 48)
        }

        val btnPerm = Button(this).apply {
            text = "1. Erişilebilirlik İznini Aç"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnStart = Button(this).apply {
            text = "2. Botu Başlat (5 sn sonra)"
            setOnClickListener {
                val svc = TouchService.instance
                if (svc == null) {
                    Toast.makeText(this@MainActivity, "Önce 1. adımdan izni aç!", Toast.LENGTH_SHORT).show()
                } else {
                    TouchService.isRunning = true
                    Toast.makeText(this@MainActivity, "5 saniye içinde oyuna geç!", Toast.LENGTH_LONG).show()
                  //  svc.waitMs(5000) { svc.runGolSequence() }
                }
            }
        }

        val btnStop = Button(this).apply {
            text = "3. Botu Durdur"
            setOnClickListener {
                TouchService.isRunning = false
                Toast.makeText(this@MainActivity, "Bot durduruldu.", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(btnPerm)
        layout.addView(btnStart)
        layout.addView(btnStop)
        setContentView(layout)
    }
}
