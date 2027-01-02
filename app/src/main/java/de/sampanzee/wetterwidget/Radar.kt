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
    const val W = 1200
    const val H = 640
    private const val Z = 8
    private const val TILE = 256.0
    private const val CX = 0.68
    private const val ESRI = "https://services.arcgisonline.com/ArcGIS/rest/services/Canvas"

    // Auflösung der Regen-Ebene (wird weich auf W×H hochgezogen)
    private const val OW = 600
    private const val OH = 320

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
        val old = System.currentTimeMillis() - meta.optLong("baseAt", 0) > 60L * 86400_000L || meta.optInt("z", 0) != Z || meta.optInt("v", 0) != 2
        var bLat = oldLat
        var bLon = oldLon
        if (moved || old || !baseFile(ctx).exists()) {
            renderBase(ctx, lat, lon)
            bLat = lat
            bLon = lon
            meta.put("lat", lat).put("lon", lon).put("baseAt", System.currentTimeMillis()).put("z", Z).put("v", 2)
        }
        val fetched = System.currentTimeMillis()
        try {
            fetchFrames(ctx, bLat, bLon)
        } catch (e: Exception) {
            fallbackFrame(ctx, bLat, bLon, fetched)
        }
        try {
            fetchTypes(ctx, bLat, bLon)
        } catch (e: Exception) {
            // ohne Niederschlagsart weiter (dann nach Temperatur)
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
        // Eigene Ortsnamen (größer, nur Städte); klappt das nicht, Esri-Beschriftung als Ersatz
        val ownLabels = try { fetchLabels(ctx, left, top); true } catch (e: Exception) { labelsFile(ctx).delete(); false }
        val layers = if (ownLabels) listOf("World_Light_Gray_Base") else listOf("World_Light_Gray_Base", "World_Light_Gray_Reference")
        for (name in layers) {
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
            mmh < 0.2 -> Color.argb(185, 0x9C, 0xF0, 0xF6)
            mmh < 0.5 -> Color.argb(198, 0x5E, 0xE4, 0xEF)
            mmh < 1.0 -> Color.argb(225, 0x5E, 0xC6, 0x96)
            mmh < 2.0 -> Color.argb(235, 0x48, 0xAA, 0x5C)
            mmh < 5.0 -> Color.argb(242, 0x2E, 0x8C, 0x40)
            mmh < 10.0 -> Color.argb(246, 0xA6, 0xCE, 0x3C)
            mmh < 20.0 -> Color.argb(248, 0xEE, 0xD6, 0x36)
            mmh < 50.0 -> Color.argb(250, 0xEE, 0x8E, 0x2E)
            mmh < 100.0 -> Color.argb(250, 0xD8, 0x3A, 0x2E)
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
        var overlay: Bitmap? = null
        if (frame != null) {
            overlay = BitmapFactory.decodeFile(frame.second.path)
            overlay?.let { c.drawBitmap(it, null, Rect(0, 0, W, H), Paint(Paint.FILTER_BITMAP_FLAG)) }
        }

        val px = (W * CX).toFloat()
        val py = (H * 0.5).toFloat()
        c.drawCircle(px, py, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawCircle(px, py, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.rgb(0x1B, 0x2A, 0x55)
        })


        val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        fade.shader = LinearGradient(W * 0.10f, 0f, W * 0.62f, 0f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(90, 0, 0, 0), Color.argb(235, 0, 0, 0)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), fade)
        // Symbole erst nach dem Ausblenden, damit sie kräftig bleiben
        if (overlay != null && frame != null) {
            try { drawSymbols(ctx, c, overlay, frame.first) } catch (e: Exception) { }
            overlay.recycle()
        }
        try { drawLabels(ctx, c) } catch (e: Exception) { }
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

    // --- Niederschlagsart (Schnee, Regen, Gewitter) aus dem DWD-Modell über Open-Meteo ---

    private fun typesFile(ctx: Context) = File(dir(ctx), "types.json")
    private const val GX = 8
    private const val GY = 5

    /** Holt für ein Raster von Punkten auf dem Kartenausschnitt Wettercode und Temperatur je Stunde. */
    private fun fetchTypes(ctx: Context, lat: Double, lon: Double) {
        val n = TILE * (1 shl Z)
        val (cx, cy) = world(lat, lon).let { it[0] to it[1] }
        val left = cx - W * CX
        val top = cy - H * 0.5
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        val lats = ArrayList<String>()
        val lons = ArrayList<String>()
        for (gy in 0 until GY) for (gx in 0 until GX) {
            val x = W * (0.16 + 0.84 * (gx + 0.5) / GX)
            val y = H * (gy + 0.5) / GY
            val la = Math.toDegrees(atan(sinh(PI * (1 - 2 * (top + y) / n))))
            val lo = (left + x) / n * 360.0 - 180.0
            xs.add(x); ys.add(y)
            lats.add("%.3f".format(java.util.Locale.US, la)); lons.add("%.3f".format(java.util.Locale.US, lo))
        }
        val url = "https://api.open-meteo.com/v1/dwd-icon?latitude=${lats.joinToString(",")}&longitude=${lons.joinToString(",")}" +
            "&hourly=weather_code,temperature_2m,precipitation,snowfall&forecast_days=2&timezone=GMT&timeformat=unixtime"
        val body = String(Net.get(url)).trim()
        val arr = if (body.startsWith("[")) org.json.JSONArray(body) else org.json.JSONArray().put(JSONObject(body))
        val out = JSONObject()
        val pts = org.json.JSONArray()
        for (i in 0 until minOf(arr.length(), xs.size)) {
            val h = arr.getJSONObject(i).getJSONObject("hourly")
            pts.put(JSONObject().put("x", xs[i]).put("y", ys[i])
                .put("t", h.getJSONArray("time")).put("c", h.getJSONArray("weather_code")).put("temp", h.getJSONArray("temperature_2m"))
                .put("p", h.optJSONArray("precipitation") ?: org.json.JSONArray()).put("s", h.optJSONArray("snowfall") ?: org.json.JSONArray()))
        }
        out.put("points", pts)
        typesFile(ctx).writeText(out.toString())
    }

    private class TypePoint(val x: Float, val y: Float, val times: LongArray, val codes: IntArray, val temps: DoubleArray, val precip: DoubleArray, val snow: DoubleArray)

    private var typesCache: Pair<Long, List<TypePoint>>? = null

    private fun loadTypes(ctx: Context): List<TypePoint> {
        val f = typesFile(ctx)
        if (!f.exists()) return emptyList()
        typesCache?.let { if (it.first == f.lastModified()) return it.second }
        val pts = JSONObject(f.readText()).getJSONArray("points")
        val list = (0 until pts.length()).map { k ->
            val p = pts.getJSONObject(k)
            val t = p.getJSONArray("t"); val c = p.getJSONArray("c"); val tp = p.getJSONArray("temp")
            val pr = p.optJSONArray("p") ?: org.json.JSONArray(); val sn = p.optJSONArray("s") ?: org.json.JSONArray()
            TypePoint(
                p.getDouble("x").toFloat(), p.getDouble("y").toFloat(),
                LongArray(t.length()) { t.getLong(it) * 1000L },
                IntArray(c.length()) { if (c.isNull(it)) -1 else c.getInt(it) },
                DoubleArray(tp.length()) { if (tp.isNull(it)) 5.0 else tp.getDouble(it) },
                DoubleArray(pr.length()) { if (pr.isNull(it)) 0.0 else pr.getDouble(it) },
                DoubleArray(sn.length()) { if (sn.isNull(it)) 0.0 else sn.getDouble(it) },
            )
        }
        typesCache = f.lastModified() to list
        return list
    }

    private const val RAIN = 0
    private const val SNOW = 1
    private const val MIXED = 2
    private const val STORM = 3

    private fun typeAt(pts: List<TypePoint>, x: Float, y: Float, t: Long): Int {
        var best: TypePoint? = null
        var bd = Float.MAX_VALUE
        for (p in pts) {
            val d = (p.x - x) * (p.x - x) + (p.y - y) * (p.y - y)
            if (d < bd) { bd = d; best = p }
        }
        val p = best ?: return RAIN
        var i = p.times.indexOfLast { it <= t }
        if (i < 0) i = 0
        val code = p.codes.getOrElse(i) { -1 }
        val temp = p.temps.getOrElse(i) { 5.0 }
        if (code == 95 || code == 96 || code == 99) return STORM
        // Anteil Schnee am Modell-Niederschlag: Schneehöhe in cm / 7 * 10 = Wasser in mm
        val pr = p.precip.getOrElse(i) { 0.0 }
        val sn = p.snow.getOrElse(i) { 0.0 } * 10.0 / 7.0
        if (pr > 0.05) {
            val share = (sn / pr).coerceIn(0.0, 1.0)
            return when {
                share >= 0.6 -> SNOW
                share >= 0.2 -> MIXED
                else -> if (temp <= 0.5) MIXED else RAIN
            }
        }
        return when (code) {
            71, 73, 75, 77, 85, 86 -> SNOW
            56, 57, 66, 67 -> MIXED
            else -> if (temp <= 1.0) SNOW else if (temp <= 3.0) MIXED else RAIN
        }
    }

    /** Kleine weiße Symbole, locker gestreut wie in der WarnWetter-App. */
    private fun drawSymbols(ctx: Context, c: Canvas, overlay: Bitmap, t: Long) {
        val pts = loadTypes(ctx)
        val step = 24
        var row = 0
        var y = step / 2
        while (y < H) {
            var x = if (row % 2 == 0) step / 2 else step
            while (x < W) {
                val h = ((x * 73856093) xor (y * 19349663)) and 0x7fffffff
                val jx = x + (h % 13) - 6
                val jy = y + ((h / 13) % 13) - 6
                val a = ((jx - W * 0.22f) / (W * 0.2f)).coerceIn(0f, 1f)
                if (a > 0.02f) {
                    val ox = (jx * OW / W).coerceIn(0, OW - 1)
                    val oy = (jy * OH / H).coerceIn(0, OH - 1)
                    val alpha = Color.alpha(overlay.getPixel(ox, oy))
                    // leichter Niederschlag (blasses Cyan) nur vereinzelt, stärkerer dichter
                    val keep = if (alpha == 0) 0 else if (alpha < 200) 35 else 75
                    if ((h / 169) % 100 < keep) {
                        val fx = jx.toFloat()
                        val fy = jy.toFloat()
                        c.save()
                        c.scale(1.25f, 1.25f, fx, fy)
                        when (typeAt(pts, fx, fy, t)) {
                            SNOW -> star(c, fx, fy, a)
                            MIXED -> if ((h / 16900) % 2 == 0) star(c, fx, fy, a) else drop(c, fx, fy, a)
                            STORM -> lightning(c, fx, fy, a)
                            else -> drop(c, fx, fy, a)
                        }
                        c.restore()
                    }
                }
                x += step
            }
            y += step
            row++
        }
    }

    private fun shadow(a: Float, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb((55 * a).toInt(), 15, 30, 50); strokeWidth = w; strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun ink(a: Float, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb((245 * a).toInt(), 255, 255, 255); strokeWidth = w; strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun star(c: Canvas, x: Float, y: Float, a: Float) {
        val r = 4.6f
        for (p in listOf(shadow(a, 3.2f), ink(a, 1.7f))) {
            for (k in 0 until 3) {
                val ang = PI / 3 * k + PI / 6
                val dx = (cos(ang) * r).toFloat()
                val dy = (sin(ang) * r).toFloat()
                c.drawLine(x - dx, y - dy, x + dx, y + dy, p)
            }
        }
    }

    private fun drop(c: Canvas, x: Float, y: Float, a: Float) {
        val path = android.graphics.Path()
        path.moveTo(x, y - 5f)
        path.cubicTo(x + 1.3f, y - 2.7f, x + 3.3f, y - 0.3f, x + 3.3f, y + 1.7f)
        path.cubicTo(x + 3.3f, y + 3.7f, x + 1.7f, y + 5f, x, y + 5f)
        path.cubicTo(x - 1.7f, y + 5f, x - 3.3f, y + 3.7f, x - 3.3f, y + 1.7f)
        path.cubicTo(x - 3.3f, y - 0.3f, x - 1.3f, y - 2.7f, x, y - 5f)
        path.close()
        c.drawPath(path, shadow(a, 1.6f).apply { style = Paint.Style.STROKE })
        c.drawPath(path, ink(a, 0f).apply { style = Paint.Style.FILL })
    }

    private fun lightning(c: Canvas, x: Float, y: Float, a: Float) {
        val path = android.graphics.Path()
        path.moveTo(x + 2.5f, y - 9f)
        path.lineTo(x - 5f, y + 1.5f)
        path.lineTo(x, y + 1.5f)
        path.lineTo(x - 2.5f, y + 9f)
        path.lineTo(x + 6f, y - 2.5f)
        path.lineTo(x + 1f, y - 2.5f)
        path.close()
        c.drawPath(path, shadow(a, 1.6f).apply { style = Paint.Style.STROKE })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb((250 * a).toInt(), 0xFF, 0xE0, 0x4A) })
    }

    // --- Ortsnamen aus OpenStreetMap (Overpass), nur größere Städte ---

    private fun labelsFile(ctx: Context) = File(dir(ctx), "labels.json")

    private fun fetchLabels(ctx: Context, left: Double, top: Double) {
        val n = TILE * (1 shl Z)
        fun lat(py: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * py / n))))
        fun lon(px: Double) = px / n * 360.0 - 180.0
        val s = lat(top + H); val nn = lat(top); val w = lon(left); val e = lon(left + W)
        val q = "[out:json][timeout:25];node[\"place\"~\"^(city|town)$\"]" +
            "(%.4f,%.4f,%.4f,%.4f);out body;".format(java.util.Locale.US, s, w, nn, e)
        val url = "https://overpass-api.de/api/interpreter?data=" + java.net.URLEncoder.encode(q, "UTF-8")
        val els = JSONObject(String(Net.get(url))).getJSONArray("elements")
        class Place(val name: String, val x: Float, val y: Float, val pop: Int, val city: Boolean)
        val places = ArrayList<Place>()
        for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val tags = el.optJSONObject("tags") ?: continue
            val name = tags.optString("name:de").ifEmpty { tags.optString("name") }
            if (name.isEmpty()) continue
            val pop = tags.optString("population").filter { it.isDigit() }.toIntOrNull() ?: 0
            val city = tags.optString("place") == "city"
            if (!city && pop < 30000) continue
            val wx = world(el.getDouble("lat"), el.getDouble("lon"))
            places.add(Place(name, (wx[0] - left).toFloat(), (wx[1] - top).toFloat(), if (city && pop == 0) 100000 else pop, city || pop >= 100000))
        }
        places.sortByDescending { it.pop }
        val arr = org.json.JSONArray()
        for (p in places) arr.put(JSONObject().put("name", p.name).put("x", p.x).put("y", p.y).put("big", p.city))
        labelsFile(ctx).writeText(arr.toString())
    }

    /** Zeichnet die Ortsnamen, größere Städte zuerst, ohne Überlappung. */
    private fun drawLabels(ctx: Context, c: Canvas) {
        val f = labelsFile(ctx)
        if (!f.exists()) return
        val arr = org.json.JSONArray(f.readText())
        val taken = ArrayList<android.graphics.RectF>()
        // Bereich um den eigenen Standort freihalten
        val mx = (W * CX).toFloat(); val my = (H * 0.5).toFloat()
        taken.add(android.graphics.RectF(mx - 18f, my - 18f, mx + 18f, my + 18f))
        val ink = Color.rgb(0x26, 0x2E, 0x42)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val x = o.getDouble("x").toFloat(); val y = o.getDouble("y").toFloat()
            if (x < 0 || x > W || y < 0 || y > H) continue
            val big = o.getBoolean("big")
            val a = ((x - W * 0.18f) / (W * 0.22f)).coerceIn(0f, 1f)
            if (a < 0.05f) continue
            val size = if (big) 31f else 25f
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size; color = ink; alpha = (255 * a).toInt()
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, if (big) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            val halo = Paint(text).apply {
                style = Paint.Style.STROKE; strokeWidth = 6f; strokeJoin = Paint.Join.ROUND
                color = Color.WHITE; alpha = (215 * a).toInt()
            }
            val name = o.getString("name")
            val tw = text.measureText(name)
            val toLeft = x + 9f + tw > W - 6f
            val tx = if (toLeft) x - 9f - tw else x + 9f
            val base = y + size * 0.35f
            val r = android.graphics.RectF(minOf(tx, x - 6f) - 3f, base - size, maxOf(tx + tw, x + 6f) + 3f, base + size * 0.3f)
            if (taken.any { android.graphics.RectF.intersects(it, r) }) continue
            taken.add(r)
            c.drawCircle(x, y, 7f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = (215 * a).toInt() })
            c.drawCircle(x, y, 4.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; alpha = (255 * a).toInt() })
            c.drawText(name, tx, base, halo)
            c.drawText(name, tx, base, text)
        }
    }
}
