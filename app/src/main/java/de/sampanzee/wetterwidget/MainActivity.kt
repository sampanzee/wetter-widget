package de.sampanzee.wetterwidget

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var bgButton: Button
    private lateinit var radarButton: Button
    private lateinit var clockButton: Button
    private lateinit var updateBox: LinearLayout
    private lateinit var updateText: TextView
    private lateinit var updateButton: Button

    private val soft = Color.rgb(0xC9, 0xD1, 0xE6)
    private val ground = Color.rgb(0x12, 0x16, 0x28)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(ground)
        }

        fun label(text: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color); setPadding(0, 0, 0, (12 * d).toInt())
        }

        fun heading(text: String) = label(text, 19f).apply { setPadding(0, (24 * d).toInt(), 0, (8 * d).toInt()) }

        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; setOnClickListener { onClick() }
        }

        col.addView(label("Wetter-Widget", 26f))

        // Update-Hinweis (nur sichtbar, wenn es eine neue Version gibt)
        updateBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
            setBackgroundColor(Color.rgb(0x24, 0x4A, 0x7A))
            visibility = View.GONE
        }
        updateText = label("", 16f).apply { setPadding(0, 0, 0, (6 * d).toInt()) }
        updateButton = button("Update installieren") { installUpdate() }
        updateBox.addView(updateText)
        updateBox.addView(updateButton)
        col.addView(updateBox)

        col.addView(label(
            "Uhr, Wetter, DWD-Regenradar und der Verlauf der nächsten 24 Stunden für deinen Standort.\n\n" +
                "Damit das Widget deinen Ort auch im Hintergrund findet, braucht es den Standort mit „Immer zulassen“.",
            16f, soft,
        ).apply { setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt()) })

        col.addView(heading("Einrichten"))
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

        col.addView(heading("Beim Antippen öffnen"))
        col.addView(label("Radarkarte:", 15f, soft).apply { setPadding(0, 0, 0, 0) })
        radarButton = button("") { chooseApp(Store.RADAR_APP, "App für die Radarkarte", "Voreinstellung: WarnWetter (DWD)") }
        col.addView(radarButton)
        col.addView(label("Uhrzeit:", 15f, soft).apply { setPadding(0, (8 * d).toInt(), 0, 0) })
        clockButton = button("") { chooseApp(Store.CLOCK_APP, "App für die Uhrzeit", "Voreinstellung: Wecker der Uhr-App") }
        col.addView(clockButton)

        col.addView(heading("Status"))
        col.addView(button("Jetzt aktualisieren") {
            Sched.now(this)
            status.text = "Wird aktualisiert …"
        })
        status = label("", 15f, Color.rgb(0xD5, 0xDC, 0xEE)).apply { setPadding(0, (16 * d).toInt(), 0, 0) }
        col.addView(status)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(ground)
            addView(col)
        })
        window.statusBarColor = ground
        Sched.schedule(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        updateAppButtons()
        showPendingUpdate()
        checkUpdate()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updateStatus()
        if (requestCode != 3) Sched.now(this)
    }

    // --- App-Auswahl ---

    private data class AppEntry(val pkg: String?, val name: String)

    private fun appName(pkg: String): String? = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        null
    }

    private fun updateAppButtons() {
        val radar = Store.app(this, Store.RADAR_APP)?.let { appName(it) }
        radarButton.text = radar ?: if (appName("de.dwd.warnapp") != null) "WarnWetter (Voreinstellung)" else "WarnWetter im Play Store (Voreinstellung)"
        val clock = Store.app(this, Store.CLOCK_APP)?.let { appName(it) }
        clockButton.text = clock ?: "Wecker der Uhr-App (Voreinstellung)"
    }

    private fun chooseApp(key: String, title: String, defaultLabel: String) {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = pm.queryIntentActivities(launcher, 0)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
        val entries = listOf(AppEntry(null, defaultLabel)) +
            infos.map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        val icons = HashMap<String, Drawable?>()
        val d = resources.displayMetrics.density
        val iconPx = (32 * d).toInt()

        val adapter = object : ArrayAdapter<AppEntry>(this, android.R.layout.simple_list_item_1, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                val e = entries[position]
                v.text = e.name
                v.compoundDrawablePadding = (14 * d).toInt()
                v.gravity = Gravity.CENTER_VERTICAL
                val icon = e.pkg?.let { p ->
                    icons.getOrPut(p) { infos.firstOrNull { it.activityInfo.packageName == p }?.loadIcon(pm) }
                }
                icon?.setBounds(0, 0, iconPx, iconPx)
                v.setCompoundDrawables(icon, null, null, null)
                return v
            }
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setAdapter(adapter) { _, which ->
                Store.setApp(this, key, entries[which].pkg)
                updateAppButtons()
                WidgetUi.updateAll(this)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // --- Updates ---

    private fun showPendingUpdate() {
        val r = Updater.pending(this)
        if (r == null) {
            updateBox.visibility = View.GONE
            return
        }
        updateText.text = "Neue Version ${r.name} verfügbar (installiert: ${Updater.currentName(this)})."
        updateButton.isEnabled = true
        updateButton.text = "Update installieren"
        updateBox.visibility = View.VISIBLE
    }

    private fun checkUpdate() {
        Thread {
            try {
                val r = Updater.latest()
                if (r != null) Updater.remember(this, r)
            } catch (e: Exception) {
                // ohne Internet: später erneut
            }
            runOnUiThread { if (!isFinishing) showPendingUpdate() }
        }.start()
    }

    private fun installUpdate() {
        val r = Updater.pending(this) ?: return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            updateText.text = "Bitte erlaube einmal „Unbekannte Apps installieren“ für das Wetter-Widget und tippe dann erneut auf „Update installieren“."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        updateButton.isEnabled = false
        updateButton.text = "Wird geladen …"
        Thread {
            try {
                val f = Updater.download(this, r)
                runOnUiThread {
                    updateButton.isEnabled = true
                    updateButton.text = "Update installieren"
                    Updater.install(this, f)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    updateButton.isEnabled = true
                    updateButton.text = "Erneut versuchen"
                    updateText.text = "Download fehlgeschlagen: ${e.message ?: "unbekannter Fehler"}"
                }
            }
        }.start()
    }

    // --- Status ---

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
        if (err != null) sb.append("Letzter Fehler: ").append(err).append('\n')
        sb.append("Version ").append(Updater.currentName(this))
        status.text = sb.toString()
        status.gravity = Gravity.START
    }
}
