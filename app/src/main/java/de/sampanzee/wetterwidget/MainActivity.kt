package de.sampanzee.wetterwidget

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var bgButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.rgb(0x12, 0x16, 0x28))
        }

        fun label(text: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color); setPadding(0, 0, 0, (12 * d).toInt())
        }

        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; setOnClickListener { onClick() }
        }

        col.addView(label("Wetter-Widget", 26f))
        col.addView(label(
            "Uhr, Wetter, DWD-Regenradar und der Verlauf der nächsten 24 Stunden für deinen Standort.\n\n" +
                "Damit das Widget deinen Ort auch im Hintergrund findet, braucht es den Standort mit „Immer zulassen“.",
            16f, Color.rgb(0xC9, 0xD1, 0xE6),
        ))

        col.addView(button("1. Standort erlauben") {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        })
        bgButton = button("2. Standort „Immer zulassen“") {
            if (Build.VERSION.SDK_INT >= 30) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else if (Build.VERSION.SDK_INT == 29) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
            }
        }
        col.addView(bgButton)
        col.addView(button("3. Widget auf den Startbildschirm legen") {
            val mgr = AppWidgetManager.getInstance(this)
            if (mgr.isRequestPinAppWidgetSupported) {
                mgr.requestPinAppWidget(ComponentName(this, WeatherWidget::class.java), null, null)
            }
        })
        col.addView(button("Jetzt aktualisieren") {
            Sched.now(this)
            status.text = "Wird aktualisiert …"
        })

        status = label("", 15f, Color.rgb(0xD5, 0xDC, 0xEE)).apply { setPadding(0, (16 * d).toInt(), 0, 0) }
        col.addView(status)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(0x12, 0x16, 0x28))
            addView(col)
        })
        window.statusBarColor = Color.rgb(0x12, 0x16, 0x28)
        Sched.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updateStatus()
        Sched.now(this)
    }

    private fun updateStatus() {
        val fg = Loc.hasForeground(this)
        val bg = Loc.hasBackground(this)
        bgButton.isEnabled = fg && !bg
        val w = Store.load(this)
        val err = Store.error(this)
        val sb = StringBuilder()
        sb.append("Standort: ").append(if (!fg) "nicht erlaubt" else if (!bg) "nur bei geöffneter App – bitte „Immer zulassen“" else "erlaubt").append('\n')
        if (Build.VERSION.SDK_INT >= 30 && fg && !bg) {
            sb.append("(In den Einstellungen: Berechtigungen › Standort › Immer zulassen)\n")
        }
        if (w != null) {
            val t = DateTimeFormatter.ofPattern("dd.MM. HH:mm").format(Instant.ofEpochMilli(w.fetched).atZone(ZONE))
            sb.append("Letzte Aktualisierung: ").append(t).append(" · ").append(w.place).append('\n')
        }
        if (err != null) sb.append("Letzter Fehler: ").append(err)
        status.text = sb.toString()
        status.gravity = Gravity.START
    }
}
