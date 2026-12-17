package com.honeybadger.lightningwatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The one screen: what to do, why, and a map. It redraws when the service
 * reports something new and twice a minute for the clock, and does nothing
 * at all while it isn't visible.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val units get() = Units.forLocale()
    private lateinit var mapView: WebView
    private lateinit var monitorSwitch: Switch
    private var mapReady = false

    private val clock = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupMap()
        setupSettings()
        monitorSwitch = findViewById(R.id.monitorSwitch)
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
        AlertDialog.Builder(this)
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
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        if (MonitorService.hasLocationPermission(this)) MonitorService.start(this)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (MonitorService.hasLocationPermission(this) && Prefs.monitoring(this)) MonitorService.start(this)
        render()
    }

    // ---- Visible / not visible ----

    override fun onStart() {
        super.onStart()
        mapView.onResume()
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
        mapView.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        mapView.destroy()
        super.onDestroy()
    }

    // ---- Drawing ----

    private fun render() {
        val now = System.currentTimeMillis()
        val a = MonitorState.assessment
        val on = Prefs.monitoring(this) && (MonitorState.running || MonitorService.hasLocationPermission(this))
        monitorSwitch.isChecked = on

        val s = Wording.status(
            running = on, a = a, problem = MonitorState.locationProblem, located = !MonitorState.lat.isNaN(),
            online = MonitorState.online, thunderToday = MonitorState.outlook?.thunderToday, now = now, u = units,
        )
        findViewById<View>(R.id.statusCard).backgroundTintList = ColorStateList.valueOf(Color.parseColor(s.color))
        setText(R.id.statusTitle, s.title)
        setText(R.id.statusDetail, s.detail)

        renderFix()
        renderForecast(if (on) a?.forecast else null)
        renderFacts(a, now)
        renderAbout()
        pushMap(a, now)
    }

    /** Avoids re-announcing unchanged text to screen readers. */
    private fun setText(id: Int, text: String) {
        val v = findViewById<TextView>(id)
        if (v.text.toString() != text) v.text = text
    }

    private fun renderFix() {
        val fix: Pair<String, () -> Unit>? = when {
            !Prefs.welcomed(this) || !Prefs.monitoring(this) -> null
            !MonitorService.hasLocationPermission(this) ->
                "Location permission is off, so the app can't tell what is near you." to { askOrOpenSettings(Manifest.permission.ACCESS_FINE_LOCATION) }
            !alertsAllowed() ->
                "Notifications are off, so you won't get any alerts." to { openNotificationSettings() }
            !Prefs.alertsEnabled(this) ->
                "Alerts are turned off." to {
                    findViewById<Switch>(R.id.alertsSwitch).isChecked = true
                }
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
        if (Build.VERSION.SDK_INT >= 33 && shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) begin()
        else open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun open(i: Intent) {
        try { startActivity(i) } catch (_: Exception) {}
    }

    private fun renderForecast(f: StormModel.Forecast?) {
        val card = findViewById<View>(R.id.forecastCard)
        card.visibility = if (f == null) View.GONE else View.VISIBLE
        if (f == null) return
        val row = findViewById<LinearLayout>(R.id.forecastBars)
        row.removeAllViews()
        val labels = listOf("Now–15", "15–30", "30–45", "45–60 min")
        val dp = resources.displayMetrics.density
        for ((i, p) in f.quarters.withIndex()) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            }
            col.addView(TextView(this).apply {
                text = Wording.percent(p)
                textSize = 17f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            val track = FrameLayout(this)
            track.addView(
                View(this).apply {
                    setBackgroundResource(R.drawable.card)
                    backgroundTintList = ColorStateList.valueOf(
                        Color.parseColor(if (p >= 0.5f) "#E53935" else if (p >= 0.2f) "#FB8C00" else "#78909C")
                    )
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ((4 + 44 * p) * dp).toInt(), Gravity.BOTTOM)
            )
            col.addView(track, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (50 * dp).toInt()).apply {
                setMargins((5 * dp).toInt(), (4 * dp).toInt(), (5 * dp).toInt(), (4 * dp).toInt())
            })
            col.addView(TextView(this).apply {
                text = labels[i]
                textSize = 13f
                setTextColor(Color.parseColor("#B0BEC5"))
                gravity = Gravity.CENTER
            })
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun renderFacts(a: Assessment?, now: Long) {
        val lines = ArrayList<String>()
        if (a != null && a.level != Level.NO_DATA) {
            lines += a.nearestKm?.let {
                val min = ((now - a.nearestTimeMillis) / 60_000).coerceAtLeast(0)
                val ago = if (min < 1) "just now" else "$min min ago"
                "⚡ Nearest lightning: ${units.distance(it)} ${Geo.compass(a.nearestBearing)}, $ago"
            } ?: "⚡ No lightning within ${units.distance(StormWatch.TRACK_KM)} in the last 30 minutes"
        }
        MonitorState.outlook?.let { o ->
            if (o.windKmh != null) {
                val from = o.windFromDeg?.let { " from the ${Geo.compass(it)}" } ?: ""
                val gust = o.gustKmh?.takeIf { it > o.windKmh + 8 }?.let { ", gusts ${units.speed(it)}" } ?: ""
                lines += "💨 Wind: ${units.speed(o.windKmh)}$from$gust"
            }
            o.thunderToday?.let { lines += "🌩 Chance of thunder in the next 12 hours: $it%" }
        }
        MonitorState.placeName?.let { lines += "📍 $it" }
        val v = findViewById<View>(R.id.facts)
        v.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        setText(R.id.facts, lines.joinToString("\n"))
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

    // ---- Map ----

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupMap() {
        mapView = findViewById(R.id.mapView)
        mapView.settings.apply {
            javaScriptEnabled = true
            // map.html only needs file:///android_asset and https radar images
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        mapView.setBackgroundColor(Color.parseColor("#0E1A26"))
        mapView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                mapReady = true
                render()
            }

            // Never navigate the JS-enabled map away from the bundled page.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest) = true
        }
        // Let the map pan instead of scrolling the page
        mapView.setOnTouchListener { v, _ ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
        mapView.loadUrl("file:///android_asset/map.html")
    }

    private fun pushMap(a: Assessment?, now: Long) {
        if (!mapReady) return
        val data = JSONObject()
        if (!MonitorState.lat.isNaN()) data.put("lat", MonitorState.lat).put("lon", MonitorState.lon)
        data.put("dangerKm", StormWatch.DANGER_KM + StormWatch.MARGIN_KM)
        data.put("rangeKm", if (Prefs.rangeEnabled(this)) Prefs.rangeKm(this) else 0)
        val flashes = JSONArray()
        if (a != null) for (f in MonitorState.flashes.takeLast(3000)) {
            flashes.put(
                JSONArray().put(Math.round(f.lat * 1000.0) / 1000.0).put(Math.round(f.lon * 1000.0) / 1000.0)
                    .put((now - f.timeMillis) / 60_000L)
            )
        }
        data.put("flashes", flashes)
        mapView.evaluateJavascript("window.updateData($data)", null)
    }

    // ---- Settings ----

    private fun setupSettings() {
        val prefs = Prefs.of(this)
        val panel = findViewById<View>(R.id.settingsPanel)
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            panel.visibility = if (panel.visibility == View.GONE) View.VISIBLE else View.GONE
        }
        bindSwitch(R.id.alertsSwitch, Prefs.KEY_ALERTS, Prefs.alertsEnabled(this)) { render() }
        bindSwitch(R.id.updatesSwitch, Prefs.KEY_UPDATE_CHECK, Prefs.updateCheckEnabled(this)) {}

        val quietRow = findViewById<View>(R.id.quietRow)
        bindSwitch(R.id.quietSwitch, Prefs.KEY_QUIET_ENABLED, Prefs.quietEnabled(this)) {
            quietRow.visibility = if (it) View.VISIBLE else View.GONE
        }
        bindHour(R.id.quietStartSpinner, Prefs.quietStartHour(this), Prefs.KEY_QUIET_START)
        bindHour(R.id.quietEndSpinner, Prefs.quietEndHour(this), Prefs.KEY_QUIET_END)

        val rangeRow = findViewById<View>(R.id.rangeRow)
        bindSwitch(R.id.rangeSwitch, Prefs.KEY_RANGE_ENABLED, Prefs.rangeEnabled(this)) {
            rangeRow.visibility = if (it) View.VISIBLE else View.GONE
            render()
        }
        bindSlider(
            R.id.rangeSlider, R.id.rangeValue, Prefs.RANGE_MIN_KM, Prefs.RANGE_MAX_KM, Prefs.RANGE_STEP_KM,
            Prefs.rangeKm(this), { units.distance(it.toDouble()) }
        ) { prefs.edit().putInt(Prefs.KEY_RANGE_KM, it).apply(); render() }
        bindSlider(
            R.id.cooldownSlider, R.id.cooldownValue, 0, Prefs.COOLDOWN_MAX_MINUTES, 5,
            Prefs.cooldownMin(this), { if (it == 0) "None" else "$it min" }
        ) { prefs.edit().putInt(Prefs.KEY_COOLDOWN_MIN, it).apply() }
    }

    private fun bindSwitch(id: Int, key: String, initial: Boolean, onChange: (Boolean) -> Unit) {
        val s = findViewById<Switch>(id)
        s.isChecked = initial
        s.setOnCheckedChangeListener { _, on ->
            Prefs.of(this).edit().putBoolean(key, on).apply()
            onChange(on)
        }
        if (key == Prefs.KEY_QUIET_ENABLED) findViewById<View>(R.id.quietRow).visibility = if (initial) View.VISIBLE else View.GONE
        if (key == Prefs.KEY_RANGE_ENABLED) findViewById<View>(R.id.rangeRow).visibility = if (initial) View.VISIBLE else View.GONE
    }

    /** SeekBar working in `step`-sized notches; saves when the thumb is released. */
    private fun bindSlider(
        barId: Int, valueId: Int, min: Int, max: Int, step: Int, initial: Int,
        label: (Int) -> String, onPick: (Int) -> Unit,
    ) {
        val bar = findViewById<SeekBar>(barId)
        val value = findViewById<TextView>(valueId)
        fun at(progress: Int) = min + progress * step
        bar.max = (max - min) / step
        bar.progress = (initial.coerceIn(min, max) - min + step / 2) / step
        value.text = label(at(bar.progress))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                value.text = label(at(progress))
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) = onPick(at(sb.progress))
        })
    }

    private fun bindHour(id: Int, selected: Int, key: String) {
        val spinner = findViewById<Spinner>(id)
        val fmt = android.text.format.DateFormat.getTimeFormat(this)
        val labels = (0..23).map {
            fmt.format(java.util.Calendar.getInstance().apply { set(java.util.Calendar.HOUR_OF_DAY, it); set(java.util.Calendar.MINUTE, 0) }.time)
        }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(selected.coerceIn(0, 23))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, rowId: Long) =
                Prefs.of(this@MainActivity).edit().putInt(key, pos).apply()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }
}
