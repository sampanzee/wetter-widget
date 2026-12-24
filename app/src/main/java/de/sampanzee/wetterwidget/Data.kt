package de.sampanzee.wetterwidget

import android.content.Context
import android.location.Geocoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale

val ZONE: ZoneId = ZoneId.of("Europe/Berlin")

data class Hour(val t: Long, val temp: Double, val rain: Double, val icon: String)

data class Weather(
    val lat: Double,
    val lon: Double,
    val place: String,
    val nowTemp: Double,
    val nowIcon: String,
    val hours: List<Hour>,
    val fetched: Long,
    val nowFeel: Double = nowTemp,
) {
    fun toJson(): String {
        val arr = JSONArray()
        for (h in hours) arr.put(JSONObject().put("t", h.t).put("temp", h.temp).put("rain", h.rain).put("icon", h.icon))
        return JSONObject()
            .put("lat", lat).put("lon", lon).put("place", place)
            .put("nowTemp", nowTemp).put("nowIcon", nowIcon).put("nowFeel", nowFeel)
            .put("fetched", fetched).put("hours", arr).toString()
    }

    companion object {
        fun fromJson(s: String): Weather {
            val o = JSONObject(s)
            val arr = o.getJSONArray("hours")
            val hours = (0 until arr.length()).map {
                val h = arr.getJSONObject(it)
                Hour(h.getLong("t"), h.getDouble("temp"), h.getDouble("rain"), h.getString("icon"))
            }
            return Weather(
                o.getDouble("lat"), o.getDouble("lon"), o.getString("place"),
                o.getDouble("nowTemp"), o.getString("nowIcon"), hours, o.getLong("fetched"),
                o.optDouble("nowFeel", o.getDouble("nowTemp")),
            )
        }
    }
}

object Net {
    private const val AGENT = "WetterWidget/1.0 (Android; github.com/sampanzee/wetter-widget)"

    fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("User-Agent", AGENT)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }
}

object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("wetter", Context.MODE_PRIVATE)

    fun load(ctx: Context): Weather? = try {
        prefs(ctx).getString("weather", null)?.let { Weather.fromJson(it) }
    } catch (e: Exception) {
        null
    }

    fun save(ctx: Context, w: Weather) = prefs(ctx).edit().putString("weather", w.toJson()).putString("error", null).apply()

    fun saveError(ctx: Context, msg: String?) = prefs(ctx).edit().putString("error", msg ?: "Fehler").apply()

    fun error(ctx: Context): String? = prefs(ctx).getString("error", null)

    const val RADAR_APP = "radarApp"
    const val CLOCK_APP = "clockApp"

    /** Gewählte App (Paketname) oder null für die Voreinstellung. */
    fun app(ctx: Context, key: String): String? = prefs(ctx).getString(key, null)

    fun setApp(ctx: Context, key: String, pkg: String?) = prefs(ctx).edit().putString(key, pkg).apply()
}

object Repo {
    private const val DEFAULT_LAT = 52.37
    private const val DEFAULT_LON = 9.73

    private fun JSONObject.str(key: String, fallback: String) = if (isNull(key)) fallback else optString(key, fallback)

