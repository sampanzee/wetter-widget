package de.sampanzee.wetterwidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

/**
 * Regenradar: Die Grundkarte wird nur einmal pro Ort geladen und gespeichert.
 * Bei jeder Aktualisierung kommen die Radarbilder der nächsten gut 60 Minuten (alle 5 Minuten,
 * Messung und DWD-Prognose) als kleine Rasterdaten. Das Widget zeigt dann ohne Internet
 * jeweils das Bild, das zur aktuellen Uhrzeit passt.
 */
object Radar {
    const val W = 900
    const val H = 480
    private const val Z = 7
    private const val TILE = 256.0
    private const val CX = 0.68
    private const val ESRI = "https://services.arcgisonline.com/ArcGIS/rest/services/Canvas"

    // Auflösung der Regen-Ebene (wird weich auf W×H hochgezogen)
    private const val OW = 450
    private const val OH = 240

    // RADOLAN-Gitter (polarstereografisch, 1 km), Ecke Nordwest = Pixel (0, 0)
    private const val RE = 6370.04
    private val L0 = Math.toRadians(10.0)
    private val SIN60 = sin(Math.toRadians(60.0))
    private const val GRID_W = 1100
    private const val GRID_H = 1200
    private val X0: Double
    private val Y0: Double
    private const val XS = 1099.0 / 1096.13
    private const val YS = 1199.0 / 1199.39

    init {
        val nw = project(55.86208711, 1.463301510)
        X0 = nw[0]
        Y0 = nw[1]
    }

    private fun project(lat: Double, lon: Double): DoubleArray {
        val p = Math.toRadians(lat)
        val l = Math.toRadians(lon)
        val m = (1 + SIN60) / (1 + sin(p))
        return doubleArrayOf(RE * m * cos(p) * sin(l - L0), -RE * m * cos(p) * cos(l - L0))
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, "radar").apply { mkdirs() }
    private fun baseFile(ctx: Context) = File(dir(ctx), "base.png")
    private fun metaFile(ctx: Context) = File(dir(ctx), "meta.json")

