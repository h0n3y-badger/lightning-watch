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
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    // US National Weather Service guidance: lightning within 10 miles means
    // get out of the water; stay out until 30 minutes after the last strike.
    private val unsafeKm = 16.0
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
        mapView.settings.javaScriptEnabled = true
        mapView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                mapReady = true
                pushMapData()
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

        handler.post(object : Runnable {
            override fun run() {
                updateUi()
                uiTicks++
                if (uiTicks % 10 == 0L) pushMapData()
                handler.postDelayed(this, 1_000)
            }
        })
    }

    private fun pushMapData() {
        if (!mapReady) return
        val now = System.currentTimeMillis()
        val strikes = JSONArray()
        for (s in MonitorState.strikesSnapshot.takeLast(2000)) {
            strikes.put(
                JSONArray()
                    .put(Math.round(s[0] * 1000.0) / 1000.0)
                    .put(Math.round(s[1] * 1000.0) / 1000.0)
                    .put((now - s[2].toLong()) / 60_000L)
            )
        }
        val data = JSONObject()
        if (!MonitorState.userLat.isNaN()) {
            data.put("lat", MonitorState.userLat).put("lon", MonitorState.userLon)
        }
        MonitorState.radarTemplate?.let { data.put("radar", it) }
        if (!MonitorState.windFromDeg.isNaN()) {
            data.put("windFromDeg", MonitorState.windFromDeg)
            data.put("windLabel", MonitorState.windMapLabel ?: "")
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

        val notifHint = if (!hasNotifPermission()) " · notifications OFF (alerts disabled)" else ""
        connStatus.text = when {
            !MonitorState.running -> "○ Monitor stopped — reopen or tap refresh to restart$notifHint"
            MonitorState.wsConnected ->
                "● Live — Blitzortung connected · alerts at ${MonitorService.WATCH_KM.toInt()}/${MonitorService.ALERT_KM.toInt()} km · ${MonitorState.strikesSeenTotal} strikes seen worldwide$notifHint"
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
