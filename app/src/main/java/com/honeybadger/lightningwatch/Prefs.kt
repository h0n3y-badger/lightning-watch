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
    const val KEY_ACCURACY_ACK = "accuracy_notice_ack"
    const val KEY_UPDATE_CHECK = "update_check_enabled"
    const val KEY_UPDATE_LAST_CHECK = "update_last_check"
    const val KEY_UPDATE_NOTIFIED = "update_notified_tag"

    /** Slider bounds: minimum minutes between alert notifications. */
    const val COOLDOWN_MIN_MINUTES = 0
    const val COOLDOWN_MAX_MINUTES = 60

    /** Slider bounds: watch radius (km) that triggers alerts, in 10 km steps.
     *  Max matches MonitorService.TRACK_KM (strikes beyond it aren't kept).
     *  The 30 km water-safety alert radius is fixed by the NWS rule and not
     *  a setting. */
    const val RANGE_MIN_KM = 30
    const val RANGE_MAX_KM = 300
    const val RANGE_STEP_KM = 10

    fun of(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun alertsEnabled(ctx: Context) = of(ctx).getBoolean(KEY_ALERTS, true)
    fun cooldownMin(ctx: Context) = of(ctx).getInt(KEY_COOLDOWN_MIN, 0)
    fun rangeKm(ctx: Context) = of(ctx).getInt(KEY_RANGE_KM, 100)
    fun quietEnabled(ctx: Context) = of(ctx).getBoolean(KEY_QUIET_ENABLED, false)
    fun quietStartHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_START, 20)
    fun quietEndHour(ctx: Context) = of(ctx).getInt(KEY_QUIET_END, 10)
    fun accuracyAcknowledged(ctx: Context) = of(ctx).getBoolean(KEY_ACCURACY_ACK, false)
    fun updateCheckEnabled(ctx: Context) = of(ctx).getBoolean(KEY_UPDATE_CHECK, true)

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
