
package com.kaan.golbot

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())

    private var pendingStart: Runnable? = null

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
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                )
            }
        }

        val btnStart = Button(this).apply {
            text = "2. Botu Başlat (5 sn sonra)"

            setOnClickListener {
                val svc = TouchService.instance

                if (svc == null) {
                    Toast.makeText(
                        this@MainActivity,
                        "GolBot erişilebilirlik servisi bağlı değil. İzni kontrol et.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }

                pendingStart?.let {
                    handler.removeCallbacks(it)
                }

                Toast.makeText(
                    this@MainActivity,
                    "5 saniye içinde StarKick'e geç.",
                    Toast.LENGTH_LONG
                ).show()

                val task = Runnable {
                    if (TouchService.instance === svc) {
                        svc.startBot()

                        Toast.makeText(
                            this@MainActivity,
                            "Bot başlatıldı.",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Erişilebilirlik servisi bağlantısı kesildi.",
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    pendingStart = null
                }

                pendingStart = task
                handler.postDelayed(task, 5000L)
            }
        }

        val btnStop = Button(this).apply {
            text = "3. Botu Durdur"

            setOnClickListener {
                pendingStart?.let {
                    handler.removeCallbacks(it)
                }
                pendingStart = null

                TouchService.instance?.stopBot()
                TouchService.isRunning = false

                Toast.makeText(
                    this@MainActivity,
                    "Bot durduruldu.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        layout.addView(title)
        layout.addView(btnPerm)
        layout.addView(btnStart)
        layout.addView(btnStop)

        setContentView(layout)
    }

    override fun onDestroy() {
        pendingStart?.let {
            handler.removeCallbacks(it)
        }

        pendingStart = null
        super.onDestroy()
    }
}
