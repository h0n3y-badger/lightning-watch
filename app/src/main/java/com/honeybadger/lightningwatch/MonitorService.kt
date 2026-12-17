package com.honeybadger.lightningwatch

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.net.ConnectivityManager
import android.net.Network
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import okhttp3.OkHttpClient
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches for lightning in the background.
 *
 * Built to sleep: an alarm wakes the phone, [check] does everything in one
 * short burst (position, satellite data, forecast, alerts), then the next
 * alarm is set and the phone sleeps again. [Schedule] decides the gap, from
 * one minute with lightning close by to ten when the weather service sees no
 * chance of thunder. There are no timers in between, because a timer either
 * keeps the phone awake or silently stops when it sleeps.
 */
class MonitorService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "monitor") }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
    private val glm = GlmClient(http)
    private val nws = Nws(http)
    private val alerts = AlertLogic()
    private val queued = AtomicBoolean()
    private lateinit var watch: StormWatch
    private lateinit var nm: NotificationManager
    private lateinit var wakeLock: PowerManager.WakeLock
    private var ongoingText = ""
    private var positionAt = NEVER
    private var positionTriedAt = NEVER
    private var outlookAt = NEVER
    private var outlookTriedAt = NEVER
    @Volatile private var stopped = false

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Back online after a failed check: don't wait for the next alarm.
            if (!MonitorState.online) requestCheck()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        createChannels(nm)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LightningWatch:check")
            .apply { setReferenceCounted(false) }
        watch = StormWatch(try { StormModel(assets.open("storm.bin")) } catch (_: Exception) { null })
        Prefs.lastPosition(this)?.let { (lat, lon) -> setPosition(lat, lon) }
        MonitorState.running = true
        instance = this
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.setMonitoring(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        requestCheck()
        return START_STICKY
    }

    /**
     * With the app on screen we may use live location. Restarted from the
     * background (reboot, memory pressure) Android forbids that, so keep
     * watching the last known place instead of not watching at all.
     */
    private fun goForeground(): Boolean {
        val n = buildOngoing(ongoingText.ifEmpty { "Starting…" })
        if (hasLocationPermission(this)) {
            try {
                startForeground(NOTIF_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                return true
            } catch (_: Exception) {
            }
        }
        return try {
            startForeground(NOTIF_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onDestroy() {
        stopped = true
        instance = null
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        getSystemService(AlarmManager::class.java).cancel(alarmIntent(this))
        worker.shutdownNow()
        if (wakeLock.isHeld) wakeLock.release()
        MonitorState.running = false
        MonitorState.checking = false
        MonitorState.assessment = null
        MonitorState.flashes = emptyList()
        MonitorState.onChange?.invoke()
        super.onDestroy()
    }

    // ---- The check ----

    /** Queue a check unless one is already waiting. Safe from any thread. */
    fun requestCheck() {
        if (stopped || !queued.compareAndSet(false, true)) return
        wakeLock.acquire(90_000L)
        try {
            worker.execute {
                queued.set(false)
                try {
                    check()
                } finally {
                    if (!queued.get() && wakeLock.isHeld) wakeLock.release()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            wakeLock.release()
        }
    }

    private fun check() {
        MonitorState.checking = true
        publish()
        val appOpen = MonitorState.onChange != null
        val began = SystemClock.elapsedRealtime()
        // Set the next alarm first: whatever goes wrong below, we wake up again.
        schedule(5 * 60_000L)
        var next = if (appOpen) 15_000L else 60_000L
        try {
            updatePosition(appOpen)
            val lat = MonitorState.lat
            val lon = MonitorState.lon
            if (!lat.isNaN()) {
                // Warn first; the wind can wait.
                readLightning(lat, lon)
                val a = MonitorState.assessment
                if (a != null) announce(a)
                publish()
                updateOutlook(lat, lon)
                next = Schedule.intervalMillis(urgency(a), MonitorState.outlook?.thunderSoon, appOpen)
            }
            if (MonitorState.online) UpdateChecker.maybeCheck(this, http)
        } catch (_: InterruptedException) {
            return
        } catch (e: Exception) {
            android.util.Log.w("LightningWatch", "check failed", e)
        } finally {
            glm.sleep()
            http.connectionPool.evictAll()
            MonitorState.checking = false
        }
        if (stopped) return
        MonitorState.checks++
        MonitorState.bytesFetched = glm.bytesFetched.get()
        updateOngoing()
        schedule(next)
        android.util.Log.i(
            "LightningWatch",
            "check ${MonitorState.checks}: ${MonitorState.assessment?.level}, ${watch.readStarts.size} files held, " +
                "${MonitorState.bytesFetched / 1024} KB total, took ${SystemClock.elapsedRealtime() - began} ms, next in ${next / 1000} s"
        )
        publish()
    }

    /** Distance that drives the schedule; zero in danger so checks stay frequent until it is over. */
    private fun urgency(a: Assessment?): Double? = if (a?.level == Level.DANGER) 0.0 else a?.nearestKm

    private fun readLightning(lat: Double, lon: Double) {
        fun needFull(): Boolean = (urgency(MonitorState.assessment) ?: 1e9) <= Schedule.FULL_READ_KM

        fun pass(full: Boolean) {
            val now = System.currentTimeMillis()
            for (f in glm.update(lon, watch.readStarts, full, now)) {
                val near = ArrayList<Flash>()
                for (i in f.lat.indices) {
                    val la = f.lat[i].toDouble()
                    val lo = f.lon[i].toDouble()
                    if (Geo.distanceKm(lat, lon, la, lo) <= StormWatch.TRACK_KM) {
                        // Flashes are spread over the file's 20 s; the middle is close enough.
                        near.add(Flash(la, lo, f.startMillis + StormWatch.FILE_MS / 2))
                    }
                }
                watch.add(f.startMillis, near)
            }
        }

        try {
            val wasFull = needFull()
            pass(wasFull)
            MonitorState.online = true
            assess(lat, lon)
            // Sampling just found something close: say so, then read the whole half hour.
            if (!wasFull && needFull()) {
                MonitorState.assessment?.takeIf { it.level == Level.DANGER }?.let { announce(it) }
                publish()
                pass(true)
                assess(lat, lon)
            }
        } catch (_: java.io.IOException) {
            MonitorState.online = false
            assess(lat, lon)
        }
    }

    private fun assess(lat: Double, lon: Double) {
        MonitorState.assessment = watch.assess(lat, lon, System.currentTimeMillis())
        MonitorState.flashes = watch.flashes
    }

    private fun updateOutlook(lat: Double, lon: Double) {
        val now = SystemClock.elapsedRealtime()
        // NWS updates its forecast about hourly; after a failure wait a bit before asking again.
        if (now - outlookAt < 60 * 60_000L || now - outlookTriedAt < 10 * 60_000L) return
        outlookTriedAt = now
        try {
            MonitorState.outlook = nws.fetch(lat, lon, System.currentTimeMillis())
            outlookAt = now
        } catch (_: Exception) {
            // Stale forecasts must not slow the checks down: unknown means "possible".
            if (now - outlookAt > 3 * 60 * 60_000L) MonitorState.outlook = null
        }
    }

    private fun publish() {
        main.post { MonitorState.onChange?.invoke() }
    }

    private fun schedule(delayMs: Long) {
        if (stopped) return
        MonitorState.nextCheckMillis = System.currentTimeMillis() + delayMs
        val am = getSystemService(AlarmManager::class.java)
        val at = SystemClock.elapsedRealtime() + delayMs
        if (am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarmIntent(this))
        } else {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarmIntent(this))
        }
    }

    // ---- Position ----

    private fun setPosition(lat: Double, lon: Double) {
        val old = MonitorState.lat
        if (!old.isNaN() && Geo.distanceKm(old, MonitorState.lon, lat, lon) > 50) {
            // Stored flashes were filtered around the old place.
            watch.clear()
            outlookAt = NEVER
            outlookTriedAt = NEVER
        }
        MonitorState.lat = lat
        MonitorState.lon = lon
        MonitorState.placeName = Places.nearestLabel(this, lat, lon)
    }

    /**
     * Cheapest position that is good enough. Lightning itself is only known
     * to 8 km, so this reuses what other apps already asked for, then asks
     * for a low-power fix, and turns GPS on only when nothing else answers.
     */
    private fun updatePosition(appOpen: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val maxAge = Schedule.locationMaxAgeMillis(urgency(MonitorState.assessment), appOpen)
        if (now - positionAt < maxAge) return
        // No fix last time (deep indoors, say): don't burn GPS time on every check.
        val first = MonitorState.lat.isNaN()
        val retry = if (!appOpen) 10 * 60_000L else if (first) 0L else 60_000L
        if (now - positionTriedAt < retry) return
        positionTriedAt = now
        if (!hasLocationPermission(this)) {
            MonitorState.locationProblem = "Location permission is off"
            return
        }
        val lm = getSystemService(LocationManager::class.java)
        if (!lm.isLocationEnabled) {
            MonitorState.locationProblem = "Location is turned off on this phone"
            return
        }
        fun age(l: Location) = now - l.elapsedRealtimeNanos / 1_000_000L
        try {
            val known = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }
                .filter { age(it) < maxAge && (!it.hasAccuracy() || it.accuracy < 5_000f) }
                .minByOrNull { age(it) }
            // Someone looking at the screen while we have no current position gets the fastest, most capable fix.
            val old = now - positionAt > 30 * 60_000L
            val hurry = first || appOpen && old
            val fix = known ?: freshFix(lm, lowPower = !hurry)
                ?: if (!hurry && old) freshFix(lm, lowPower = false) else null
            if (fix != null) {
                setPosition(fix.latitude, fix.longitude)
                Prefs.savePosition(this, fix.latitude, fix.longitude)
                positionAt = now - age(fix).coerceAtLeast(0L)
                MonitorState.locationProblem = null
            } else if (now - positionAt > 60 * 60_000L) {
                MonitorState.locationProblem =
                    if (MonitorState.lat.isNaN()) "Can't find your location yet. Try near a window or outside."
                    else "Using your last known location. Open the app to update it."
            }
        } catch (_: SecurityException) {
            MonitorState.locationProblem = "Location permission is off"
        }
    }

    /** One position, waiting at most 20 s on the worker thread. The caller handles a missing permission. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun freshFix(lm: LocationManager, lowPower: Boolean): Location? {
        val enabled = lm.getProviders(true)
        val result = arrayOfNulls<Location>(1)
        val latch = CountDownLatch(1)
        val cancel = CancellationSignal()
        val done: (Location?) -> Unit = { result[0] = it; latch.countDown() }
        if (LocationManager.FUSED_PROVIDER in enabled) {
            val quality = if (lowPower) LocationRequest.QUALITY_LOW_POWER else LocationRequest.QUALITY_HIGH_ACCURACY
            val req = LocationRequest.Builder(0L).setQuality(quality).setDurationMillis(20_000L).build()
            lm.getCurrentLocation(LocationManager.FUSED_PROVIDER, req, cancel, mainExecutor, done)
        } else {
            val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .filter { it in enabled }.let { if (lowPower) it.firstOrNull() else it.lastOrNull() } ?: return null
            lm.getCurrentLocation(provider, cancel, mainExecutor, done)
        }
        if (!latch.await(20, TimeUnit.SECONDS)) cancel.cancel()
        return result[0]
    }

    // ---- Notifications ----

    private fun announce(a: Assessment) {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val muted = !Prefs.alertsEnabled(this) || Prefs.inQuietHours(this, hour)
        val range = if (Prefs.rangeEnabled(this)) Prefs.rangeKm(this).toDouble() else null
        val now = System.currentTimeMillis()
        val kind = alerts.next(a, now, muted, Prefs.cooldownMin(this) * 60_000L, range) ?: return
        val (title, text) = Wording.alert(kind, a, Units.forLocale())
        val urgent = kind == AlertLogic.Kind.DANGER
        val n = Notification.Builder(this, if (urgent) CHANNEL_DANGER else CHANNEL_HEADS_UP)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(if (urgent) Notification.CATEGORY_ALARM else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp(this))
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ALERT, n)
    }

    private fun buildOngoing(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Watching for lightning")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(this))
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Turn off", stop).build()
            )
            .build()
    }

    private fun updateOngoing() {
        val text = Wording.ongoing(MonitorState.assessment, MonitorState.locationProblem, Units.forLocale())
        if (text == ongoingText) return
        ongoingText = text
        nm.notify(NOTIF_ONGOING, buildOngoing(text))
    }

    companion object {
        const val ACTION_STOP = "com.honeybadger.lightningwatch.STOP"
        private const val CHANNEL_STATUS = "monitor"
        private const val CHANNEL_DANGER = "danger"
        private const val CHANNEL_HEADS_UP = "heads_up"
        private const val NOTIF_ONGOING = 1
        private const val NOTIF_ALERT = 2
        private const val NOTIF_RESUME = 4
        private const val NEVER = Long.MIN_VALUE / 2

        /** The running service, if any; same process only. */
        @Volatile private var instance: MonitorService? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, MonitorService::class.java))
        }

        /** Check right away, e.g. because the app was opened. */
        fun checkNow() {
            instance?.requestCheck()
        }

        fun hasLocationPermission(ctx: Context): Boolean =
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        private fun alarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, WakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )

        private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )

        private fun createChannels(nm: NotificationManager) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_DANGER, "Danger: lightning close by", NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 600, 200, 600, 200, 600)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_HEADS_UP, "Storm on the way, all clear", NotificationManager.IMPORTANCE_HIGH)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_STATUS, "Running in the background", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
            nm.deleteNotificationChannel("alerts") // used before 3.0
        }

        /** Called from the background; if Android refuses, tell the user instead of failing silently. */
        fun resume(ctx: Context) {
            if (!Prefs.monitoring(ctx) || !Prefs.welcomed(ctx)) return
            try {
                start(ctx)
            } catch (_: Exception) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                createChannels(nm)
                nm.notify(
                    NOTIF_RESUME,
                    Notification.Builder(ctx, CHANNEL_HEADS_UP)
                        .setSmallIcon(R.drawable.ic_notif)
                        .setContentTitle("Not watching for lightning")
                        .setContentText("Tap to start watching again.")
                        .setContentIntent(openApp(ctx))
                        .setAutoCancel(true)
                        .build()
                )
            }
        }
    }

    /** Alarm target. The system keeps the phone awake until this returns, by which time we hold the wake lock. */
    class WakeReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            instance?.requestCheck() ?: resume(ctx)
        }
    }

    /** Pick up again after a reboot or an app update. */
    class BootReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                resume(ctx)
            }
        }
    }
}