    private fun world(lat: Double, lon: Double): DoubleArray {
        val n = TILE * (1 shl Z)
        val s = sin(Math.toRadians(lat))
        return doubleArrayOf((lon + 180.0) / 360.0 * n, (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * n)
    }

    /** Wird bei jeder Aktualisierung aufgerufen (im Hintergrund, mit Internet). */
    fun refresh(ctx: Context, lat: Double, lon: Double) {
        val meta = try { JSONObject(metaFile(ctx).readText()) } catch (e: Exception) { JSONObject() }
        val oldLat = meta.optDouble("lat", 999.0)
        val oldLon = meta.optDouble("lon", 999.0)
        val moved = distanceKm(lat, lon, oldLat, oldLon) > 3.0
        val old = System.currentTimeMillis() - meta.optLong("baseAt", 0) > 60L * 86400_000L
        var bLat = oldLat
        var bLon = oldLon
        if (moved || old || !baseFile(ctx).exists()) {
            renderBase(ctx, lat, lon)
            bLat = lat
            bLon = lon
            meta.put("lat", lat).put("lon", lon).put("baseAt", System.currentTimeMillis())
        }
        val fetched = System.currentTimeMillis()
        try {
            fetchFrames(ctx, bLat, bLon)
        } catch (e: Exception) {
            fallbackFrame(ctx, bLat, bLon, fetched)
        }
        meta.put("fetched", fetched)
        metaFile(ctx).writeText(meta.toString())
    }

    private fun distanceKm(a: Double, b: Double, c: Double, d: Double): Double {
        if (c > 90) return 9999.0
        val dy = (a - c) * 111.0
        val dx = (b - d) * 111.0 * cos(Math.toRadians(a))
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun renderBase(ctx: Context, lat: Double, lon: Double) {
        val (cx, cy) = world(lat, lon).let { it[0] to it[1] }
        val left = cx - W * CX
        val top = cy - H * 0.5
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(0xEE, 0xF0, 0xEA))
        val tiles = 1 shl Z
        var loaded = 0
        for (name in listOf("World_Light_Gray_Base", "World_Light_Gray_Reference")) {
            for (tx in floor(left / TILE).toInt()..floor((left + W) / TILE).toInt()) {
                for (ty in floor(top / TILE).toInt()..floor((top + H) / TILE).toInt()) {
                    if (ty < 0 || ty >= tiles) continue
                    val wx = ((tx % tiles) + tiles) % tiles
                    try {
                        val bytes = Net.get("$ESRI/$name/MapServer/tile/$Z/$ty/$wx")
                        val t = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                        c.drawBitmap(t, (tx * TILE - left).toFloat(), (ty * TILE - top).toFloat(), null)
                        t.recycle()
                        loaded++
                    } catch (e: Exception) {
                        // Kachel fehlt, heller Grund bleibt
                    }
                }
            }
        }
        if (loaded == 0) throw java.io.IOException("Karte nicht erreichbar")
        save(bmp, baseFile(ctx))
        bmp.recycle()
    }

    /** Für jedes Pixel der Regen-Ebene: Index im RADOLAN-Ausschnitt (oder -1). */
    private class Mapping(val idx: IntArray, val top: Int, val left: Int, val bottom: Int, val right: Int)

    private fun mapping(lat: Double, lon: Double): Mapping {
        val (cx, cy) = world(lat, lon).let { it[0] to it[1] }
        val left = cx - W * CX
        val top = cy - H * 0.5
        val n = TILE * (1 shl Z)
        val cols = IntArray(OW * OH) { -1 }
        val rows = IntArray(OW * OH) { -1 }
        var minC = Int.MAX_VALUE; var maxC = -1; var minR = Int.MAX_VALUE; var maxR = -1
        val startX = (OW * 0.08).toInt() // ganz links ist das Radar ohnehin ausgeblendet
        for (oy in 0 until OH) {
            val py = top + (oy + 0.5) * H / OH
            val la = Math.toDegrees(atan(sinh(PI * (1 - 2 * py / n))))
            for (ox in startX until OW) {
                val px = left + (ox + 0.5) * W / OW
                val lo = px / n * 360.0 - 180.0
                val xy = project(la, lo)
                val col = ((xy[0] - X0) * XS).roundToInt()
                val row = ((Y0 - xy[1]) * YS).roundToInt()
                if (col < 0 || col >= GRID_W || row < 0 || row >= GRID_H) continue
                val i = oy * OW + ox
                cols[i] = col; rows[i] = row
                if (col < minC) minC = col; if (col > maxC) maxC = col
                if (row < minR) minR = row; if (row > maxR) maxR = row
            }
        }
        val idx = IntArray(OW * OH) { -1 }
        if (maxC < 0) return Mapping(idx, 0, 0, -1, -1)
        val bw = maxC - minC + 1
        for (i in idx.indices) if (cols[i] >= 0) idx[i] = (rows[i] - minR) * bw + (cols[i] - minC)
        return Mapping(idx, minR, minC, maxR, maxC)
    }

    private fun fetchFrames(ctx: Context, lat: Double, lon: Double) {
        val m = mapping(lat, lon)
        if (m.bottom < m.top) throw java.io.IOException("Ort außerhalb des Radars")
        val now = System.currentTimeMillis()
        val from = Instant.ofEpochMilli(now - 15 * 60_000L).toString()
        val to = Instant.ofEpochMilli(now + 75 * 60_000L).toString()
        val url = "https://api.brightsky.dev/radar?bbox=${m.top},${m.left},${m.bottom},${m.right}" +
            "&date=$from&last_date=$to&format=compressed"
        val json = JSONObject(String(Net.get(url)))
        val arr = json.getJSONArray("radar")
        if (arr.length() == 0) throw java.io.IOException("Keine Radardaten")
        val bw = m.right - m.left + 1
        val bh = m.bottom - m.top + 1
        val keep = HashSet<String>()
        val pixels = IntArray(OW * OH)
        for (k in 0 until arr.length()) {
            val f = arr.getJSONObject(k)
            val t = java.time.OffsetDateTime.parse(f.getString("timestamp")).toInstant().toEpochMilli()
            val values = decode(f.getString("precipitation_5"), bw * bh)
            for (i in pixels.indices) {
                val j = m.idx[i]
                pixels[i] = if (j < 0 || j >= values.size) 0 else color(values[j].toInt())
            }
            val bmp = Bitmap.createBitmap(pixels, OW, OH, Bitmap.Config.ARGB_8888)
            val name = "f_$t.png"
            save(bmp, File(dir(ctx), name))
            bmp.recycle()
            keep.add(name)
        }
        dir(ctx).listFiles()?.forEach { if (it.name.startsWith("f_") && it.name !in keep) it.delete() }
    }

    private fun decode(b64: String, count: Int): ShortArray {
        val raw = Base64.decode(b64, Base64.DEFAULT)
        val inf = Inflater()
        inf.setInput(raw)
        val out = ByteArrayOutputStream(count * 2)
        val buf = ByteArray(65536)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        val bb = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        val s = ShortArray(bb.remaining() / 2)
        bb.asShortBuffer().get(s)
        return s
    }

    /** Farben ähnlich der WarnWetter-App, nach Regenmenge in mm pro Stunde. */
    private fun color(v: Int): Int {
        val mmh = v * 0.12
        return when {
            mmh < 0.1 -> 0
            mmh < 0.5 -> Color.argb(190, 0x86, 0xDC, 0xEC)
            mmh < 1.0 -> Color.argb(215, 0x4C, 0xC4, 0xDC)
            mmh < 2.0 -> Color.argb(232, 0x46, 0xB4, 0x5E)
            mmh < 5.0 -> Color.argb(242, 0x24, 0x92, 0x3A)
            mmh < 10.0 -> Color.argb(246, 0xE6, 0xD0, 0x30)
            mmh < 20.0 -> Color.argb(248, 0xEE, 0x92, 0x2E)
            mmh < 50.0 -> Color.argb(250, 0xD8, 0x3A, 0x2E)
            else -> Color.argb(250, 0xB8, 0x3C, 0xC2)
        }
    }

    /** Ersatz, falls die Rasterdaten nicht kommen: aktuelles Bild vom DWD-Kartendienst. */
    private fun fallbackFrame(ctx: Context, lat: Double, lon: Double, now: Long) {
        val n = TILE * (1 shl Z)
        val (cx, cy) = world(lat, lon).let { it[0] to it[1] }
        val left = cx - W * CX
        val top = cy - H * 0.5
        val r = 6378137.0
        fun mx(px: Double) = px / n * 2 * PI * r - PI * r
        fun my(py: Double) = PI * r - py / n * 2 * PI * r
        val bbox = "${mx(left)},${my(top + H)},${mx(left + W)},${my(top)}"
        val url = "https://maps.dwd.de/geoserver/dwd/wms?service=WMS&version=1.1.1&request=GetMap" +
            "&layers=dwd:Niederschlagsradar&styles=&srs=EPSG:3857&bbox=$bbox&width=$OW&height=$OH" +
            "&format=image/png&transparent=true&_=${now / 300_000L}"
        val bytes = Net.get(url)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        dir(ctx).listFiles()?.forEach { if (it.name.startsWith("f_")) it.delete() }
        save(bmp, File(dir(ctx), "f_${now / 300_000L * 300_000L}.png"))
        bmp.recycle()
    }

    private fun save(bmp: Bitmap, f: File) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }

