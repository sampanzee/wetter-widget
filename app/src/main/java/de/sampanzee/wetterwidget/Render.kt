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

object Radar {
    const val W = 900
    const val H = 480
    private const val Z = 7
    private const val TILE = 256.0
    private const val ESRI = "https://services.arcgisonline.com/ArcGIS/rest/services/Canvas"
    private const val R = 6378137.0
    private const val CX = 0.68

    fun file(ctx: Context) = File(ctx.filesDir, "radar.png")

    fun renderAndSave(ctx: Context, lat: Double, lon: Double) {
        val bmp = render(lat, lon)
        val tmp = File(ctx.filesDir, "radar.tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(file(ctx))
        bmp.recycle()
    }

    private fun render(lat: Double, lon: Double): Bitmap {
        val n = TILE * (1 shl Z)
        val s = sin(Math.toRadians(lat))
        val cx = (lon + 180.0) / 360.0 * n
        val cy = (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * n
        val left = cx - W * CX
        val top = cy - H * 0.5

        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(0xEE, 0xF0, 0xEA))

        // Helle Grundkarte (Esri Light Gray), Grenzen und Ortsnamen darüber
        val tiles = 1 shl Z
        var loaded = 0
        fun layer(name: String): Int {
            var ok = 0
            for (tx in floor(left / TILE).toInt()..floor((left + W) / TILE).toInt()) {
                for (ty in floor(top / TILE).toInt()..floor((top + H) / TILE).toInt()) {
                    if (ty < 0 || ty >= tiles) continue
                    val wx = ((tx % tiles) + tiles) % tiles
                    try {
                        val bytes = Net.get("$ESRI/$name/MapServer/tile/$Z/$ty/$wx")
                        val t = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                        c.drawBitmap(t, (tx * TILE - left).toFloat(), (ty * TILE - top).toFloat(), null)
                        t.recycle()
                        ok++
                    } catch (e: Exception) {
                        // Kachel fehlt, heller Grund bleibt
                    }
                }
            }
            return ok
        }
        loaded += layer("World_Light_Gray_Base")

        // DWD-Niederschlagsradar, gleicher Ausschnitt
        fun mx(px: Double) = px / n * 2 * PI * R - PI * R
        fun my(py: Double) = PI * R - py / n * 2 * PI * R
        val bbox = "${mx(left)},${my(top + H)},${mx(left + W)},${my(top)}"
        val stamp = System.currentTimeMillis() / 300_000L
        val url = "https://maps.dwd.de/geoserver/dwd/wms?service=WMS&version=1.1.1&request=GetMap" +
            "&layers=dwd:Niederschlagsradar&styles=&srs=EPSG:3857&bbox=$bbox&width=$W&height=$H" +
            "&format=image/png&transparent=true&_=$stamp"
        var radarOk = false
        try {
            val bytes = Net.get(url)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let {
                c.drawBitmap(it, 0f, 0f, Paint().apply { alpha = 225 })
                it.recycle()
                radarOk = true
            }
        } catch (e: Exception) {
            // ohne Radar weiter
        }
        loaded += layer("World_Light_Gray_Reference")
        if (loaded == 0 && !radarOk) throw java.io.IOException("Karte nicht erreichbar")

        // Standort
        val px = (W * CX).toFloat()
        val py = (H * 0.5).toFloat()
        c.drawCircle(px, py, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawCircle(px, py, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.rgb(0x1B, 0x2A, 0x55)
        })

        // Quellenangabe
        c.drawText("Karte: Esri, HERE, Garmin, © OpenStreetMap · Radar: DWD", W - 12f, 22f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, 60, 66, 80); textSize = 15f; textAlign = Paint.Align.RIGHT
        })

        // Weich nach links und unten ausblenden
        val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        fade.shader = LinearGradient(W * 0.10f, 0f, W * 0.62f, 0f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(90, 0, 0, 0), Color.argb(235, 0, 0, 0)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), fade)
        return bmp
    }
}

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
