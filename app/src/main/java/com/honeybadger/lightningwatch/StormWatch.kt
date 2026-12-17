package com.honeybadger.lightningwatch

/** One lightning flash seen by the satellite. */
class Flash(val lat: Double, val lon: Double, val timeMillis: Long)

enum class Level { NO_DATA, CLEAR, NEARBY, COMING, DANGER }

/** Everything the screen and the alerts need to know, computed once per check. */
class Assessment(
    val level: Level,
    val nearestKm: Double?,
    val nearestBearing: Double,
    val nearestTimeMillis: Long,
    /** When the 30-minute wait ends if no more lightning comes close; 0 outside danger. */
    val clearAtMillis: Long,
    val forecast: StormModel.Forecast?,
    val flashCount: Int,
    val dataTimeMillis: Long,
)

/**
 * Holds the last 30 minutes of flashes near the user and decides how
 * dangerous things are. No Android code, so all of it is unit tested.
 */
class StormWatch(private val model: StormModel?) {

    /** Start time of every GOES file read -> its flashes near the user. */
    private val files = java.util.TreeMap<Long, List<Flash>>()
    private var inDanger = false
    private var lastClose = 0L

    val readStarts: Set<Long> get() = files.keys
    val flashes: List<Flash> get() = files.values.flatten()

    fun add(startMillis: Long, flashes: List<Flash>) {
        files[startMillis] = flashes
    }

    /** Forget everything, e.g. after travelling far enough that the stored area is wrong. */
    fun clear() {
        files.clear()
    }

    fun prune(now: Long) {
        files.headMap(now - WINDOW_MS - FILE_MS).clear()
    }

    /**
     * True when the last 30 minutes were really watched: no gap over a
     * minute, and data up to about now. "All clear" requires this, so a lost
     * connection can never turn into an all-clear.
     */
    fun fullyWatched(now: Long): Boolean {
        if (files.isEmpty() || files.lastKey() < now - FRESH_MS) return false
        var prev = now - WINDOW_MS
        for (t in files.keys) {
            if (t - prev > MAX_GAP_MS) return false
            prev = maxOf(prev, t)
        }
        return true
    }

    fun assess(lat: Double, lon: Double, now: Long): Assessment {
        prune(now)
        val recent = flashes.filter { now - it.timeMillis <= WINDOW_MS }
        var nearest: Flash? = null
        var nearestKm = Double.MAX_VALUE
        var close = 0L
        // Leaving danger needs a little more distance than entering it.
        val limit = DANGER_KM + MARGIN_KM + if (inDanger) 5.0 else 0.0
        for (f in recent) {
            val d = Geo.distanceKm(lat, lon, f.lat, f.lon)
            if (d < nearestKm) { nearestKm = d; nearest = f }
            if (d <= limit && f.timeMillis > close) close = f.timeMillis
        }
        if (close != 0L) lastClose = close
        // Once in danger, stay there until 30 quiet minutes were actually seen.
        inDanger = close != 0L || (inDanger && !fullyWatched(now))

        val dataTime = if (files.isEmpty()) 0L else files.lastKey() + FILE_MS
        val forecast = if (files.isEmpty()) null else model?.forecast(lat, lon, dataTime, recent)
        val p = forecast?.hour ?: 0f
        val level = when {
            inDanger -> Level.DANGER
            dataTime < now - STALE_MS -> Level.NO_DATA
            p >= COMING_CHANCE -> Level.COMING
            nearestKm <= NEARBY_KM || p >= NEARBY_CHANCE -> Level.NEARBY
            else -> Level.CLEAR
        }
        return Assessment(
            level = level,
            nearestKm = nearest?.let { nearestKm },
            nearestBearing = nearest?.let { Geo.bearing(lat, lon, it.lat, it.lon) } ?: 0.0,
            nearestTimeMillis = nearest?.timeMillis ?: 0L,
            clearAtMillis = if (inDanger) lastClose + WINDOW_MS else 0L,
            forecast = forecast,
            flashCount = recent.size,
            dataTimeMillis = dataTime,
        )
    }

