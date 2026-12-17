package com.honeybadger.lightningwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

class MapTest {
    private val assets = File("src/main/assets")
    private val map = MapData(File(assets, "map.bin").readBytes())

    @Test fun mercatorRoundTrip() {
        for (lat in listOf(-30.0, 0.0, 27.95, 71.0)) assertEquals(lat, Mercator.lat(Mercator.y(lat)), 1e-9)
        assertEquals(-82.46, Mercator.lon(Mercator.x(-82.46)), 1e-9)
        // 38 km east of Tampa must land 38 km away: this is the danger ring.
        val lat = 27.95
        val lon = Mercator.lon(Mercator.x(-82.46) + Mercator.span(38.0, lat))
        assertEquals(38.0, Geo.distanceKm(lat, -82.46, lat, lon), 0.15)
    }

    @Test fun mapCoversEveryLevelAndStaysInRange() {
        for (level in 0..12) {
            val layers = map.sections.filter { level in it.firstLevel..it.lastLevel }.map { it.layer }
            assertEquals("level $level draws a layer twice", layers.size, layers.toSet().size)
            assertTrue("level $level", layers.containsAll(listOf(MapData.LAND, MapData.LAKES, MapData.COAST, MapData.STATES)))
        }
        for (s in map.sections) {
            assertTrue(s.shapes > 0)
            assertTrue(s.xy.all { it in 0..MapData.UNITS })
            assertEquals(s.xy.size / 2, s.ringStart.last())
            assertEquals(s.ringStart.size - 1, s.shapeStart.last())
        }
    }

    /** Is the point inside an odd number of rings of any shape of the layer? */
    private fun inside(layer: Int, level: Int, lat: Double, lon: Double): Boolean {
        val px = Mercator.x(lon) * MapData.UNITS
        val py = Mercator.y(lat) * MapData.UNITS
        val s = map.sections.single { it.layer == layer && level in it.firstLevel..it.lastLevel }
        return (0 until s.shapes).any { i ->
            var odd = false
            for (r in s.shapeStart[i] until s.shapeStart[i + 1]) {
                var j = s.ringStart[r + 1] - 1
                for (k in s.ringStart[r] until s.ringStart[r + 1]) {
                    val x1 = s.xy[2 * k]; val y1 = s.xy[2 * k + 1]
                    val x2 = s.xy[2 * j]; val y2 = s.xy[2 * j + 1]
                    if ((y1 > py) != (y2 > py) && px < (x2 - x1).toDouble() * (py - y1) / (y2 - y1) + x1) odd = !odd
                    j = k
                }
            }
            odd
        }
    }

    @Test fun landAndWaterAreWhereTheyBelong() {
        for (level in listOf(3, 6, 9)) {
            assertTrue(inside(MapData.LAND, level, 39.1, -94.6))     // Kansas City
            assertTrue(inside(MapData.LAND, level, 28.5, -81.8))     // inland Florida
            assertTrue(!inside(MapData.LAND, level, 26.0, -88.0))    // Gulf
            assertTrue(!inside(MapData.LAND, level, 35.0, -70.0))    // Atlantic
            assertTrue(inside(MapData.LAKES, level, 43.5, -87.2))    // Lake Michigan
        }
    }

    @Test fun townNamesNeverOverlap() {
        val towns = File(assets, "places.tsv").readLines().filter { it.isNotEmpty() }.map {
            val f = it.split('\t')
            MapLabels.Town(f[0], f[2].toDouble(), f[3].toDouble(), f[4].toInt(), f[5].toInt())
        }
        val width = { s: String -> 7f * s.length + 10 }
        val labels = MapLabels.place(towns, 256.0, 15f, width)
        assertTrue(labels.size > towns.size * 0.9)
        for (zoom in listOf(3f, 5.5f, 7f, 9f)) {
            val world = 256 * 2.0.pow(zoom.toDouble())
            val shown = labels.filter { it.fromZoom <= zoom }
            for (a in shown) for (b in shown) if (a !== b) {
                val dx = (b.x - a.x) * world
                val clash = dx >= 0 && dx < width(a.name) && abs(b.y - a.y) * world < 15
                assertTrue("${a.name} and ${b.name} at zoom $zoom", !clash)
            }
        }
        assertTrue("Tampa shows at the starting zoom", labels.any { it.name == "Tampa" && it.fromZoom <= 7f })
    }

    @Test fun tileKeysAndRadarRequests() {
        val k = TileKey.of(12, 4095, 1234)
        assertEquals(listOf(12, 4095, 1234), listOf(TileKey.z(k), TileKey.x(k), TileKey.y(k)))
        val url = Radar.url("conus", TileKey.of(1, 0, 0), 7)
        assertTrue(url, url.contains("bbox=-20037508.343,0.000,0.000,20037508.343") && url.endsWith("t=7"))
        assertEquals("conus", Radar.regionFor(27.9, -82.5))
        assertEquals("hawaii", Radar.regionFor(21.3, -157.8))
        assertEquals("carib", Radar.regionFor(18.4, -66.1))
    }
}
