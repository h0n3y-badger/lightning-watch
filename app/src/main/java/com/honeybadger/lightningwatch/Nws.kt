package com.honeybadger.lightningwatch

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Locale

/**
 * Wind and thunder chance from the US National Weather Service API
 * (api.weather.gov): open data, free for any purpose, no key.
 */
class Nws(private val http: OkHttpClient) {

    class Outlook(
        val windKmh: Double?, val gustKmh: Double?, val windFromDeg: Double?,
        /** Highest chance of thunder (%) in the next 2 and 12 hours; null if not forecast here. */
        val thunderSoon: Int?, val thunderToday: Int?,
    )

    private var gridUrl: String? = null
    private var gridLat = 0.0
    private var gridLon = 0.0

    /** Null if this spot is outside NWS coverage. */
    fun fetch(lat: Double, lon: Double, now: Long): Outlook? {
        if (gridUrl == null || Geo.distanceKm(lat, lon, gridLat, gridLon) > 5) {
            // Two decimals (about 1 km) is all the forecast grid needs to know.
            val body = get("https://api.weather.gov/points/%.2f,%.2f".format(Locale.US, lat, lon).trimZeros())
                ?: return null
            val url = JSONObject(body).getJSONObject("properties").getString("forecastGridData")
            if (!url.startsWith("https://api.weather.gov/")) throw IOException("unexpected grid URL")
            gridUrl = url
            gridLat = lat
            gridLon = lon
        }
        return parse(get(gridUrl!!) ?: return null, now)
    }

    /** The API redirects coordinates with trailing zeros; avoid the extra round trip. */
    private fun String.trimZeros() = substringBefore("/points/") + "/points/" +
        substringAfter("/points/").split(',').joinToString(",") { it.trimEnd('0').trimEnd('.') }

    private fun get(url: String): String? {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .header("Accept", "application/geo+json").build()
        http.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw IOException("NWS HTTP ${r.code}")
            return r.body?.string() ?: throw IOException("empty body")
        }
    }

    companion object {
        /** NWS asks every app to identify itself; generic on purpose, no contact details. */
        const val USER_AGENT = "android-lightning-safety-app"

        fun parse(json: String, now: Long): Outlook {
            val p = JSONObject(json).getJSONObject("properties")
            return Outlook(
                windKmh = current(p, "windSpeed", now),
                gustKmh = current(p, "windGust", now),
                windFromDeg = current(p, "windDirection", now),
                thunderSoon = maxWithin(p, "probabilityOfThunder", now, 2),
                thunderToday = maxWithin(p, "probabilityOfThunder", now, 12),
            )
        }

        private fun values(p: JSONObject, name: String): JSONArray =
            p.optJSONObject(name)?.optJSONArray("values") ?: JSONArray()

        /** Calls [use] with each value and its [start, end) in epoch millis. */
        private inline fun each(p: JSONObject, name: String, use: (Double, Long, Long) -> Unit) {
            val a = values(p, name)
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val v = o.optDouble("value")
                if (v.isNaN()) continue
                val span = o.optString("validTime").split('/')
                if (span.size != 2) continue
                val start = try { OffsetDateTime.parse(span[0]).toInstant().toEpochMilli() } catch (_: Exception) { continue }
                val len = try { Duration.parse(span[1]).toMillis() } catch (_: Exception) { continue }
                use(v, start, start + len)
            }
        }

        private fun current(p: JSONObject, name: String, now: Long): Double? {
            each(p, name) { v, from, to -> if (now in from until to) return v }
            return null
        }

        private fun maxWithin(p: JSONObject, name: String, now: Long, hours: Int): Int? {
            var max: Int? = null
            each(p, name) { v, from, to ->
                if (to > now && from < now + hours * 3_600_000L) max = maxOf(max ?: 0, v.toInt())
            }
            return max
        }
    }
}
