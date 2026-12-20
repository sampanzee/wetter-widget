package de.sampanzee.wetterwidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/** Farbstimmung des Widgets je nach Wetter und Tageszeit. */
data class Look(val top: Int, val bottom: Int, val kind: String, val night: Boolean)

object Mood {
    private val NIGHT = Color.rgb(0x0E, 0x14, 0x28)

    fun of(icon: String?, lat: Double, lon: Double, now: Long): Look {
        val night = icon?.endsWith("night") == true || isNight(lat, lon, now)
        val kind = when (icon) {
            "clear-day", "clear-night" -> "clear"
            "partly-cloudy-day", "partly-cloudy-night" -> "partly"
            "fog" -> "fog"
            "rain" -> "rain"
            "sleet", "snow" -> "snow"
            "hail", "thunderstorm" -> "storm"
            null -> "none"
            else -> "cloudy"
        }
        var top: Int
        var bottom: Int
        when (kind) {
            "clear" -> { top = Color.rgb(0x3E, 0x7F, 0xC8); bottom = Color.rgb(0x27, 0x55, 0x93) }
            "partly" -> { top = Color.rgb(0x40, 0x68, 0x98); bottom = Color.rgb(0x2B, 0x44, 0x68) }
            "fog" -> { top = Color.rgb(0x5E, 0x66, 0x72); bottom = Color.rgb(0x3A, 0x40, 0x4A) }
            "rain" -> { top = Color.rgb(0x2F, 0x41, 0x5E); bottom = Color.rgb(0x1C, 0x27, 0x3A) }
            "snow" -> { top = Color.rgb(0x7E, 0x8C, 0xA3); bottom = Color.rgb(0x52, 0x5E, 0x73) }
            "storm" -> { top = Color.rgb(0x3B, 0x33, 0x52); bottom = Color.rgb(0x1E, 0x1A, 0x2E) }
            "none" -> { top = Color.rgb(0x1B, 0x20, 0x36); bottom = Color.rgb(0x14, 0x18, 0x2A) }
            else -> { top = Color.rgb(0x48, 0x52, 0x66); bottom = Color.rgb(0x2D, 0x33, 0x43) }
        }
        if (night && kind != "none") {
            top = mix(top, NIGHT, 0.55f)
            bottom = mix(bottom, NIGHT, 0.6f)
        }
        return Look(top, bottom, kind, night)
    }

    fun mix(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt(),
    )

