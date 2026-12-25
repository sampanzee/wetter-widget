package de.sampanzee.wetterwidget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class WeatherWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        WidgetUi.updateAll(ctx)
        Sched.schedule(ctx)
        val w = Store.load(ctx)
        if (w == null || System.currentTimeMillis() - w.fetched > 15 * 60_000L) Sched.now(ctx)
    }

    override fun onEnabled(ctx: Context) {
        Sched.schedule(ctx)
        Sched.now(ctx)
    }

    override fun onDisabled(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(Sched.PERIODIC)
        Sched.stopTicks(ctx)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        WidgetUi.updateAll(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_REFRESH) Sched.now(ctx)
        if (intent.action == ACTION_TICK) {
            // Nur das passende Radarbild und den Jetzt-Punkt neu zeichnen, ohne Internet
            val pending = goAsync()
            Thread {
                try { WidgetUi.updateAll(ctx) } catch (e: Exception) { } finally { pending.finish() }
            }.start()
        }
    }

    companion object {
        const val ACTION_REFRESH = "de.sampanzee.wetterwidget.REFRESH"
        const val ACTION_TICK = "de.sampanzee.wetterwidget.TICK"
    }
}

class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        try {
            Repo.refresh(ctx)
            WidgetUi.updateAll(ctx)
            try { Updater.checkInBackground(ctx) } catch (e: Exception) { }
            Result.success()
        } catch (e: Exception) {
            Store.saveError(ctx, e.message ?: e.javaClass.simpleName)
            WidgetUi.updateAll(ctx)
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}

object Sched {
    const val PERIODIC = "wetter-periodic"
    private const val NOW = "wetter-now"
    private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private const val TICK_MS = 5 * 60_000L

    private fun tickIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, WeatherWidget::class.java).setAction(WeatherWidget.ACTION_TICK)
        return PendingIntent.getBroadcast(ctx, 4, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Alle 5 Minuten das Radarbild weiterschalten. RTC weckt das Handy nicht auf:
     *  bei ausgeschaltetem Bildschirm passiert nichts, beim Einschalten wird nachgeholt. */
    fun startTicks(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + TICK_MS, TICK_MS, tickIntent(ctx))
    }

    fun stopTicks(ctx: Context) {
        ctx.getSystemService(AlarmManager::class.java)?.cancel(tickIntent(ctx))
    }

    fun schedule(ctx: Context) {
        startTicks(ctx)
        val req = PeriodicWorkRequestBuilder<UpdateWorker>(30, TimeUnit.MINUTES).setConstraints(net).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun now(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<UpdateWorker>().setConstraints(net).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
    }
}

object WidgetUi {
    private const val DWD = "de.dwd.warnapp"

