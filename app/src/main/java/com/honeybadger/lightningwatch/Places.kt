package com.honeybadger.lightningwatch

import android.content.Context
import kotlin.math.cos

/**
 * Offline "near <town>" labels from the bundled Natural Earth populated
 * places (public domain), so the app never sends your location to a
 * geocoding service.
 */
object Places {
    private class Place(val name: String, val region: String, val lat: Double, val lon: Double)

    @Volatile private var places: List<Place>? = null

    private fun load(ctx: Context): List<Place> {
        places?.let { return it }
        val list = ctx.assets.open("places.tsv").bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val f = line.split('\t')
                if (f.size < 4) null
                else Place(f[0], f[1], f[2].toDoubleOrNull() ?: return@mapNotNull null,
                    f[3].toDoubleOrNull() ?: return@mapNotNull null)
            }.toList()
        }
        places = list
        return list
    }

    /** e.g. "near Tampa, Florida", or null if nothing within 80 km. */
    fun nearestLabel(ctx: Context, lat: Double, lon: Double): String? {
        val list = try { load(ctx) } catch (_: Exception) { return null }
        val k = cos(Math.toRadians(lat))
        var best: Place? = null
        var bestD = Double.MAX_VALUE
        for (p in list) {
            val dLat = p.lat - lat
            val dLon = (p.lon - lon) * k
            val d = dLat * dLat + dLon * dLon
            if (d < bestD) { bestD = d; best = p }
        }
        val p = best ?: return null
        val km = MonitorService.haversineKm(lat, lon, p.lat, p.lon)
        if (km > 80) return null
        val where = if (p.region.isNotEmpty()) "${p.name}, ${p.region}" else p.name
        return if (km < 5) where else "%.0f km from %s".format(java.util.Locale.US, km, where)
    }
}