    /** Setzt das Bild für die aktuelle Uhrzeit zusammen – ohne Internet. */
    fun compose(ctx: Context, now: Long): Bitmap? {
        val baseF = baseFile(ctx)
        if (!baseF.exists()) return null
        val base = BitmapFactory.decodeFile(baseF.path) ?: return null
        val bmp = base.copy(Bitmap.Config.ARGB_8888, true)
        base.recycle()
        val c = Canvas(bmp)

        val frames = dir(ctx).listFiles()?.filter { it.name.startsWith("f_") && it.name.endsWith(".png") }
            ?.mapNotNull { f -> f.name.removePrefix("f_").removeSuffix(".png").toLongOrNull()?.let { it to f } }
            ?.sortedBy { it.first }.orEmpty()
        val frame = frames.lastOrNull { it.first <= now + 150_000L }?.takeIf { now - it.first < 45 * 60_000L }
        if (frame != null) {
            BitmapFactory.decodeFile(frame.second.path)?.let {
                c.drawBitmap(it, null, Rect(0, 0, W, H), Paint(Paint.FILTER_BITMAP_FLAG))
                it.recycle()
            }
        }

        val px = (W * CX).toFloat()
        val py = (H * 0.5).toFloat()
        c.drawCircle(px, py, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawCircle(px, py, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.rgb(0x1B, 0x2A, 0x55)
        })


        val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        fade.shader = LinearGradient(W * 0.10f, 0f, W * 0.62f, 0f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(90, 0, 0, 0), Color.argb(235, 0, 0, 0)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), fade)
        lastLabel = label(ctx, frame?.first)
        return bmp
    }

    /** Beschriftung des gezeigten Radarbilds, z. B. „Radar 10:25“ oder „Prognose 10:40“. */
    const val NO_RADAR = "Kein aktuelles Radar"

    @Volatile var lastLabel: String = ""
        private set

    private fun label(ctx: Context, t: Long?): String {
        if (t == null) return NO_RADAR
        val meta = try { JSONObject(metaFile(ctx).readText()) } catch (e: Exception) { JSONObject() }
        val hm = DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(t).atZone(ZONE))
        return if (t > meta.optLong("fetched", 0)) "Prognose $hm" else "Radar $hm"
    }
}
