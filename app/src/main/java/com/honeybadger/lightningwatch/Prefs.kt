package com.honeybadger.lightningwatch

import android.content.Context
import android.content.SharedPreferences

/** User-tunable alert settings. MainActivity writes, MonitorService reads. */
object Prefs {
    private const val FILE = "settings"

    const val KEY_ALERTS = "alerts_enabled"
    const val KEY_COOLDOWN_MIN = "cooldown_min"
    const val KEY_RANGE_KM = "range_km"
    const val KEY_QUIET_ENABLED = "quiet_enabled"
    const val KEY_QUIET_START = "quiet_start_hour"
    const val KEY_QUIET_END = "quiet_end_hour"

    /** Spinner choices: minimum minutes between alert notifications. */
    val COOLDOWN_MINUTES = intArrayOf(0, 1, 5, 10, 15, 30, 60)

    /** Spinner choices: watch radius (km) that triggers alerts. The 30 km
     *  water-safety alert radius is fixed by the NWS rule and not a setting. */
    val RANGE_KM = intArrayOf(50, 100, 150, 200, 300)

    fun of(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun alertsEnabled(ctx: Context) = of(ctx).getBoolean(KEY_ALERTS, true)
    fun cooldownMin(ctx: Context) = of(ctx).getInt(KEY_COOLDOWN_MIN, 0)
    fun rangeKm(ctx: Context) = of(ctx).getInt(KEY_RANGE_KM, 100)
    fun quietEnabled(ctx: Context) = of(ctx).getBoolean(KEY_QUIET_ENABLED, false)
    fun quietStartHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_START, 20)
    fun quietEndHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_END, 10)

    /**
     * True while alerts should stay silent. Handles ranges that wrap past
     * midnight (e.g. 20:00 → 10:00). Start == end never matches.
     */
    fun inQuietHours(ctx: Context, hourOfDay: Int): Boolean {
        if (!quietEnabled(ctx)) return false
        val start = quietStartHour(ctx)
        val end = quietEndHour(ctx)
        return when {
            start < end -> hourOfDay in start until end
            start > end -> hourOfDay >= start || hourOfDay < end
            else -> false
        }
    }
}
