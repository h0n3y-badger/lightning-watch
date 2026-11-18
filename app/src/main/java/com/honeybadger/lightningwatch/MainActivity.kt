package com.honeybadger.lightningwatch

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    // Unsafe radius matches the service's alert notification (30 km, wider
    // than the NWS 10-mile rule); stay out until 30 min after the last strike.
    private val unsafeKm = MonitorService.ALERT_KM
    private val cautionKm = 40.0

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var waterBanner: TextView
    private lateinit var waterDetail: TextView
    private lateinit var strikeDistance: TextView
    private lateinit var strikeDetail: TextView
    private lateinit var locationView: TextView
    private lateinit var windView: TextView
    private lateinit var connStatus: TextView
    private lateinit var radarInfo: TextView
    private lateinit var mapView: WebView
    private var mapReady = false
    private var uiTicks = 0L
    private var pushedVersion = -1L
    private var pushedMinute = -1L
    private var pushedRangeKm = -1
    private val uiLoop = object : Runnable {
        override fun run() {
            updateUi()
            uiTicks++
            if (uiTicks % 10 == 0L) pushMapData()
            handler.postDelayed(this, 1_000)
        }
    }
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        waterBanner = findViewById(R.id.waterBanner)
        waterDetail = findViewById(R.id.waterDetail)
        strikeDistance = findViewById(R.id.strikeDistance)
        strikeDetail = findViewById(R.id.strikeDetail)
        locationView = findViewById(R.id.locationText)
        windView = findViewById(R.id.windText)
        connStatus = findViewById(R.id.connStatus)
        radarInfo = findViewById(R.id.radarInfo)
        mapView = findViewById(R.id.mapView)
        mapView.settings.apply {
            javaScriptEnabled = true
            // map.html only needs file:///android_asset and https tiles
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        mapView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                mapReady = true
                pushedVersion = -1L
                pushMapData()
            }

            // Never navigate the JS-enabled map away from the bundled page
            // (e.g. tapping the Leaflet attribution link); open https links outside.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "https" && request.hasGesture()) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                }
                return true
            }
        }
        // Let the map pan instead of scrolling the page
        mapView.setOnTouchListener { v, _ ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
        mapView.loadUrl("file:///android_asset/map.html")
        findViewById<Button>(R.id.refreshButton).setOnClickListener {
            if (hasLocationPermission()) {
                startForegroundService(
                    Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_REFRESH)
                )
            }
        }
        setupNotifSettings()

        if (hasLocationPermission()) {
            startMonitor()
        } else {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
        }
    }

    // UI + map refresh only while visible; the service keeps monitoring.
    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(uiLoop)
        handler.post(uiLoop)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(uiLoop)
    }

    private fun pushMapData() {
        if (!mapReady) return
        val now = System.currentTimeMillis()
        val rangeKm = Prefs.rangeKm(this)
        // Strike colours depend on age in minutes, so redraw when the set,
        // the minute or the watch range changes, not on every tick.
        val version = MonitorState.strikesVersion
        val minute = now / 60_000L
        val sendStrikes = version != pushedVersion || minute != pushedMinute
        val data = JSONObject()
        if (!MonitorState.userLat.isNaN()) {
            data.put("lat", MonitorState.userLat).put("lon", MonitorState.userLon)
        }
        MonitorState.radarTemplate?.let { data.put("radar", it) }
        if (!MonitorState.windFromDeg.isNaN()) {
            data.put("windFromDeg", MonitorState.windFromDeg)
            data.put("windLabel", MonitorState.windMapLabel ?: "")
        }
        data.put("rangeKm", rangeKm)
        if (!sendStrikes && rangeKm == pushedRangeKm) {
            mapView.evaluateJavascript("window.updateData($data)", null)
            return
        }
        pushedVersion = version
        pushedMinute = minute
        pushedRangeKm = rangeKm
        val strikes = JSONArray()
        for (s in MonitorState.strikesSnapshot.takeLast(2000)) {
            strikes.put(
                JSONArray()
                    .put(Math.round(s[0] * 1000.0) / 1000.0)
                    .put(Math.round(s[1] * 1000.0) / 1000.0)
                    .put((now - s[2].toLong()) / 60_000L)
            )
        }
        data.put("strikes", strikes)
        mapView.evaluateJavascript("window.updateData($data)", null)
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission() && !MonitorState.running) startMonitor()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        // The monitor service keeps running for background alerts;
        // stop it from its notification.
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (hasLocationPermission()) {
            startMonitor()
        } else {
            locationView.text = "Location permission denied — grant it in Settings to use this app"
        }
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun startMonitor() {
        startForegroundService(Intent(this, MonitorService::class.java))
    }

    // ---- Notification settings panel ----

    private fun setupNotifSettings() {
        val prefs = Prefs.of(this)
        val panel = findViewById<LinearLayout>(R.id.notifSettingsPanel)
        val toggle = findViewById<Button>(R.id.notifSettingsButton)
        toggle.setOnClickListener {
            val open = panel.visibility == View.GONE
            panel.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = if (open) "⚙ Notification settings ▴" else "⚙ Notification settings ▾"
        }

        val alertsSwitch = findViewById<Switch>(R.id.alertsSwitch)
        alertsSwitch.isChecked = Prefs.alertsEnabled(this)
        alertsSwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean(Prefs.KEY_ALERTS, on).apply()
        }

        bindSlider(
            R.id.cooldownSlider, R.id.cooldownValue,
            min = Prefs.COOLDOWN_MIN_MINUTES, max = Prefs.COOLDOWN_MAX_MINUTES, step = 1,
            initial = Prefs.cooldownMin(this),
            label = { min ->
                when {
                    min == 0 -> "No delay"
                    min < 60 -> "$min min"
                    else -> "1 hour"
                }
            }
        ) { prefs.edit().putInt(Prefs.KEY_COOLDOWN_MIN, it).apply() }

        bindSlider(
            R.id.rangeSlider, R.id.rangeValue,
            min = Prefs.RANGE_MIN_KM, max = Prefs.RANGE_MAX_KM, step = Prefs.RANGE_STEP_KM,
            initial = Prefs.rangeKm(this),
            label = { km -> "$km km (${(km * 0.621371).roundToInt()} mi)" }
        ) { prefs.edit().putInt(Prefs.KEY_RANGE_KM, it).apply() }

        val quietRow = findViewById<LinearLayout>(R.id.quietRow)
        val quietSwitch = findViewById<Switch>(R.id.quietSwitch)
        fun applyQuietEnabled(on: Boolean) {
            quietRow.alpha = if (on) 1f else 0.4f
            findViewById<Spinner>(R.id.quietStartSpinner).isEnabled = on
            findViewById<Spinner>(R.id.quietEndSpinner).isEnabled = on
        }
        quietSwitch.isChecked = Prefs.quietEnabled(this)
        applyQuietEnabled(quietSwitch.isChecked)
        quietSwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean(Prefs.KEY_QUIET_ENABLED, on).apply()
            applyQuietEnabled(on)
        }

        val hours = (0..23).map { "%02d:00".format(Locale.US, it) }
        bindSpinner(R.id.quietStartSpinner, hours, Prefs.quietStartHour(this)) {
            prefs.edit().putInt(Prefs.KEY_QUIET_START, it).apply()
        }
        bindSpinner(R.id.quietEndSpinner, hours, Prefs.quietEndHour(this)) {
            prefs.edit().putInt(Prefs.KEY_QUIET_END, it).apply()
        }
    }

    /** Wires a SeekBar to an int pref. The bar works in `step`-sized notches;
     *  the label TextView tracks the thumb live and every user change saves. */
    private fun bindSlider(
        barId: Int, valueId: Int, min: Int, max: Int, step: Int,
        initial: Int, label: (Int) -> String, onPick: (Int) -> Unit
    ) {
        val bar = findViewById<SeekBar>(barId)
        val valueView = findViewById<TextView>(valueId)
        fun toValue(progress: Int) = min + progress * step
        bar.max = (max - min) / step
        bar.progress = ((initial.coerceIn(min, max) - min) + step / 2) / step
        valueView.text = label(toValue(bar.progress))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                valueView.text = label(toValue(progress))
                if (fromUser) onPick(toValue(progress))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun bindSpinner(id: Int, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val spinner = findViewById<Spinner>(id)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(selected.coerceIn(0, labels.size - 1))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, rowId: Long) = onPick(pos)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun updateUi() {
        val now = System.currentTimeMillis()
        val userLat = MonitorState.userLat
        val nearestKm = MonitorState.nearestKm
        val nearestAgeMin = MonitorState.nearestAgeMin

        locationView.text = when {
            !userLat.isNaN() -> {
                val coords = "%.4f, %.4f".format(Locale.US, userLat, MonitorState.userLon)
                MonitorState.placeName?.let { "$it\n$coords" } ?: coords
            }
            else -> MonitorState.locationStatus ?: "Locating…"
        }
        MonitorState.windText?.let { windView.text = it }

        val radarAt = if (MonitorState.radarTimeMillis != 0L) {
            "Radar frame ${timeFmt.format(Date(MonitorState.radarTimeMillis))}"
        } else {
            "Loading radar…"
        }
        radarInfo.text = radarAt + " · Storm trend: " + (MonitorState.trendText ?: "n/a (needs strikes in range)")

        val hourNow = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val notifHint = when {
            !hasNotifPermission() -> " · notifications OFF (alerts disabled)"
            !Prefs.alertsEnabled(this) -> " · alerts turned off in settings"
            Prefs.inQuietHours(this, hourNow) -> " · quiet hours (alerts muted)"
            else -> ""
        }
        connStatus.text = when {
            !MonitorState.running -> "○ Monitor stopped — reopen or tap refresh to restart$notifHint"
            MonitorState.wsConnected ->
                "● Live — Blitzortung connected · alerts at ${Prefs.rangeKm(this)}/${MonitorService.ALERT_KM.toInt()} km · ${MonitorState.strikesSeenTotal} strikes seen worldwide$notifHint"
            else -> "○ Reconnecting to lightning network…$notifHint"
        }

        if (nearestKm == Double.MAX_VALUE) {
            strikeDistance.text = "None nearby"
            strikeDetail.text = "No strikes within ${MonitorService.TRACK_KM.toInt()} km in the last 30 min"
        } else {
            strikeDistance.text = "%.1f km  (%.1f mi)".format(Locale.US, nearestKm, nearestKm * 0.621371)
            strikeDetail.text = "${MonitorState.strikeCount} strike(s) within ${MonitorService.TRACK_KM.toInt()} km in the last 30 min · nearest was $nearestAgeMin min ago"
        }

        val monitoringSince = MonitorState.monitoringSince
        val monitoredMin = if (monitoringSince == 0L) 0 else (now - monitoringSince) / 60_000L
        when {
            userLat.isNaN() -> setBanner("#37474F", "WATER SAFETY: WAITING", "Need your location first")
            !MonitorState.wsConnected && MonitorState.strikeCount == 0 -> setBanner(
                "#37474F", "WATER SAFETY: NO DATA",
                "Not connected to the lightning network — treat as unsafe"
            )
            nearestKm <= unsafeKm -> setBanner(
                "#C62828", "UNSAFE — GET OUT OF THE WATER",
                "Lightning %.1f km away, $nearestAgeMin min ago. Stay out until 30 min after the last nearby strike.".format(Locale.US, nearestKm)
            )
            nearestKm <= cautionKm -> setBanner(
                "#EF6C00", "CAUTION — STORM NEARBY",
                "Lightning %.1f km away. Storms can move fast; be ready to leave the water.".format(Locale.US, nearestKm)
            )
            else -> {
                val caveat = if (monitoredMin < 30) " (monitoring only $monitoredMin min so far — full 30-min picture at 30)" else ""
                setBanner("#2E7D32", "SAFE — NO LIGHTNING THREAT", "No strikes within ${cautionKm.toInt()} km in the last 30 min$caveat")
            }
        }
    }

    private fun setBanner(color: String, title: String, detail: String) {
        waterBanner.setBackgroundColor(Color.parseColor(color))
        waterBanner.text = title
        waterDetail.text = detail
    }
}