    companion object {
        /** Lightning this close means: get to safety. */
        const val DANGER_KM = 30.0
        /** GOES positions can be off by about this much, so flashes count as this much closer. */
        const val MARGIN_KM = 8.0
        const val NEARBY_KM = 60.0
        /** Flashes farther than this are not kept. */
        const val TRACK_KM = 300.0
        const val WINDOW_MS = 30 * 60_000L
        const val FILE_MS = 20_000L
        /** Forecast chance that triggers the heads-up; chosen on validation storms, see tools/model/report.txt. */
        const val COMING_CHANCE = 0.35f
        const val NEARBY_CHANCE = 0.20f
        private const val MAX_GAP_MS = 65_000L
        private const val FRESH_MS = 5 * 60_000L
        private const val STALE_MS = 16 * 60_000L
    }
}

/** How often to wake up, and how much to read. The main battery knob. */
object Schedule {
    /** Read every file only when lightning is close enough to matter to the forecast. */
    const val FULL_READ_KM = 150.0

    /**
     * Milliseconds until the next check. [thunderChance] is the NWS chance of
     * thunder over the next hours, null if unknown (treated as possible).
     */
    fun intervalMillis(nearestKm: Double?, thunderChance: Int?, appOpen: Boolean): Long = when {
        appOpen -> 20_000L
        nearestKm == null -> if (thunderChance == 0) 10 * 60_000L else 5 * 60_000L
        nearestKm <= 80 -> 60_000L
        nearestKm <= 150 -> 2 * 60_000L
        else -> 4 * 60_000L
    }

    /** Reuse a location this old before asking for a new one. */
    fun locationMaxAgeMillis(nearestKm: Double?, appOpen: Boolean): Long = when {
        appOpen -> 2 * 60_000L
        nearestKm != null && nearestKm <= FULL_READ_KM -> 5 * 60_000L
        else -> 20 * 60_000L
    }

    /** Where reading has to resume to leave no hole after [windowStart]: usually the newest file read. */
    fun firstGap(read: Set<Long>, windowStart: Long): Long {
        var prev = windowStart
        for (t in read.sorted()) {
            if (t - prev > 30_000L) break
            prev = maxOf(prev, t)
        }
        return prev
    }

    /**
     * Which of the [available] file start times to read. [full]: everything
     * not read yet. Otherwise a handful spread evenly over the time since the
     * last check, always including the newest (30 on the very first check).
     */
    fun pick(available: List<Long>, read: Set<Long>, full: Boolean, now: Long): List<Long> {
        val fresh = available.filter { it !in read && it >= now - StormWatch.WINDOW_MS - StormWatch.FILE_MS }.sorted()
        if (full) return fresh
        val newest = read.maxOrNull()
        val since = if (newest == null) fresh else fresh.filter { it > newest }
        val want = if (newest == null) 30 else 5
        if (since.size <= want) return since
        return (1..want).map { since[it * since.size / want - 1] }
    }
}

/** Turns assessments into at most one notification each. */
class AlertLogic {
    enum class Kind { DANGER, COMING, IN_RANGE, ALL_CLEAR }

    private var dangerTold = false
    private var lastComing = NEVER
    private var lastInRange = NEVER

    /**
     * [muted]: alerts off or quiet hours; a danger that is still on when
     * muting ends is announced then. [cooldownMs] spaces out the less
     * urgent alerts and never delays a danger alert.
     */
    fun next(a: Assessment, now: Long, muted: Boolean, cooldownMs: Long, rangeKm: Double?): Kind? {
        if (a.level == Level.DANGER) {
            if (muted || dangerTold) return null
            dangerTold = true
            return Kind.DANGER
        }
        if (a.level == Level.NO_DATA) return null
        if (dangerTold) {
            dangerTold = false
            // The storm is leaving; don't follow up at once with "storm coming".
            lastComing = now
            lastInRange = now
            return if (muted) null else Kind.ALL_CLEAR
        }
        if (muted) return null
        if (a.level == Level.COMING && now - lastComing >= maxOf(COMING_REPEAT_MS, cooldownMs)) {
            lastComing = now
            lastInRange = now
            return Kind.COMING
        }
        if (rangeKm != null && a.nearestKm != null && a.nearestKm - StormWatch.MARGIN_KM <= rangeKm) {
            // One per storm: only again after the range has been quiet for an hour.
            val quiet = now - lastInRange >= maxOf(RANGE_REPEAT_MS, cooldownMs)
            lastInRange = now
            if (quiet) return Kind.IN_RANGE
        }
        return null
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE / 2
        private const val COMING_REPEAT_MS = 45 * 60_000L
        private const val RANGE_REPEAT_MS = 60 * 60_000L
    }
}
