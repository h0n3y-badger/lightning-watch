package com.honeybadger.lightningwatch

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.R.attr
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

/**
 * The main screen: what to do, why, and a map. It redraws when the service
 * reports something new and twice a minute for the clock, and does nothing
 * at all while it isn't visible.
 */
class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val units get() = Units.forLocale()
    private lateinit var map: StormMap
    private lateinit var monitorSwitch: MaterialSwitch

    private val clock = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pane by lazy { findViewById<View>(R.id.mapPane) }
        val wide = resources.configuration.screenWidthDp >= 600     // same limit as layout-w600dp
        val dp = resources.displayMetrics.density
        useWholeScreen(R.layout.activity_main) { bottom ->
            if (wide) pane.layoutParams = (pane.layoutParams as ViewGroup.MarginLayoutParams).apply {
                bottomMargin = maxOf(bottom, (12 * dp).toInt())
            }
        }
        // Never more than half the height: a map that fills the screen traps the finger that tries to scroll.
        if (!wide) pane.layoutParams = pane.layoutParams.apply {
            height = ((resources.configuration.screenHeightDp * 0.45f).coerceIn(160f, 440f) * dp).toInt()
        }
        map = findViewById(R.id.map)
        findViewById<View>(R.id.zoomIn).setOnClickListener { map.zoomIn() }
        findViewById<View>(R.id.zoomOut).setOnClickListener { map.zoomOut() }
        findViewById<View>(R.id.recentre).setOnClickListener { map.recentre() }
        findViewById<MaterialToolbar>(R.id.toolbar).setOnMenuItemClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            true
        }
        val bars = findViewById<LinearLayout>(R.id.forecastBars)
        repeat(4) { layoutInflater.inflate(R.layout.forecast_column, bars, true) }

        monitorSwitch = findViewById(R.id.monitorSwitch)
        monitorSwitch.isSaveEnabled = false
        monitorSwitch.setOnClickListener {
            if (monitorSwitch.isChecked) {
                Prefs.setMonitoring(this, true)
                begin()
            } else {
                Prefs.setMonitoring(this, false)
                stopService(Intent(this, MonitorService::class.java))
            }
            render()
        }
        if (!Prefs.welcomed(this)) welcome()
    }

    private fun welcome() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Welcome to Lightning Watch")
            .setMessage(
                "This app watches for lightning around you, day and night, and alerts you when it's time to take shelter.\n\n" +
                    "It needs your location to know what is near you, and permission to send alerts. " +
                    "There is no account, and nothing to set up.\n\n" +
                    "The satellite can be off by about ${units.distance(StormWatch.MARGIN_KM)}, so alerts come a little early, " +
                    "and it can miss flashes. If you hear thunder, go inside, whatever this app says."
            )
            .setCancelable(false)
            .setPositiveButton("Start watching") { _, _ ->
                Prefs.of(this).edit().putBoolean(Prefs.KEY_WELCOMED, true).apply()
                begin()
            }
            .show()
    }

    /** Start monitoring, asking for whatever permission is still missing. */
    private fun begin() {
        val need = ArrayList<String>()
        if (!MonitorService.hasLocationPermission(this)) {
            need += Manifest.permission.ACCESS_FINE_LOCATION
            need += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        if (MonitorService.hasLocationPermission(this)) MonitorService.start(this)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (MonitorService.hasLocationPermission(this) && Prefs.monitoring(this)) MonitorService.start(this)
        render()
    }

    // ---- Visible / not visible ----

    override fun onStart() {
        super.onStart()
        MonitorState.onChange = { render() }
        if (Prefs.welcomed(this) && Prefs.monitoring(this) && MonitorService.hasLocationPermission(this)) {
            // Also when already running: lets a service restarted in the background use live location again.
            MonitorService.start(this)
        }
        handler.post(clock)
    }

    override fun onStop() {
        MonitorState.onChange = null
        handler.removeCallbacks(clock)
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) map.release()
    }

    // ---- Drawing ----

    private fun render() {
        val now = System.currentTimeMillis()
        val a = MonitorState.assessment
        val on = Prefs.monitoring(this) && (MonitorState.running || MonitorService.hasLocationPermission(this))
        if (monitorSwitch.isChecked != on) monitorSwitch.isChecked = on

        renderStatus(
            Wording.status(
                running = on, a = a, problem = MonitorState.locationProblem, located = !MonitorState.lat.isNaN(),
                online = MonitorState.online, thunderToday = MonitorState.outlook?.thunderToday, now = now, u = units,
            )
        )
        renderFix()
        renderForecast(a?.forecast?.takeIf { on && it.hour >= 0.05f })
        renderFacts(a, now)
        renderAbout()
        map.show(
            MonitorState.lat, MonitorState.lon, StormWatch.DANGER_KM + StormWatch.MARGIN_KM,
            if (Prefs.rangeEnabled(this)) Prefs.rangeKm(this).toDouble() else 0.0,
            if (a != null) MonitorState.flashes else emptyList(), now
        )
    }

    /** Avoids re-announcing unchanged text to screen readers. */
    private fun setText(v: TextView, text: String) {
        if (v.text.toString() != text) v.text = text
    }

    private fun setText(id: Int, text: String) = setText(findViewById(id), text)

    private fun themeColor(attribute: Int) = MaterialColors.getColor(map, attribute)

    private fun renderStatus(s: Wording.Status) {
        val (back, front) = when (s.tone) {
            Wording.Tone.DANGER -> getColor(R.color.danger) to getColor(R.color.on_danger)
            Wording.Tone.COMING -> getColor(R.color.coming) to getColor(R.color.on_coming)
            Wording.Tone.NEARBY -> getColor(R.color.nearby) to getColor(R.color.on_nearby)
            Wording.Tone.CLEAR -> getColor(R.color.clear) to getColor(R.color.on_clear)
            else -> themeColor(attr.colorSurfaceContainerHighest) to themeColor(attr.colorOnSurface)
        }
        findViewById<MaterialCardView>(R.id.statusCard).setCardBackgroundColor(back)
        findViewById<ImageView>(R.id.statusIcon).apply {
            setImageResource(
                when (s.tone) {
                    Wording.Tone.DANGER -> R.drawable.ic_bolt
                    Wording.Tone.COMING, Wording.Tone.NEARBY -> R.drawable.ic_storm
                    Wording.Tone.CLEAR -> R.drawable.ic_clear
                    Wording.Tone.NO_DATA -> R.drawable.ic_no_data
                    Wording.Tone.WAITING -> R.drawable.ic_searching
                    Wording.Tone.OFF -> R.drawable.ic_off
                }
            )
            imageTintList = ColorStateList.valueOf(front)
        }
        findViewById<TextView>(R.id.statusTitle).setTextColor(front)
        findViewById<TextView>(R.id.statusDetail).setTextColor(front)
        setText(R.id.statusTitle, s.title)
        setText(R.id.statusDetail, s.detail)
    }

    private fun renderFix() {
        val fix: Pair<String, () -> Unit>? = when {
            !Prefs.welcomed(this) || !Prefs.monitoring(this) -> null
            !MonitorService.hasLocationPermission(this) ->
                "Location permission is off, so the app can't tell what is near you." to { askOrOpenSettings(Manifest.permission.ACCESS_FINE_LOCATION) }
            !alertsAllowed() ->
                "Notifications are off, so you won't get any alerts." to { openNotificationSettings() }
            !Prefs.alertsEnabled(this) ->
                "Alerts are turned off." to { Prefs.of(this).edit().putBoolean(Prefs.KEY_ALERTS, true).apply() }
            MonitorState.locationProblem?.contains("turned off") == true ->
                MonitorState.locationProblem!! to { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            else -> null
        }
        findViewById<View>(R.id.fixCard).visibility = if (fix == null) View.GONE else View.VISIBLE
        if (fix != null) {
            setText(R.id.fixText, fix.first)
            findViewById<Button>(R.id.fixButton).setOnClickListener { fix.second(); render() }
        }
    }

    private fun alertsAllowed() = getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Android stops showing the permission question after two refusals; then only Settings helps. */
    private fun askOrOpenSettings(permission: String) {
        if (shouldShowRequestPermissionRationale(permission)) begin()
        else open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openNotificationSettings() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) begin()
        else open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun open(i: Intent) {
        try { startActivity(i) } catch (_: Exception) {}
    }

    private fun renderForecast(f: StormModel.Forecast?) {
        findViewById<View>(R.id.forecastCard).visibility = if (f == null) View.GONE else View.VISIBLE
        if (f == null) return
        val bars = findViewById<LinearLayout>(R.id.forecastBars)
        val labels = listOf("Now–15", "15–30", "30–45", "45–60 min")
        for ((i, p) in f.quarters.withIndex()) {
            val column = bars.getChildAt(i)
            val percent = Wording.percent(p)
            setText(column.findViewById<TextView>(R.id.percent), percent)
            setText(column.findViewById<TextView>(R.id.time), labels[i])
            column.contentDescription = "In ${15 * i} to ${15 * i + 15} minutes: $percent"
            column.findViewById<View>(R.id.bar).apply {
                backgroundTintList = ColorStateList.valueOf(
                    if (p >= 0.5f) getColor(R.color.chance_high)
                    else if (p >= 0.2f) getColor(R.color.chance_mid)
                    else themeColor(attr.colorOutline)
                )
                layoutParams = layoutParams.apply { height = ((4 + 60 * p) * resources.displayMetrics.density).toInt() }
            }
        }
    }

    private fun renderFacts(a: Assessment?, now: Long) {
        val rows = ArrayList<Pair<Int, String>>()
        if (a != null && a.level != Level.NO_DATA) {
            rows += R.drawable.ic_bolt to (a.nearestKm?.let {
                val min = ((now - a.nearestTimeMillis) / 60_000).coerceAtLeast(0)
                val ago = if (min < 1) "just now" else "$min min ago"
                "Nearest lightning: ${units.distance(it)} ${Geo.compass(a.nearestBearing)}, $ago"
            } ?: "No lightning within ${units.distance(StormWatch.TRACK_KM)} in the last 30 minutes")
        }
        MonitorState.outlook?.let { o ->
            if (o.windKmh != null) {
                val from = o.windFromDeg?.let { " from the ${Geo.compass(it)}" } ?: ""
                val gust = o.gustKmh?.takeIf { it > o.windKmh + 8 }?.let { ", gusts ${units.speed(it)}" } ?: ""
                rows += R.drawable.ic_wind to "Wind: ${units.speed(o.windKmh)}$from$gust"
            }
            o.thunderToday?.let { rows += R.drawable.ic_storm to "Chance of thunder in the next 12 hours: $it%" }
        }
        MonitorState.placeName?.let { rows += R.drawable.ic_place to it }
        findViewById<View>(R.id.factsCard).visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        val list = findViewById<LinearLayout>(R.id.facts)
        while (list.childCount > rows.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < rows.size) layoutInflater.inflate(R.layout.fact_row, list, true)
        for ((i, row) in rows.withIndex()) {
            val v = list.getChildAt(i) as TextView
            v.setCompoundDrawablesRelativeWithIntrinsicBounds(row.first, 0, 0, 0)
            setText(v, row.second)
        }
    }

    private fun renderAbout() {
        val a = MonitorState.assessment
        val status = if (MonitorState.running && a != null && a.dataTimeMillis > 0) {
            val age = ((System.currentTimeMillis() - a.dataTimeMillis) / 60_000).coerceAtLeast(0)
            "Data from ${GlmClient.satelliteFor(MonitorState.lon)} is $age min old. " +
                "${MonitorState.checks} checks and ${"%.1f".format(Locale.US, MonitorState.bytesFetched / 1e6)} MB since start.\n\n"
        } else ""
        setText(
            R.id.about, status +
                "Lightning: NOAA GOES satellites. Wind and thunder chance: US National Weather Service. Rain: NOAA radar. " +
                "Map: Natural Earth. All free public data. Not affiliated with or endorsed by NOAA. " +
                "The chance of lightning is this app's own estimate, worked out on your phone. " +
                "No app sees every flash: when in doubt, go inside."
        )
    }
}
