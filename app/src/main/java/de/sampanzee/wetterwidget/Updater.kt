package de.sampanzee.wetterwidget

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

/** Sucht auf GitHub nach einer neuen Version und installiert sie auf Wunsch. */
object Updater {
    private const val API = "https://api.github.com/repos/sampanzee/wetter-widget/releases/latest"
    private const val CHANNEL = "updates"
    private const val CHECK_EVERY = 12 * 3600_000L

    data class Release(val code: Long, val name: String, val apkUrl: String)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    fun currentCode(ctx: Context): Long {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    fun currentName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    /** Neueste Version auf GitHub (Netzwerk). */
    fun latest(): Release? {
        val o = JSONObject(String(Net.get(API)))
        val tag = o.optString("tag_name")
        val code = tag.substringAfterLast('.').toLongOrNull() ?: return null
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk")) {
                return Release(code, tag.removePrefix("v"), a.getString("browser_download_url"))
            }
        }
        return null
    }

    /** Gemerkte neuere Version, falls es eine gibt (ohne Netzwerk). */
    fun pending(ctx: Context): Release? {
        val p = prefs(ctx)
        val code = p.getLong("code", 0)
        if (code <= currentCode(ctx)) return null
        return Release(code, p.getString("name", "") ?: "", p.getString("url", "") ?: "")
    }

    fun remember(ctx: Context, r: Release) {
        prefs(ctx).edit().putLong("code", r.code).putString("name", r.name).putString("url", r.apkUrl)
            .putLong("checked", System.currentTimeMillis()).apply()
    }

    /** Im Hintergrund höchstens alle 12 Stunden nachsehen, bei neuer Version einmal benachrichtigen. */
    fun checkInBackground(ctx: Context) {
        val p = prefs(ctx)
        if (System.currentTimeMillis() - p.getLong("checked", 0) < CHECK_EVERY) return
        val r = latest() ?: return
        remember(ctx, r)
        if (r.code > currentCode(ctx) && p.getLong("notified", 0) != r.code) {
            notify(ctx, r)
            p.edit().putLong("notified", r.code).apply()
        }
    }

    private fun notify(ctx: Context, r: Release) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            ctx, 10, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = android.app.Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_cloud)
            .setContentTitle("Wetter-Widget: Update verfügbar")
            .setContentText("Version ${r.name} – zum Installieren antippen")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(1, n)
    }

    /** Lädt die APK herunter (Netzwerk). */
    fun download(ctx: Context, r: Release): File {
        val bytes = Net.get(r.apkUrl)
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        val f = File(dir, "wetter-widget.apk")
        f.writeBytes(bytes)
        return f
    }

    /** Öffnet die Android-Installation für die geladene APK. */
    fun install(activity: Activity, f: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", f)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.startActivity(i)
    }
}
