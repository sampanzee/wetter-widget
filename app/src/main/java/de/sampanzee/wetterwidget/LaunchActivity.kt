package de.sampanzee.wetterwidget

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock

/**
 * Unsichtbarer Zwischenschritt beim Antippen des Widgets: Erst jetzt wird nachgesehen,
 * welche App gewählt bzw. installiert ist. So passt das Ziel immer, auch wenn eine App
 * nach dem Einrichten des Widgets installiert wurde.
 */
class LaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent?.getStringExtra(TARGET)
        val i = if (target == CLOCK) clockIntent(this) else weatherIntent(this)
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            // Ziel nicht startbar: still beenden
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val TARGET = "target"
        const val WEATHER = "weather"
        const val CLOCK = "clock"
        private const val DWD = "de.dwd.warnapp"
        private const val SAMSUNG_CLOCK = "com.sec.android.app.clockpackage"
        private const val GOOGLE_CLOCK = "com.google.android.deskclock"

        fun weatherIntent(ctx: Context): Intent {
            val pm = ctx.packageManager
            return Store.app(ctx, Store.RADAR_APP)?.let { pm.getLaunchIntentForPackage(it) }
                ?: pm.getLaunchIntentForPackage(DWD)
                ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$DWD"))
        }

        fun clockIntent(ctx: Context): Intent {
            val pm = ctx.packageManager
            Store.app(ctx, Store.CLOCK_APP)?.let { pm.getLaunchIntentForPackage(it) }?.let { return it }
            val show = Intent(AlarmClock.ACTION_SHOW_ALARMS)
            if (pm.getLaunchIntentForPackage(SAMSUNG_CLOCK) != null) {
                val samsung = Intent(AlarmClock.ACTION_SHOW_ALARMS).setPackage(SAMSUNG_CLOCK)
                return if (samsung.resolveActivity(pm) != null) samsung else pm.getLaunchIntentForPackage(SAMSUNG_CLOCK)!!
            }
            if (show.resolveActivity(pm) != null) return show
            return pm.getLaunchIntentForPackage(GOOGLE_CLOCK) ?: show
        }
    }
}
