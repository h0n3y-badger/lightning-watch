package com.honeybadger.lightningwatch

/** Latest results, written by [MonitorService] and read by [MainActivity]. */
object MonitorState {
    @Volatile var running = false
    @Volatile var lat = Double.NaN
    @Volatile var lon = Double.NaN
    @Volatile var placeName: String? = null
    /** Set when the position can't be refreshed; shown to the user. */
    @Volatile var locationProblem: String? = null
    @Volatile var assessment: Assessment? = null
    @Volatile var flashes: List<Flash> = emptyList()
    @Volatile var outlook: Nws.Outlook? = null
    @Volatile var checking = false
    @Volatile var online = true
    @Volatile var checks = 0L
    @Volatile var bytesFetched = 0L
    @Volatile var nextCheckMillis = 0L

    /** Called on the main thread after every check, only while the screen is showing. */
    @Volatile var onChange: (() -> Unit)? = null
}
