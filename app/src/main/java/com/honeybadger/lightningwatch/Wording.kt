package com.honeybadger.lightningwatch

import kotlin.math.roundToInt

/** Every sentence about danger lives here, so screen and alerts always agree. */
object Wording {
    /** What the status card should look like; the colours live in the theme. */
    enum class Tone { OFF, WAITING, NO_DATA, CLEAR, NEARBY, COMING, DANGER }

    class Status(val tone: Tone, val title: String, val detail: String)

    private const val THUNDER_RULE = "If you hear thunder, go inside right away."

    fun status(
        running: Boolean, a: Assessment?, problem: String?, located: Boolean, online: Boolean,
        thunderToday: Int?, now: Long, u: Units,
    ): Status {
        if (!running) return Status(Tone.OFF, "Not watching", "Turn on the switch to get lightning alerts.")
        if (!located) return Status(Tone.WAITING, "Finding your location…", problem ?: "This can take a few seconds.")
        if (a == null) return Status(Tone.WAITING, "Checking the sky…", "Reading the last 30 minutes of satellite data.")
        val stale = if (online || a.level == Level.NO_DATA) "" else
            " No internet right now: this is from ${(now - a.dataTimeMillis) / 60_000} min ago."
        val near = a.nearestKm?.let { "${u.distance(it)} to the ${Geo.compass(a.nearestBearing)}" }
        return when (a.level) {
            Level.NO_DATA -> Status(
                Tone.NO_DATA, "No lightning data",
                (if (online) "NOAA's satellite feed isn't updating. " else "No internet connection. ") +
                    "Don't rely on this app until it's back. $THUNDER_RULE"
            )
            Level.DANGER -> {
                val wait = ((a.clearAtMillis - now + 59_999) / 60_000).toInt()
                Status(
                    Tone.DANGER, "Take shelter now",
                    "Get out of the water and into a building or car. " + when {
                        wait > 0 -> "Wait at least $wait more min. New lightning close by restarts the clock."
                        else -> "Stay there: the app can't confirm the storm has passed yet."
                    }
                )
            }
            Level.COMING -> Status(
                Tone.COMING, "Storm heading your way",
                "${chance(a)} chance of lightning near you within the hour, most likely ${window(a)}. Start packing up.$stale"
            )
            Level.NEARBY -> Status(
                Tone.NEARBY, "Storm in the area",
                (near?.let { "Nearest lightning is $it. " } ?: "") + "Stay close to shelter.$stale"
            )
            Level.CLEAR -> Status(
                Tone.CLEAR, "No lightning nearby",
                when {
                    stale.isNotEmpty() -> "Can't see new lightning until you're back online.$stale"
                    (thunderToday ?: 0) >= 15 -> "Thunderstorms are possible later: $thunderToday% chance in the next 12 hours."
                    else -> "We'll alert you if that changes."
                }
            )
        }
    }

    fun alert(kind: AlertLogic.Kind, a: Assessment, u: Units): Pair<String, String> {
        val near = a.nearestKm?.let { "${u.distance(it)} to the ${Geo.compass(a.nearestBearing)}" } ?: "close by"
        return when (kind) {
            AlertLogic.Kind.DANGER -> "⚡ Take shelter now" to
                "Lightning $near. Get out of the water and into a building or car. " +
                "We'll tell you when 30 minutes have passed without lightning."
            AlertLogic.Kind.COMING -> "Storm heading your way" to
                "${chance(a)} chance of lightning near you within the hour, most likely ${window(a)}. " +
                "Nearest now: $near."
            AlertLogic.Kind.IN_RANGE -> "Lightning in the area" to "Nearest lightning is $near."
            AlertLogic.Kind.ALL_CLEAR -> "All clear" to
                "No lightning close to you for 30 minutes. $THUNDER_RULE"
        }
    }

    fun ongoing(a: Assessment?, problem: String?, u: Units): String = when {
        a == null -> problem ?: "Checking…"
        a.level == Level.NO_DATA -> "No lightning data right now"
        a.level == Level.DANGER -> "Take shelter: lightning close by"
        problem != null -> problem
        a.level == Level.COMING -> "Storm heading your way"
        a.nearestKm == null -> "No lightning within ${u.distance(StormWatch.TRACK_KM)}"
        else -> "Nearest lightning ${u.distance(a.nearestKm)} away"
    }

    /** Rounded to 10% and kept off 0 and 100: the forecast is not more precise than that. */
    fun percent(p: Float): String = when {
        p < 0.05f -> "<5%"
        p >= 0.95f -> ">90%"
        else -> "${((p * 10).roundToInt() * 10).coerceIn(10, 90)}%"
    }

    private fun chance(a: Assessment) = a.forecast?.let { percent(it.hour) } ?: "Good"

    private fun window(a: Assessment): String = when (val from = a.forecast?.likelyFromMin() ?: 0) {
        0 -> "in the next 15 minutes"
        else -> "in $from to ${from + 15} minutes"
    }
}
