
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

    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
        }

        val title = TextView(this).apply {
            text = "GolBot Kontrol Paneli"
            textSize = 24f
            setPadding(0, 0, 0, 32)
        }

        statusText = TextView(this).apply {
            text = "Durum: Kontrol bekleniyor"
            textSize = 16f
            setPadding(0, 0, 0, 24)
        }

        val btnPermission = Button(this).apply {
            text = "1. Erişilebilirlik Ayarlarını Aç"
            setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                )
            }
        }

        val btnStart = Button(this).apply {
            text = "2. Botu Başlat (5 saniye)"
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

                pendingStart?.let {
                    handler.removeCallbacks(it)
                }

                statusText.text = "Durum: Başlatılıyor..."

                Toast.makeText(
                    this@MainActivity,
                    "5 saniye içinde StarKick oyununa geç.",
                    Toast.LENGTH_LONG
                ).show()

                val task = Runnable {

                    if (TouchService.instance === service) {
                        service.startBot()

                        statusText.text = "Durum: Bot çalışıyor"

                        Toast.makeText(
                            this@MainActivity,
                            "Bot başlatıldı.",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        statusText.text = "Durum: Servis bağlantısı kesildi"

                        Toast.makeText(
                            this@MainActivity,
                            "Servis bağlantısı kesildi. İzni kontrol et.",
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

                statusText.text = "Durum: Bot durduruldu"

                Toast.makeText(
                    this@MainActivity,
                    "Bot durduruldu.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val btnCheck = Button(this).apply {
            text = "4. Servis Durumunu Kontrol Et"
            setOnClickListener {

                if (TouchService.instance != null) {
                    statusText.text = "Durum: Erişilebilirlik servisi bağlı"
                    Toast.makeText(
                        this@MainActivity,
                        "Servis bağlantısı başarılı.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    statusText.text = "Durum: Erişilebilirlik servisi bağlı değil"
                    Toast.makeText(
                        this@MainActivity,
                        "GolBot servisi bulunamadı. İzni kontrol et.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(btnPermission)
        layout.addView(btnStart)
        layout.addView(btnStop)
        layout.addView(btnCheck)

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