    fun updateAll(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, WeatherWidget::class.java))
        if (ids.isEmpty()) return
        val w = Store.load(ctx)
        val err = Store.error(ctx)
        val now = System.currentTimeMillis()
        val radar = try { Radar.compose(ctx, now) } catch (e: Exception) { null }
        val d = ctx.resources.displayMetrics.density

        for (id in ids) {
            val opts = mgr.getAppWidgetOptions(id)
            val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
            val maxW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
            val wDp = maxOf(minW, maxW).takeIf { it > 0 } ?: 360
            val hDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: 190
            val chartDp = (hDp - 100).coerceIn(60, 120)
            val look = Mood.of(w?.nowIcon, w?.lat ?: 52.37, w?.lon ?: 9.73, now)

            val rv = RemoteViews(ctx.packageName, R.layout.widget)
            if (w != null) {
                rv.setTextViewText(R.id.place, w.place)
                rv.setTextViewText(R.id.temp, "${w.nowFeel.roundToInt()}°C")
                rv.setImageViewResource(R.id.icon, Repo.iconRes(w.nowIcon))
                val today = w.hours.filter { java.time.ZonedDateTime.ofInstant(Instant.ofEpochMilli(it.t), ZONE).toLocalDate() == java.time.LocalDate.now(ZONE) }
                val range = if (today.isNotEmpty()) " · ${today.maxOf { it.temp }.roundToInt()}° / ${today.minOf { it.temp }.roundToInt()}°" else ""
                val stale = now - w.fetched > 2 * 3600_000L
                val cond = if (stale) "Stand " + DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(w.fetched).atZone(ZONE))
                else "gefühlt$range"
                rv.setTextViewText(R.id.cond, cond)
            } else {
                rv.setTextViewText(R.id.place, "Standort")
                rv.setTextViewText(R.id.temp, "–")
                rv.setTextViewText(R.id.cond, if (err != null) "Laden fehlgeschlagen" else "Lädt …")
            }
            if (radar != null) rv.setImageViewBitmap(R.id.radar, radar)
            val label = if (radar == null) Radar.NO_RADAR else Radar.lastLabel
            val alert = label == Radar.NO_RADAR
            rv.setTextViewText(R.id.radarTime, label)
            rv.setTextColor(R.id.radarTime, if (alert) android.graphics.Color.WHITE else android.graphics.Color.rgb(0x2A, 0x33, 0x48))
            rv.setInt(R.id.radarTime, "setBackgroundResource", if (alert) R.drawable.pill_alert else R.drawable.pill)
            rv.setViewVisibility(R.id.radarTime, if (label.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE)

            rv.setImageViewBitmap(R.id.bg, Mood.background(ctx, (wDp * d).roundToInt(), (hDp * d).roundToInt(), look))
            val chart = Chart.render(ctx, (wDp * d).roundToInt(), (chartDp * d).roundToInt(), w, now, look)
            rv.setImageViewBitmap(R.id.chart, chart)
            if (Build.VERSION.SDK_INT >= 31) rv.setViewLayoutHeight(R.id.chart, chartDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)

            // Überall die Wetter-App, nur die Uhrzeit öffnet die Wecker
            val weather = dwd(ctx)
            rv.setOnClickPendingIntent(android.R.id.background, weather)
            rv.setOnClickPendingIntent(R.id.radar, weather)
            rv.setOnClickPendingIntent(R.id.chart, weather)
            rv.setOnClickPendingIntent(R.id.clock, alarms(ctx))
            mgr.updateAppWidget(id, rv)
        }
    }

    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun alarms(ctx: Context): PendingIntent {
        val pm = ctx.packageManager
        val show = Intent(AlarmClock.ACTION_SHOW_ALARMS)
        val chosen = Store.app(ctx, Store.CLOCK_APP)?.let { pm.getLaunchIntentForPackage(it) }
        val i = when {
            chosen != null -> chosen
            pm.getLaunchIntentForPackage(SAMSUNG_CLOCK) != null -> show.setPackage(SAMSUNG_CLOCK).takeIf { it.resolveActivity(pm) != null }
                ?: pm.getLaunchIntentForPackage(SAMSUNG_CLOCK)!!
            show.resolveActivity(pm) != null -> show
            else -> pm.getLaunchIntentForPackage(GOOGLE_CLOCK) ?: show
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(ctx, 1, i, FLAGS)
    }

    private const val SAMSUNG_CLOCK = "com.sec.android.app.clockpackage"
    private const val GOOGLE_CLOCK = "com.google.android.deskclock"

    private fun dwd(ctx: Context): PendingIntent {
        val pm = ctx.packageManager
        val i = Store.app(ctx, Store.RADAR_APP)?.let { pm.getLaunchIntentForPackage(it) }
            ?: pm.getLaunchIntentForPackage(DWD)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$DWD"))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(ctx, 2, i, FLAGS)
    }

    private fun refresh(ctx: Context): PendingIntent {
        val i = Intent(ctx, WeatherWidget::class.java).setAction(WeatherWidget.ACTION_REFRESH)
        return PendingIntent.getBroadcast(ctx, 3, i, FLAGS)
    }
}
