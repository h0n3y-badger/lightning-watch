package com.honeybadger.lightningwatch

import android.content.Context
import android.content.SharedPreferences

/** User settings. MainActivity writes, MonitorService reads. */
object Prefs {
    const val KEY_MONITORING = "monitoring"
    const val KEY_ALERTS = "alerts_enabled"
    const val KEY_COOLDOWN_MIN = "cooldown_min"
    const val KEY_RANGE_ENABLED = "range_enabled"
    const val KEY_RANGE_KM = "range_km"
    const val KEY_QUIET_ENABLED = "quiet_enabled"
    const val KEY_QUIET_START = "quiet_start_hour"
    const val KEY_QUIET_END = "quiet_end_hour"
    const val KEY_WELCOMED = "accuracy_notice_ack"
    const val KEY_UPDATE_CHECK = "update_check_enabled"
    const val KEY_UPDATE_LAST_CHECK = "update_last_check"
    const val KEY_UPDATE_NOTIFIED = "update_notified_tag"
    private const val KEY_LAST_LAT = "last_lat"
    private const val KEY_LAST_LON = "last_lon"

    /** Minutes between the less urgent alerts. Never delays a danger alert. */
    const val COOLDOWN_MAX_MINUTES = 60

    /** Optional "any lightning within" alert, in 10 km steps. Max is how far flashes are tracked. */
    const val RANGE_MIN_KM = 40
    const val RANGE_MAX_KM = 300
    const val RANGE_STEP_KM = 10

    fun of(ctx: Context): SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** The user's main switch; survives restarts so monitoring can resume by itself. */
    fun monitoring(ctx: Context) = of(ctx).getBoolean(KEY_MONITORING, true)
    fun setMonitoring(ctx: Context, on: Boolean) = of(ctx).edit().putBoolean(KEY_MONITORING, on).apply()

    fun alertsEnabled(ctx: Context) = of(ctx).getBoolean(KEY_ALERTS, true)
    fun cooldownMin(ctx: Context) = of(ctx).getInt(KEY_COOLDOWN_MIN, 0)
    fun rangeEnabled(ctx: Context) = of(ctx).getBoolean(KEY_RANGE_ENABLED, false)
    fun rangeKm(ctx: Context) = of(ctx).getInt(KEY_RANGE_KM, 100).coerceIn(RANGE_MIN_KM, RANGE_MAX_KM)
    fun quietEnabled(ctx: Context) = of(ctx).getBoolean(KEY_QUIET_ENABLED, false)
    fun quietStartHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_START, 20)
    fun quietEndHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_END, 10)
    fun welcomed(ctx: Context) = of(ctx).getBoolean(KEY_WELCOMED, false)
    fun updateCheckEnabled(ctx: Context) = of(ctx).getBoolean(KEY_UPDATE_CHECK, true)

    fun savePosition(ctx: Context, lat: Double, lon: Double) =
        of(ctx).edit().putFloat(KEY_LAST_LAT, lat.toFloat()).putFloat(KEY_LAST_LON, lon.toFloat()).apply()

    fun lastPosition(ctx: Context): Pair<Double, Double>? {
        val p = of(ctx)
        if (!p.contains(KEY_LAST_LAT)) return null
        return p.getFloat(KEY_LAST_LAT, 0f).toDouble() to p.getFloat(KEY_LAST_LON, 0f).toDouble()
    }

    /**
     * True while alerts should stay silent. Handles ranges that wrap past
     * midnight (e.g. 20:00 to 10:00). Start == end never matches.
     */
    fun inQuietHours(ctx: Context, hourOfDay: Int): Boolean =
        quietEnabled(ctx) && within(quietStartHour(ctx), quietEndHour(ctx), hourOfDay)

    fun within(start: Int, end: Int, hour: Int): Boolean = when {
        start < end -> hour in start until end
        start > end -> hour >= start || hour < end
        else -> false
    }
}
