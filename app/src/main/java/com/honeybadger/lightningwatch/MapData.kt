package com.honeybadger.lightningwatch

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh

/** Web Mercator, with the whole world in 0..1 both ways, y downwards. */
object Mercator {
    private const val EARTH_M = 40_075_016.686

    fun x(lon: Double) = (lon + 180) / 360
    fun y(lat: Double): Double {
        val s = sin(Math.toRadians(lat.coerceIn(-85.0, 85.0)))
        return 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
    }
    fun lat(y: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
    fun lon(x: Double) = x * 360 - 180

    /** How much of the world's width [km] covers at this latitude. */
    fun span(km: Double, lat: Double) = km * 1000 / (EARTH_M * cos(Math.toRadians(lat)))
}

/** The offline map, as written by tools/build_map.py (which describes the format). */
class MapData(bytes: ByteArray) {
    /**
     * One layer at one level of detail. Ring r has the points
     * ringStart[r] until ringStart[r + 1] (x, y pairs in [xy]); shape s has the
     * rings shapeStart[s] until shapeStart[s + 1] and lies inside box[4 * s ...].
     */
    class Section(
        val layer: Int, val firstLevel: Int, val lastLevel: Int,
        val shapeStart: IntArray, val ringStart: IntArray, val xy: IntArray, val box: IntArray,
    ) {
        val shapes get() = shapeStart.size - 1
    }

    val sections: List<Section>

    init {
        require(bytes.size > 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "LWM1") { "not a map file" }
        var at = 4
        fun varint(): Int {
            var v = 0
            var shift = 0
            while (true) {
                val b = bytes[at++].toInt()
                v = v or ((b and 127) shl shift)
                if (b >= 0) return v
                shift += 7
            }
        }
        val list = ArrayList<Section>()
        while (at < bytes.size) {
            val layer = varint()
            val first = varint()
            val last = varint()
            val n = varint()
            val shapeStart = IntArray(n + 1)
            val box = IntArray(4 * n)
            var rings = IntArray(n + 16)
            var xy = IntArray(1 shl 14)
            var ring = 0
            var point = 0
            var x = 0
            var y = 0
            for (s in 0 until n) {
                var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE
                var x1 = Int.MIN_VALUE; var y1 = Int.MIN_VALUE
                repeat(varint()) {
                    val count = varint()
                    if (2 * (point + count) > xy.size) xy = xy.copyOf(maxOf(2 * xy.size, 2 * (point + count)))
                    repeat(count) {
                        val dx = varint()
                        val dy = varint()
                        x += (dx ushr 1) xor -(dx and 1)
                        y += (dy ushr 1) xor -(dy and 1)
                        xy[2 * point] = x
                        xy[2 * point + 1] = y
                        point++
                        if (x < x0) x0 = x
                        if (x > x1) x1 = x
                        if (y < y0) y0 = y
                        if (y > y1) y1 = y
                    }
                    if (ring + 2 > rings.size) rings = rings.copyOf(2 * rings.size)
                    rings[++ring] = point
                }
                shapeStart[s + 1] = ring
                box[4 * s] = x0; box[4 * s + 1] = y0; box[4 * s + 2] = x1; box[4 * s + 3] = y1
            }
            list += Section(layer, first, last, shapeStart, rings.copyOf(ring + 1), xy.copyOf(2 * point), box)
        }
        sections = list
    }

    companion object {
        /** Coordinates run from 0 to this across the world. */
        const val UNITS = 1 shl 22

        // Shared with tools/build_map.py, in drawing order.
        const val LAND = 0
        const val LAKES = 1
        const val COAST = 2
        const val RIVERS = 3
        const val STATES = 4
        const val COUNTIES = 5
        const val ROADS_MINOR = 6
        const val ROADS_MAJOR = 7
    }
}
