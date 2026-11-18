package com.honeybadger.lightningwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Foreground service that keeps polling NOAA GOES lightning data with the
 * screen off and fires alert notifications on zone changes:
 * flashes enter the user's watch range, enter 30 km, and all-clear (no
 * flashes inside the radius for the whole 30-min window, matching the NWS
 * wait rule). GLM positions can be off by ~8 km, so every zone check treats
 * a flash as [POSITION_ERROR_KM] closer than reported: alerts err early.
 * Alerts respect the user's on/off, cooldown, and quiet-hours settings in
 * [Prefs].
 */
class MonitorService : Service() {

    private data class Strike(val lat: Double, val lon: Double, val timeMillis: Long)

    private val handler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient()
    private val strikes = ArrayDeque<Strike>()
    private lateinit var glm: GlmClient
    private lateinit var nm: NotificationManager

    /** 0 = clear, 1 = within watch range, 2 = within 30 km (alert) */
    private var zone = 0
    private var lastOngoingText = ""
    private var tickCount = 0L
    private var lastApproachNotif = 0L
    private var lastAlertAt = 0L
    private var snapshotSig = ""
    private var locateRetryPending = false
    private val locateRetry = Runnable { locateRetryPending = false; locate() }
    /** Per-host "don't call before" times, set when a server answers 429. */
    private val backoffUntil = HashMap<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Monitoring status", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Lightning alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Lightning entering the watch range / 30 km and all-clear"
                enableVibration(true)
            }
        )
        startForeground(NOTIF_ONGOING, buildOngoing("Starting…"))
        MonitorState.running = true

        glm = GlmClient(handler, ::isTracked, ::onStrike) { ok, satellite, dataTime ->
            if (ok) {
                MonitorState.feedSatellite = satellite
                MonitorState.feedDataTimeMillis = dataTime
                MonitorState.feedLive = true
                if (MonitorState.monitoringSince == 0L) {
                    MonitorState.monitoringSince = System.currentTimeMillis()
                }
            } else {
                MonitorState.feedLive = false
            }
        }
        glm.start()
        locate()
        fetchWind()
        fetchRadar()

        handler.post(object : Runnable {
            override fun run() {
                MonitorState.strikesSeenTotal = glm.flashesSeenTotal
                MonitorState.bytesFetched = glm.bytesFetchedTotal
                // Data older than 3 min means the feed is stuck or offline.
                val dataAt = MonitorState.feedDataTimeMillis
                if (dataAt != 0L && System.currentTimeMillis() - dataAt > 180_000L) MonitorState.feedLive = false
                recompute()
                // Read every GOES file while lightning is anywhere in tracking
                // range; otherwise sample one file a minute.
                val wantActive = strikes.isNotEmpty()
                if (wantActive != glm.active) {
                    glm.active = wantActive
                    if (wantActive) glm.pollSoon()
                }
                tickCount++
                if (tickCount % 720 == 1L) UpdateChecker.maybeCheck(this@MonitorService, http)  // hourly look, daily fetch
                if (tickCount % 12 == 0L) locate()      // every minute
                // Open-Meteo "current" values only refresh every 15 min
                if (tickCount % 120 == 6L) fetchWind()  // every 10 min, offset
                if (tickCount % 60 == 30L) fetchRadar() // every 5 min (frames update ~10 min)
                handler.postDelayed(this, 5_000)
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH -> { locate(); fetchWind() }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        MonitorState.running = false
        MonitorState.feedLive = false
        glm.stop()
        handler.removeCallbacksAndMessages(null)
    }

    // ---- Lightning ----

    /** Worker-thread prefilter: only flashes within TRACK_KM reach the main thread. */
    private fun isTracked(lat: Double, lon: Double): Boolean {
        val uLat = MonitorState.userLat
        val uLon = MonitorState.userLon
        if (uLat.isNaN()) return false
        // Cheap latitude reject before the trig (1 deg lat ~ 111 km)
        if (Math.abs(lat - uLat) > TRACK_KM / 111.0 + 0.1) return false
        return haversineKm(uLat, uLon, lat, lon) <= TRACK_KM
    }

    private fun onStrike(lat: Double, lon: Double, timeMillis: Long) {
        val uLat = MonitorState.userLat
        val uLon = MonitorState.userLon
        if (uLat.isNaN()) return
        val d = haversineKm(uLat, uLon, lat, lon)
        if (d <= TRACK_KM) {
            strikes.add(Strike(lat, lon, timeMillis))
            if (d < MonitorState.nearestKm) recompute()
        }
    }

    private fun recompute() {
        val now = System.currentTimeMillis()
        val cutoff = now - WINDOW_MS
        while (strikes.isNotEmpty() && strikes.peekFirst().timeMillis < cutoff) strikes.pollFirst()

        val uLat = MonitorState.userLat
        val uLon = MonitorState.userLon
        var nearest = Double.MAX_VALUE
        var nearestTime = 0L
        val newBucket = ArrayList<Double>()  // strike distances, last 10 min
        val oldBucket = ArrayList<Double>()  // 10-20 min ago
        val sig = "${strikes.size}:${strikes.peekFirst()?.timeMillis}:${strikes.peekLast()?.timeMillis}:$uLat:$uLon"
        val rebuildSnapshot = sig != snapshotSig
        val snapshot = if (rebuildSnapshot) ArrayList<DoubleArray>(strikes.size) else null
        if (!uLat.isNaN()) {
            for (s in strikes) {
                val d = haversineKm(uLat, uLon, s.lat, s.lon)
                if (d < nearest) { nearest = d; nearestTime = s.timeMillis }
                val age = now - s.timeMillis
                if (age <= 10 * 60_000L) newBucket.add(d)
                else if (age <= 20 * 60_000L) oldBucket.add(d)
                snapshot?.add(doubleArrayOf(s.lat, s.lon, s.timeMillis.toDouble()))
            }
        }
        MonitorState.nearestKm = nearest
        MonitorState.nearestAgeMin = if (nearestTime == 0L) 0 else (now - nearestTime) / 60_000L
        MonitorState.strikeCount = strikes.size
        if (snapshot != null) {
            snapshotSig = sig
            MonitorState.strikesSnapshot = snapshot
            MonitorState.strikesVersion++
        }

        evaluateTrend(newBucket, oldBucket, now)
        evaluateZone(nearest)
        updateOngoing(nearest)
    }

    /**
     * Storm-approach detection: compare the leading edge (10th-percentile
     * strike distance) of the last 10 minutes against the 10 minutes before.
     * A shrinking edge means the active lightning area is moving toward us.
     */
    private fun evaluateTrend(newBucket: List<Double>, oldBucket: List<Double>, now: Long) {
        if (newBucket.size < MIN_TREND_STRIKES || oldBucket.size < MIN_TREND_STRIKES) {
            MonitorState.trendText = null
            return
        }
        val edgeNew = percentile10(newBucket)
        val edgeOld = percentile10(oldBucket)
        // Buckets are 10 min apart, so km shrunk per bucket * 6 = km/h
        val speedKmh = (edgeOld - edgeNew) * 6.0
        val trend: String
        if (speedKmh >= TREND_MIN_KMH) {
            val etaMin = (edgeNew / speedKmh * 60).toLong()
            trend = "approaching at ~%.0f km/h · edge ~%.0f km".format(Locale.US, speedKmh, edgeNew) +
                if (etaMin in 1..360) " · ETA ~$etaMin min" else ""
            if (edgeNew <= APPROACH_NOTIFY_KM && speedKmh >= APPROACH_NOTIFY_KMH &&
                zone < 2 && now - lastApproachNotif > APPROACH_COOLDOWN_MS
            ) {
                lastApproachNotif = now
                alert(
                    "⛈ Storm heading toward you",
                    "Lightning leading edge ~%.0f km away, closing at ~%.0f km/h%s.".format(
                        Locale.US, edgeNew, speedKmh,
                        if (etaMin in 1..360) " — roughly $etaMin min out" else ""
                    )
                )
            }
        } else if (speedKmh <= -TREND_MIN_KMH) {
            trend = "moving away at ~%.0f km/h".format(Locale.US, -speedKmh)
        } else {
            trend = "roughly stationary"
        }
        MonitorState.trendText = trend
    }

    private fun percentile10(dists: List<Double>): Double {
        val sorted = dists.sorted()
        return sorted[(sorted.size / 10).coerceAtMost(sorted.size - 1)]
    }

    private fun evaluateZone(nearestReported: Double) {
        val watchKm = Prefs.rangeKm(this).toDouble()
        // Err early: assume each flash is as close as its position error allows.
        val nearest = if (nearestReported == Double.MAX_VALUE) nearestReported
            else (nearestReported - POSITION_ERROR_KM).coerceAtLeast(0.0)
        // 5/10 km hysteresis so the boundary doesn't flap
        val z = when {
            nearest <= ALERT_KM -> 2
            zone == 2 && nearest <= ALERT_KM + 5 -> 2
            nearest <= watchKm -> 1
            zone >= 1 && nearest <= watchKm + 10 -> 1
            else -> 0
        }
        if (z == zone) return
        val old = zone
        zone = z
        val km = "%.0f".format(Locale.US, nearestReported)
        val err = "±${POSITION_ERROR_KM.toInt()} km"
        when {
            z == 2 -> alert(
                "⚡ Lightning within ${ALERT_KM.toInt()} km",
                "Nearest flash ~$km km away ($err) — unsafe for water. Get out and stay out until 30 min after the last close strike."
            )
            z == 1 && old == 0 -> alert(
                "Lightning within ${watchKm.toInt()} km",
                "Nearest flash ~$km km away ($err). Storm in the area — keep an eye on it."
            )
            z == 1 && old == 2 -> alert(
                "Lightning receding — beyond ${ALERT_KM.toInt()} km",
                "Nearest flash in the last 30 min is ~$km km away ($err). Still within ${watchKm.toInt()} km."
            )
            z == 0 -> alert(
                "All clear",
                "No lightning within ${watchKm.toInt()} km for the last 30 minutes."
            )
        }
    }

    // ---- Notifications ----

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * Zone-change state above still updates while muted; only the
     * notification itself is suppressed by the user's settings.
     */
    private fun alert(title: String, text: String) {
        if (!Prefs.alertsEnabled(this)) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (Prefs.inQuietHours(this, hour)) return
        val now = System.currentTimeMillis()
        if (now - lastAlertAt < Prefs.cooldownMin(this) * 60_000L) return
        lastAlertAt = now
        val n = Notification.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ALERT, n)
    }

    private fun buildOngoing(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MonitorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Lightning Watch — monitoring")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notif), "Stop monitoring", stop
                ).build()
            )
            .build()
    }

    private fun updateOngoing(nearest: Double) {
        val text = when {
            MonitorState.userLat.isNaN() -> "Waiting for location…"
            !MonitorState.feedLive && strikes.isEmpty() -> "Waiting for GOES lightning data…"
            nearest == Double.MAX_VALUE -> "No lightning within ${TRACK_KM.toInt()} km (30 min)"
            else -> "Nearest flash ~%.0f km (±8) · %d tracked · %s".format(
                Locale.US, nearest, strikes.size,
                when (zone) { 2 -> "UNSAFE zone"; 1 -> "watch zone"; else -> "clear" }
            )
        }
        if (text != lastOngoingText) {
            lastOngoingText = text
            nm.notify(NOTIF_ONGOING, buildOngoing(text))
        }
    }

    // ---- Location / weather (same sources as before) ----

    private fun locate() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = when {
            Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> {
                MonitorState.locationStatus = "Location is turned off — enable it in quick settings"
                return
            }
        }
        MonitorState.locationStatus = "Locating…"
        try {
            lm.getCurrentLocation(provider, null, mainExecutor) { loc ->
                val best = loc ?: lastKnown(lm)
                if (best == null) {
                    MonitorState.locationStatus = "No fix yet (try near a window or outside)"
                    // One pending retry at most; the 1-min tick also calls locate()
                    if (!locateRetryPending) {
                        locateRetryPending = true
                        handler.postDelayed(locateRetry, 15_000)
                    }
                } else {
                    onLocation(best)
                }
            }
        } catch (_: SecurityException) {
            MonitorState.locationStatus = "Location permission missing"
        }
    }

    private fun lastKnown(lm: LocationManager): Location? =
        try {
            lm.allProviders.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        } catch (_: SecurityException) {
            null
        }

    private fun onLocation(loc: Location) {
        val moved = MonitorState.userLat.isNaN() ||
            haversineKm(MonitorState.userLat, MonitorState.userLon, loc.latitude, loc.longitude) > 1.0
        MonitorState.userLat = loc.latitude
        MonitorState.userLon = loc.longitude
        glm.userLon = loc.longitude
        MonitorState.locationStatus = null
        if (moved) {
            MonitorState.placeName = Places.nearestLabel(this, loc.latitude, loc.longitude)
            fetchWind()
        }
        recompute()
    }

    private fun fetchWind() {
        val lat = MonitorState.userLat
        val lon = MonitorState.userLon
        if (lat.isNaN()) return
        val url = "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f".format(Locale.US, lat, lon) +
            "&current=wind_speed_10m,wind_gusts_10m,wind_direction_10m&wind_speed_unit=kmh"
        if (backedOff("open-meteo")) return
        http.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (rateLimited("open-meteo", it)) return
                    val body = it.body?.string() ?: return
                    try {
                        val current = JSONObject(body).getJSONObject("current")
                        val speed = current.getDouble("wind_speed_10m")
                        val gusts = current.getDouble("wind_gusts_10m")
                        val dir = current.getDouble("wind_direction_10m")
                        MonitorState.windText = "%.0f km/h (%.0f mph) from %s (%.0f°)\ngusts %.0f km/h (%.0f mph)"
                            .format(
                                Locale.US, speed, speed * 0.621371, compass(dir), dir,
                                gusts, gusts * 0.621371
                            )
                        MonitorState.windFromDeg = dir
                        MonitorState.windMapLabel = "%.0f km/h from %s".format(Locale.US, speed, compass(dir))
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    private fun compass(deg: Double): String {
        val points = arrayOf(
            "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
            "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"
        )
        return points[(((deg % 360) + 360) % 360 / 22.5 + 0.5).toInt() % 16]
    }

    private fun fetchRadar() {
        if (backedOff("rainviewer")) return
        http.newCall(
            Request.Builder().url("https://api.rainviewer.com/public/weather-maps.json").build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (rateLimited("rainviewer", it)) return
                    val body = it.body?.string() ?: return
                    try {
                        val json = JSONObject(body)
                        val host = json.getString("host")
                        val past = json.getJSONObject("radar").getJSONArray("past")
                        val frame = past.getJSONObject(past.length() - 1)
                        MonitorState.radarTemplate =
                            host + frame.getString("path") + "/256/{z}/{x}/{y}/4/1_1.png"
                        MonitorState.radarTimeMillis = frame.getLong("time") * 1000L
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    // ---- Rate limiting ----

    private fun backedOff(api: String): Boolean =
        synchronized(backoffUntil) { System.currentTimeMillis() < (backoffUntil[api] ?: 0L) }

    /** On 429/503, honour Retry-After (default 10 min) before calling [api] again. */
    private fun rateLimited(api: String, response: Response): Boolean {
        if (response.code != 429 && response.code != 503) return !response.isSuccessful
        val retrySec = response.header("Retry-After")?.trim()?.toLongOrNull() ?: 600L
        synchronized(backoffUntil) {
            backoffUntil[api] = System.currentTimeMillis() + retrySec.coerceIn(60L, 3600L) * 1000L
        }
        return true
    }

    companion object {
        const val ACTION_REFRESH = "com.honeybadger.lightningwatch.REFRESH"
        const val ACTION_STOP = "com.honeybadger.lightningwatch.STOP"
        const val CHANNEL_STATUS = "monitor"
        const val CHANNEL_ALERTS = "alerts"
        const val NOTIF_ONGOING = 1
        const val NOTIF_ALERT = 2
        const val ALERT_KM = 30.0
        /** GOES GLM flash positions can be off by about this much. */
        const val POSITION_ERROR_KM = 8.0
        const val TRACK_KM = 300.0
        const val WINDOW_MS = 30 * 60_000L
        const val MIN_TREND_STRIKES = 8      // per 10-min bucket, else trend too noisy
        const val TREND_MIN_KMH = 8.0        // slower than this reads as stationary
        const val APPROACH_NOTIFY_KM = 150.0
        const val APPROACH_NOTIFY_KMH = 15.0
        const val APPROACH_COOLDOWN_MS = 20 * 60_000L

        fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * r * asin(sqrt(min(1.0, a)))
        }
    }
}