    suspend fun refresh(ctx: Context) {
        val old = Store.load(ctx)
        val loc = Loc.get(ctx)
        val lat = loc?.latitude ?: old?.lat ?: DEFAULT_LAT
        val lon = loc?.longitude ?: old?.lon ?: DEFAULT_LON

        val place = placeName(ctx, lat, lon) ?: old?.place?.takeIf { loc == null } ?: "Hannover"

        val today = LocalDate.now(ZONE)
        val q = "lat=%.4f&lon=%.4f&tz=Europe/Berlin".format(Locale.US, lat, lon)
        val hoursJson = JSONObject(String(Net.get("https://api.brightsky.dev/weather?$q&date=$today&last_date=${today.plusDays(2)}")))
        val arr = hoursJson.getJSONArray("weather")
        val hours = ArrayList<Hour>()
        val nowMs = System.currentTimeMillis()
        var humidity = Double.NaN
        var windKmh = Double.NaN
        for (i in 0 until arr.length()) {
            val h = arr.getJSONObject(i)
            if (h.isNull("temperature")) continue
            val ts = OffsetDateTime.parse(h.getString("timestamp")).toInstant().toEpochMilli()
            if (ts <= nowMs) {
                if (!h.isNull("relative_humidity")) humidity = h.getDouble("relative_humidity")
                if (!h.isNull("wind_speed")) windKmh = h.getDouble("wind_speed")
            }
            hours.add(
                Hour(
                    OffsetDateTime.parse(h.getString("timestamp")).toInstant().toEpochMilli(),
                    h.getDouble("temperature"),
                    if (h.isNull("precipitation")) 0.0 else h.getDouble("precipitation"),
                    h.str("icon", "cloudy"),
                ),
            )
        }
        if (hours.isEmpty()) throw IOException("Keine Wetterdaten")

        val now = System.currentTimeMillis()
        val current = hours.lastOrNull { it.t <= now } ?: hours.first()
        var nowTemp = current.temp
        var nowIcon = current.icon
        try {
            val cur = JSONObject(String(Net.get("https://api.brightsky.dev/current_weather?$q"))).getJSONObject("weather")
            if (!cur.isNull("temperature")) nowTemp = cur.getDouble("temperature")
            nowIcon = cur.str("icon", nowIcon)
            if (!cur.isNull("relative_humidity")) humidity = cur.getDouble("relative_humidity")
            for (k in listOf("wind_speed_10", "wind_speed_30", "wind_speed_60")) {
                if (cur.has(k) && !cur.isNull(k)) { windKmh = cur.getDouble(k); break }
            }
        } catch (e: Exception) {
            // Stundenwert reicht
        }

        val feel = feelsLike(nowTemp, humidity, windKmh)
        val w = Weather(lat, lon, place, nowTemp, nowIcon, hours.filter { it.t > now - 3 * 3600_000L }, now, feel)

        try {
            Radar.refresh(ctx, lat, lon)
        } catch (e: Exception) {
            // altes Radarbild bleibt
        }
        Store.save(ctx, w)
    }

    /** Gefühlte Temperatur nach Steadman (Luftfeuchte und Wind), wie sie viele Wetterdienste nutzen. */
    fun feelsLike(t: Double, rh: Double, windKmh: Double): Double {
        if (rh.isNaN() && windKmh.isNaN()) return t
        val ws = if (windKmh.isNaN()) 0.0 else windKmh / 3.6
        val e = if (rh.isNaN()) 0.0 else rh / 100.0 * 6.105 * kotlin.math.exp(17.27 * t / (237.7 + t))
        val dry = if (rh.isNaN()) 0.33 * 6.105 * kotlin.math.exp(17.27 * t / (237.7 + t)) * 0.7 else 0.0
        return t + 0.33 * e + dry - 0.70 * ws - 4.0
    }

    @Suppress("DEPRECATION")
    private fun placeName(ctx: Context, lat: Double, lon: Double): String? = try {
        if (!Geocoder.isPresent()) null
        else Geocoder(ctx, Locale.GERMANY).getFromLocation(lat, lon, 1)?.firstOrNull()?.let {
            it.locality ?: it.subAdminArea ?: it.adminArea
        }
    } catch (e: Exception) {
        null
    }

    fun word(icon: String): String = when (icon) {
        "clear-day", "clear-night" -> "Klar"
        "partly-cloudy-day", "partly-cloudy-night" -> "Teils bewölkt"
        "cloudy" -> "Bewölkt"
        "fog" -> "Nebel"
        "wind" -> "Windig"
        "rain" -> "Regen"
        "sleet" -> "Schneeregen"
        "snow" -> "Schnee"
        "hail" -> "Hagel"
        "thunderstorm" -> "Gewitter"
        else -> "Bewölkt"
    }

    fun iconRes(icon: String): Int = when (icon) {
        "clear-day" -> R.drawable.ic_sun
        "clear-night" -> R.drawable.ic_moon
        "partly-cloudy-day", "partly-cloudy-night" -> R.drawable.ic_partly
        "fog" -> R.drawable.ic_fog
        "rain" -> R.drawable.ic_rain
        "sleet", "snow" -> R.drawable.ic_snow
        "hail", "thunderstorm" -> R.drawable.ic_storm
        else -> R.drawable.ic_cloud
    }
}
