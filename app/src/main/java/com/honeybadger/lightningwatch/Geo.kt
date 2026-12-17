package com.honeybadger.lightningwatch

import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * 6371.0 * asin(sqrt(min(1.0, a)))
    }

    /** Compass bearing in degrees from point 1 to point 2. */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val a = Math.toRadians(lat1)
        val b = Math.toRadians(lat2)
        val d = Math.toRadians(lon2 - lon1)
        val deg = Math.toDegrees(atan2(sin(d) * cos(b), cos(a) * sin(b) - sin(a) * cos(b) * cos(d)))
        return (deg + 360) % 360
    }

    private val NAMES = arrayOf(
        "north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest"
    )

    fun compass(deg: Double): String = NAMES[((deg % 360 + 360) % 360 / 45.0).roundToInt() % 8]
}

/** Miles where people use miles, kilometres everywhere else. */
class Units(private val miles: Boolean) {
    fun distance(km: Double): String =
        if (miles) "${(km * MI).roundToInt()} mi" else "${km.roundToInt()} km"

    fun speed(kmh: Double): String =
        if (miles) "${(kmh * MI).roundToInt()} mph" else "${kmh.roundToInt()} km/h"

    companion object {
        private const val MI = 0.621371
        fun forLocale(l: Locale = Locale.getDefault()) = Units(l.country in setOf("US", "LR", "MM", "GB", "PR"))
    }
}