    /** Grobe Sonnenstand-Rechnung: Nacht zwischen Sonnenunter- und -aufgang. */
    private fun isNight(lat: Double, lon: Double, now: Long): Boolean {
        val z = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), ZONE)
        val n = z.dayOfYear
        val decl = Math.toRadians(23.44) * sin(2 * Math.PI * (284 + n) / 365.0)
        val phi = Math.toRadians(lat)
        val x = (-tan(phi) * tan(decl)).coerceIn(-1.0, 1.0)
        val halfDay = Math.toDegrees(acos(x)) / 15.0
        val offset = z.offset.totalSeconds / 3600.0
        val noon = 12.0 - lon / 15.0 + offset
        val h = z.hour + z.minute / 60.0
        return h < noon - halfDay || h > noon + halfDay
    }

    /** Hintergrund mit Verlauf und einem ruhigen Akzent. */
    fun background(ctx: Context, wPx: Int, hPx: Int, look: Look): Bitmap {
        val scale = 0.75f
        val w = max(20, (wPx * scale).toInt())
        val h = max(20, (hPx * scale).toInt())
        val d = ctx.resources.displayMetrics.density * scale
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, w * 0.35f, h.toFloat(), look.top, look.bottom, Shader.TileMode.CLAMP)
            alpha = 215
        })

        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val area = min(w * 0.45f, w - 10f)
        when (look.kind) {
            "clear" -> if (look.night) {
                p.color = Color.argb(150, 255, 255, 255)
                val stars = floatArrayOf(0.30f, 0.12f, 0.42f, 0.28f, 0.22f, 0.55f, 0.08f, 0.70f, 0.38f, 0.62f, 0.16f, 0.36f)
                for (i in stars.indices step 2) c.drawCircle(stars[i] * w, stars[i + 1] * h, (if (i % 4 == 0) 1.4f else 1.0f) * d, p)
            } else {
                p.shader = RadialGradient(0f, 0f, h * 0.9f, Color.argb(70, 255, 236, 170), Color.argb(0, 255, 236, 170), Shader.TileMode.CLAMP)
                c.drawCircle(0f, 0f, h * 0.9f, p)
            }
            "partly" -> if (!look.night) {
                p.shader = RadialGradient(0f, 0f, h * 0.7f, Color.argb(45, 255, 236, 170), Color.argb(0, 255, 236, 170), Shader.TileMode.CLAMP)
                c.drawCircle(0f, 0f, h * 0.7f, p)
            }
            "rain" -> {
                p.color = Color.argb(46, 200, 225, 255)
                p.strokeWidth = 1.2f * d
                p.strokeCap = Paint.Cap.ROUND
                val len = 9 * d
                var i = 0
                var x = 14 * d
                while (x < area) {
                    val y = (0.18f + ((i * 37) % 60) / 100f) * h
                    c.drawLine(x, y, x - len * 0.35f, y + len, p)
                    x += 17 * d
                    i++
                }
            }
            "snow" -> {
                val flakes = floatArrayOf(0.06f, 0.20f, 0.17f, 0.58f, 0.29f, 0.14f, 0.36f, 0.48f, 0.12f, 0.80f, 0.42f, 0.30f)
                for (i in flakes.indices step 2) {
                    val r = (if (i % 4 == 0) 4.5f else 3.2f) * d
                    flake(c, flakes[i] * w, flakes[i + 1] * h, r, d)
                }
            }
            "fog" -> {
                p.color = Color.argb(28, 255, 255, 255)
                p.strokeWidth = 2.5f * d
                p.strokeCap = Paint.Cap.ROUND
                for (k in 0 until 3) {
                    val y = h * (0.42f + k * 0.11f)
                    c.drawLine(10 * d + k * 12 * d, y, area - k * 20 * d, y, p)
                }
            }
            "storm" -> {
                p.shader = RadialGradient(area * 0.6f, 0f, h * 0.6f, Color.argb(40, 200, 190, 255), Color.argb(0, 200, 190, 255), Shader.TileMode.CLAMP)
                c.drawCircle(area * 0.6f, 0f, h * 0.6f, p)
            }
        }
        return bmp
    }

    private fun flake(c: Canvas, x: Float, y: Float, r: Float, d: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(70, 255, 255, 255); strokeWidth = 1.1f * d; strokeCap = Paint.Cap.ROUND
        }
        for (k in 0 until 3) {
            val a = Math.PI / 3 * k
            val dx = (cos(a) * r).toFloat()
            val dy = (sin(a) * r).toFloat()
            c.drawLine(x - dx, y - dy, x + dx, y + dy, p)
        }
    }

    /** Farbe einer Temperatur: kalt blau, mild grün-gelb, heiß rot. Leicht gedämpft. */
    fun tempColor(t: Double): Int {
        val stops = doubleArrayOf(-10.0, 0.0, 10.0, 20.0, 28.0, 35.0)
        val cols = intArrayOf(
            Color.rgb(0x6E, 0x8F, 0xE0), Color.rgb(0x8F, 0xBF, 0xEA), Color.rgb(0xA7, 0xD3, 0xB4),
            Color.rgb(0xEA, 0xD0, 0x78), Color.rgb(0xEC, 0x98, 0x62), Color.rgb(0xDE, 0x5E, 0x5E),
        )
        if (t <= stops.first()) return cols.first()
        if (t >= stops.last()) return cols.last()
        for (i in 1 until stops.size) {
            if (t <= stops[i]) {
                val f = ((t - stops[i - 1]) / (stops[i] - stops[i - 1])).toFloat()
                return mix(cols[i - 1], cols[i], f)
            }
        }
        return cols.last()
    }
}
