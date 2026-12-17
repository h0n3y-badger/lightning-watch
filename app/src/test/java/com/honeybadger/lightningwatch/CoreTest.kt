package com.honeybadger.lightningwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.IOException

class CoreTest {
    private val min = 60_000L
    private val t0 = 1_780_000_000_000L
    private val lat = 27.95
    private val lon = -82.46

    private fun model() = StormModel(File("src/main/assets/storm.bin").inputStream())
    private fun resource(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!

    /** Files every 20 s from [from] to [to]; [at] gives the flashes' distance north in km, or null. */
    private fun StormWatch.feed(from: Long, to: Long, stepMs: Long = 20_000, at: (Long) -> Double?) {
        var t = from
        while (t <= to) {
            add(t, at(t)?.let { listOf(Flash(lat + it / 110.57, lon, t + 10_000)) } ?: emptyList())
            t += stepMs
        }
    }

    // ---- Model ----

    @Test fun kotlinModelMatchesPyTorch() {
        val m = model()
        DataInputStream(resource("storm_check.bin")).use { d ->
            repeat(d.readInt()) {
                val grid = IntArray(6 * 48 * 48) { d.readUnsignedByte() }
                val want = FloatArray(5) { d.readFloat() }
                val got = m.run(grid)
                for (i in 0..3) assertEquals(want[i], got.quarters[i], 1e-4f)
                assertEquals(want[4], got.hour, 1e-4f)
            }
        }
    }

    @Test fun approachingStormScoresHigherThanLeavingStorm() {
        fun chance(kmAt: (Double) -> Double): Float {
            val flashes = (0 until 90).flatMap { i ->
                val ageMin = i / 3.0
                (-2..2).map { j -> Flash(lat + (j * 4) / 110.57, lon - kmAt(ageMin) / (111.32 * Math.cos(Math.toRadians(lat))), t0 - (ageMin * min).toLong()) }
            }
            return model().forecast(lat, lon, t0, flashes)!!.hour
        }
        val coming = chance { 60 + it * 1.2 }
        val leaving = chance { 60 + (30 - it) * 1.2 - 0.0 }
        assertTrue("coming $coming leaving $leaving", coming > leaving)
    }

    @Test fun noForecastWithoutLightningOnTheMap() = assertNull(model().forecast(lat, lon, t0, emptyList()))

    // ---- Danger rules ----

    @Test fun lightningInsideMarginIsDanger() {
        val w = StormWatch(null)
        w.feed(t0 - 30 * min, t0) { if (it > t0 - 5 * min) 36.0 else null }
        val a = w.assess(lat, lon, t0 + 20_000)
        assertEquals(Level.DANGER, a.level)
        assertEquals("north", Geo.compass(a.nearestBearing))
        assertTrue(a.clearAtMillis > t0 + 29 * min)
    }

    @Test fun dangerEndsAfterThirtyWatchedMinutes() {
        val w = StormWatch(null)
        w.feed(t0 - 30 * min, t0) { if (it > t0 - 5 * min) 10.0 else null }
        assertEquals(Level.DANGER, w.assess(lat, lon, t0 + 20_000).level)
        w.feed(t0 + 20_000, t0 + 29 * min) { null }
        assertEquals(Level.DANGER, w.assess(lat, lon, t0 + 29 * min).level)
        w.feed(t0 + 29 * min + 20_000, t0 + 32 * min) { null }
        assertEquals(Level.CLEAR, w.assess(lat, lon, t0 + 32 * min).level)
    }

    @Test fun lostConnectionNeverBecomesAllClear() {
        val w = StormWatch(null)
        w.feed(t0 - 30 * min, t0) { 10.0 }
        assertEquals(Level.DANGER, w.assess(lat, lon, t0 + 20_000).level)
        // Nothing arrives for an hour, then the feed comes back for two minutes.
        assertEquals(Level.DANGER, w.assess(lat, lon, t0 + 60 * min).level)
        w.feed(t0 + 58 * min, t0 + 60 * min) { null }
        assertEquals(Level.DANGER, w.assess(lat, lon, t0 + 60 * min).level)
        // Once the missing half hour has been read, it clears.
        w.feed(t0 + 30 * min, t0 + 60 * min) { null }
        assertEquals(Level.CLEAR, w.assess(lat, lon, t0 + 60 * min).level)
    }

    @Test fun oldDataIsReportedAsNoData() {
        val w = StormWatch(null)
        w.feed(t0 - 30 * min, t0) { null }
        assertEquals(Level.CLEAR, w.assess(lat, lon, t0 + 5 * min).level)
        assertEquals(Level.NO_DATA, w.assess(lat, lon, t0 + 20 * min).level)
        assertEquals(Level.NO_DATA, StormWatch(null).assess(lat, lon, t0).level)
    }

    // ---- Alerts ----

    private fun state(level: Level, km: Double? = null) =
        Assessment(level, km, 0.0, 0L, 0L, null, 0, 0L)

    @Test fun dangerAlertIgnoresCooldown() {
        val l = AlertLogic()
        assertEquals(AlertLogic.Kind.COMING, l.next(state(Level.COMING, 70.0), t0, false, 60 * min, null))
        assertEquals(AlertLogic.Kind.DANGER, l.next(state(Level.DANGER, 20.0), t0 + min, false, 60 * min, null))
        assertNull(l.next(state(Level.DANGER, 10.0), t0 + 2 * min, false, 60 * min, null))
        assertEquals(AlertLogic.Kind.ALL_CLEAR, l.next(state(Level.CLEAR), t0 + 40 * min, false, 60 * min, null))
        assertNull(l.next(state(Level.CLEAR), t0 + 41 * min, false, 60 * min, null))
    }

    @Test fun dangerDuringQuietHoursIsAnnouncedWhenTheyEnd() {
        val l = AlertLogic()
        assertNull(l.next(state(Level.DANGER, 10.0), t0, true, 0, null))
        assertEquals(AlertLogic.Kind.DANGER, l.next(state(Level.DANGER, 10.0), t0 + min, false, 0, null))
    }

    @Test fun lostDataAfterDangerDoesNotSayAllClear() {
        val l = AlertLogic()
        l.next(state(Level.DANGER, 10.0), t0, false, 0, null)
        assertNull(l.next(state(Level.NO_DATA), t0 + min, false, 0, null))
    }

    @Test fun rangeAlertComesOncePerStorm() {
        val l = AlertLogic()
        assertNull(l.next(state(Level.CLEAR, 90.0), t0, false, 0, null))
        assertEquals(AlertLogic.Kind.IN_RANGE, l.next(state(Level.CLEAR, 90.0), t0, false, 0, 100.0))
        for (i in 1..100) assertNull(l.next(state(Level.CLEAR, 90.0), t0 + i * 2 * min, false, 0, 100.0))
        assertEquals(AlertLogic.Kind.IN_RANGE, l.next(state(Level.CLEAR, 90.0), t0 + 300 * min, false, 0, 100.0))
    }

    @Test fun quietHoursWrapMidnight() {
        assertTrue(Prefs.within(20, 10, 23))
        assertTrue(Prefs.within(20, 10, 3))
        assertFalse(Prefs.within(20, 10, 12))
        assertFalse(Prefs.within(8, 8, 8))
    }

    // ---- Schedule ----

    @Test fun checksSlowDownWithDistance() {
        assertEquals(10 * min, Schedule.intervalMillis(null, 0, false))
        assertEquals(5 * min, Schedule.intervalMillis(null, null, false))
        assertEquals(5 * min, Schedule.intervalMillis(null, 5, false))
        assertEquals(min, Schedule.intervalMillis(10.0, 0, false))
        assertTrue(Schedule.intervalMillis(250.0, 0, false) < 5 * min)
    }

    @Test fun samplingSpreadsOverTheGapAndFullReadsEverything() {
        val all = (0..90).map { t0 - it * 20_000L }
        assertEquals(30, Schedule.pick(all, emptySet(), false, t0).size)
        assertEquals(91, Schedule.pick(all, emptySet(), true, t0).size)
        val next = Schedule.pick(all, setOf(t0 - 5 * min), false, t0)
        assertEquals(5, next.size)
        assertEquals(t0, next.last())
        assertEquals(1, Schedule.pick(all, all.drop(1).toSet(), true, t0).size)
    }

    @Test fun listingResumesAtTheFirstHole() {
        val start = t0 - 30 * min
        assertEquals(start, Schedule.firstGap(emptySet(), start))
        val all = (0..90).map { start + it * 20_000L }.toSet()
        assertEquals(t0, Schedule.firstGap(all, start))
        assertEquals(start + 180_000L, Schedule.firstGap(all.filter { it - start !in 200_000L..400_000L }.toSet(), start))
    }

    // ---- Parsing ----

    @Test fun nwsOutlook() {
        val json = """{"properties":{
            "windSpeed":{"uom":"wmoUnit:km_h-1","values":[{"validTime":"2026-06-01T10:00:00+00:00/PT2H","value":12.5},{"validTime":"2026-06-01T12:00:00+00:00/P1DT3H","value":30}]},
            "windGust":{"values":[]},
            "windDirection":{"values":[{"validTime":"2026-06-01T10:00:00+00:00/PT6H","value":225}]},
            "probabilityOfThunder":{"values":[{"validTime":"2026-06-01T09:00:00+00:00/PT3H","value":0},{"validTime":"2026-06-01T12:00:00+00:00/PT1H","value":20},{"validTime":"2026-06-01T20:00:00+00:00/PT4H","value":55}]}}}"""
        val now = java.time.Instant.parse("2026-06-01T11:00:00Z").toEpochMilli()
        val o = Nws.parse(json, now)
        assertEquals(12.5, o.windKmh!!, 0.0)
        assertNull(o.gustKmh)
        assertEquals("southwest", Geo.compass(o.windFromDeg!!))
        assertEquals(20, o.thunderSoon)
        assertEquals(55, o.thunderToday)
        assertNull(Nws.parse("""{"properties":{"probabilityOfThunder":{"values":[]}}}""", now).thunderSoon)
    }

    @Test fun goesFileNames() {
        val key = "GLM-L2-LCFA/2026/351/17/OR_GLM-L2-LCFA_G19_s20263511700200_e20263511700400_c20263511700414.nc"
        val t = GlmClient.startMillis(key)!!
        assertEquals("2026-12-17T17:00:20Z", java.time.Instant.ofEpochMilli(t).toString())
        assertTrue(GlmClient.keyAt("noaa-goes19", t - 1_000) < key)
        assertTrue(GlmClient.keyAt("noaa-goes19", t + 1_000) > key)
    }

    /** A wrong layout guess must change nothing but the bytes fetched. */
    @Test fun learnedLayoutReadsTheSameFlashesFaster() {
        val d = resource("glm.nc").readBytes()
        val src = GlmReader.Source { off, len ->
            if (off >= d.size) throw IOException("past end")
            d.copyOfRange(off.toInt(), minOf(d.size.toLong(), off + len).toInt())
        }
        val layout = GlmReader.Layout()
        val trips = ArrayList<Int>()
        val seen = (1..3).map {
            val c = GlmReader.CachingSource(src, 1024, layout)
            c.warmUp()
            GlmReader(c).readFlashes().also { c.learn(); trips += c.roundTrips }
        }
        assertEquals(318, seen[0].lat.size)
        assertTrue(seen[0].lat.contentEquals(seen[2].lat) && seen[0].lon.contentEquals(seen[2].lon))
        assertEquals(9, trips[0])
        assertTrue("$trips", trips[2] <= 3)
    }

    @Test fun wordingNeverPromisesCertainty() {
        assertEquals("<5%", Wording.percent(0f))
        assertEquals(">90%", Wording.percent(1f))
        assertEquals("40%", Wording.percent(0.43f))
        for (level in Level.values()) {
            val s = Wording.status(true, state(level, 20.0), null, true, true, null, t0, Units(true))
            assertNotNull(s.title)
            assertFalse(s.title.contains("safe", ignoreCase = true))
        }
    }

    @Test fun updateVersions() {
        assertTrue(UpdateChecker.isNewer("v3.1", "3.0"))
        assertFalse(UpdateChecker.isNewer("v3.0", "3.0"))
        assertFalse(UpdateChecker.isNewer("nightly", "3.0"))
    }
}
