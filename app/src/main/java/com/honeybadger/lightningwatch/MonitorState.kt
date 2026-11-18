package com.honeybadger.lightningwatch

/** Shared between MonitorService (writer) and MainActivity (reader). */
object MonitorState {
    @Volatile var running = false
    @Volatile var userLat = Double.NaN
    @Volatile var userLon = Double.NaN
    @Volatile var placeName: String? = null
    @Volatile var windText: String? = null
    /** GOES data arrived recently. */
    @Volatile var feedLive = false
    @Volatile var feedSatellite = ""
    /** End of the coverage period of the newest GOES file read. */
    @Volatile var feedDataTimeMillis = 0L
    @Volatile var bytesFetched = 0L
    @Volatile var monitoringSince = 0L
    @Volatile var strikesSeenTotal = 0L
    @Volatile var nearestKm = Double.MAX_VALUE
    @Volatile var nearestAgeMin = 0L
    @Volatile var strikeCount = 0
    @Volatile var locationStatus: String? = null

    /** Each entry: [lat, lon, timeMillis] — for the map. */
    @Volatile var strikesSnapshot: List<DoubleArray> = emptyList()
    /** Bumped whenever [strikesSnapshot] actually changes, so the map can skip redraws. */
    @Volatile var strikesVersion = 0L

    /** RainViewer tile URL template with {z}/{x}/{y} placeholders. */
    @Volatile var radarTemplate: String? = null
    @Volatile var radarTimeMillis = 0L

    /** Human-readable storm motion, e.g. "approaching at ~25 km/h · ETA ~40 min". */
    @Volatile var trendText: String? = null

    /** Meteorological wind direction (degrees the wind blows FROM); NaN until fetched. */
    @Volatile var windFromDeg = Double.NaN
    /** Short label for the map widget, e.g. "10 km/h from SSW". */
    @Volatile var windMapLabel: String? = null
}
