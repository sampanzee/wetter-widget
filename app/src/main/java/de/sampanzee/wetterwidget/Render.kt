package de.sampanzee.wetterwidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object Chart {
    private val BAND = Color.argb(26, 255, 255, 255)
    private val GRID = Color.argb(64, 201, 209, 230)
    private val RAIN = Color.argb(190, 0x8B, 0xE6, 0xEE)
    private val LABEL = Color.rgb(0xD5, 0xDC, 0xEE)
    private val AXIS = Color.rgb(0x8E, 0x98, 0xB4)

    fun render(ctx: Context, w: Int, h: Int, weather: Weather?, now: Long, look: Look): Bitmap {
        val d = ctx.resources.displayMetrics.density
        val bmp = Bitmap.createBitmap(max(w, 10), max(h, 10), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        // Weicher Übergang: oben durchsichtig, nach unten in den Grundton
        val base = Mood.mix(look.bottom, Color.rgb(0x0E, 0x13, 0x26), 0.35f)
        val r = Color.red(base)
        val gr = Color.green(base)
        val bl = Color.blue(base)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.argb(0, r, gr, bl), Color.argb(165, r, gr, bl), Color.argb(210, r, gr, bl)),
                floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP)
        })

        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LABEL; textSize = 12 * d }
        val start = now
        val end = now + 24 * 3600_000L
        val hours = weather?.hours?.filter { it.t >= start - 3600_000L && it.t <= end + 3600_000L }.orEmpty()

        val pl = 0f
        val pr = w - 30 * d
        val pt = h * 0.30f
        val pb = h - 22 * d
        val pw = pr - pl
        val ph = pb - pt
        fun x(t: Long) = pl + (t - start).toFloat() / (end - start) * pw

        // Abschnitte zu je 6 Stunden, abwechselnd getönt
        var mark = ZonedDateTime.ofInstant(Instant.ofEpochMilli(start), ZONE).withMinute(0).withSecond(0).withNano(0)
        mark = mark.withHour(mark.hour / 6 * 6)
        val bandPaint = Paint().apply { color = BAND }
        val ticks = ArrayList<ZonedDateTime>()
        var m = mark
        while (m.toInstant().toEpochMilli() < end) {
            val a = max(pl, x(m.toInstant().toEpochMilli()))
            val next = m.plusHours(6)
            val b = min(pr, x(next.toInstant().toEpochMilli()))
            if ((m.hour / 6) % 2 == 0 && b > a) c.drawRect(a, pt, b, pb, bandPaint)
            if (next.toInstant().toEpochMilli() < end) ticks.add(next)
            m = next
        }

        if (hours.size < 2) {
            text.textAlign = Paint.Align.CENTER
            c.drawText("Noch keine Daten – tippen zum Laden", w / 2f, h / 2f, text)
            return bmp
        }

        val lo0 = hours.minOf { it.temp }
        val hi0 = hours.maxOf { it.temp }
        val span0 = hi0 - lo0
        val step = if (span0 <= 6) 2 else 5
        var lo = floor((lo0 - 1) / step) * step
        var hi = ceil((hi0 + 1) / step) * step
        if (hi - lo < step * 2) hi = lo + step * 2
        fun y(t: Double) = (pb - (t - lo) / (hi - lo) * (ph * 0.92)).toFloat()

        // Hilfslinien und Achse rechts
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GRID; strokeWidth = d; style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(2 * d, 4 * d), 0f)
        }
        val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AXIS; textSize = 11 * d; textAlign = Paint.Align.LEFT }
        var g = lo
        while (g <= hi + 0.01) {
            val yy = y(g)
            if (yy > pt + 4 * d) {
                c.drawLine(pl, yy, pr, yy, grid)
                c.drawText("${g.toInt()}°", pr + 5 * d, yy + 4 * d, axis)
            }
            g += step
        }

        // Niederschlag als Balken von unten
        val maxRain = max(2.0, hours.maxOf { it.rain })
        val rainPaint = Paint().apply { color = RAIN }
        for (hr in hours) {
            if (hr.rain <= 0.05) continue
            val a = max(pl, x(hr.t))
            val b = min(pr, x(hr.t + 3600_000L)) - 1
            if (b <= a) continue
            val bh = (min(1.0, hr.rain / maxRain) * ph * 0.45).toFloat()
            c.drawRect(a, pb - max(bh, 2 * d), b, pb, rainPaint)
        }

        // Temperaturkurve: weiches Band und Linie
        // Glatte Kurve (Catmull-Rom) statt Stufen zwischen den Stundenwerten
        val pts = hours.map { x(it.t) to y(it.temp) }
        val path = Path()
        path.moveTo(pts[0].first, pts[0].second)
        for (i in 0 until pts.size - 1) {
            val p0 = pts[max(i - 1, 0)]
            val p1 = pts[i]
            val p2 = pts[i + 1]
            val p3 = pts[min(i + 2, pts.size - 1)]
            path.cubicTo(
                p1.first + (p2.first - p0.first) / 6f, p1.second + (p2.second - p0.second) / 6f,
                p2.first - (p3.first - p1.first) / 6f, p2.second - (p3.second - p1.second) / 6f,
                p2.first, p2.second,
            )
        }
        // Farbe nach Temperatur: von unten (kalt) nach oben (warm)
        val steps = 8
        val cols = IntArray(steps + 1) { Mood.tempColor(lo + (hi - lo) * it / steps) }
        val pos = FloatArray(steps + 1) { it / steps.toFloat() }
        c.save()
        c.clipRect(pl, 0f, pr, pb)
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 10 * d; strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND; color = Color.argb(26, 220, 228, 245)
        })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.4f * d; strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND; alpha = 215
            shader = LinearGradient(0f, y(lo), 0f, y(hi), cols, pos, Shader.TileMode.CLAMP)
        })
        c.restore()

        // Punkt bei jetzt
        val before = hours.lastOrNull { it.t <= now }
        val after = hours.firstOrNull { it.t > now }
        val nowTemp = when {
            before != null && after != null -> before.temp + (after.temp - before.temp) * (now - before.t) / (after.t - before.t)
            before != null -> before.temp
            else -> hours.first().temp
        }
        val dotX = max(pl + 8 * d, x(now))
        c.drawCircle(dotX, y(nowTemp), 6.5f * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.bottom })
        c.drawCircle(dotX, y(nowTemp), 4.5f * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Mood.tempColor(nowTemp) })

        // Zeiten unten
        val ty = h - 6 * d
        text.textAlign = Paint.Align.LEFT
        c.drawText("Jetzt", 12 * d, ty, text)
        text.textAlign = Paint.Align.CENTER
        val jetztEnd = 12 * d + text.measureText("Jetzt") + 8 * d
        for (t in ticks) {
            val xx = x(t.toInstant().toEpochMilli())
            val label = "%02d:00".format(t.hour)
            val half = text.measureText(label) / 2
            if (xx - half < jetztEnd || xx + half > pr) continue
            c.drawText(label, xx, ty, text)
        }
        return bmp
    }
}
