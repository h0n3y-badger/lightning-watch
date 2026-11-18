package com.honeybadger.lightningwatch

import android.os.Handler
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Lightning flashes from NOAA's GOES Geostationary Lightning Mapper (GLM),
 * read straight from NOAA's public open-data buckets on AWS (no key, no
 * account, public-domain data; NOAA pays for the bandwidth).
 *
 * A new GLM-L2-LCFA file appears every 20 s per satellite. [GlmReader] pulls
 * only the flash lat/lon/quality arrays (~20 KB) out of each ~300 KB file
 * with range requests.
 *
 * Two modes, chosen by the caller via [active]:
 *  - quiet:  every 60 s, read the newest file only (samples 1/3 of the time;
 *            storms flash many times a minute, so one shows up quickly)
 *  - active: every 20 s, read every new file (full coverage while a storm
 *            is in range)
 *
 * GLM positions are good to roughly 8 km; see [MonitorService.POSITION_ERROR_KM].
 */
class GlmClient(
    private val mainHandler: Handler,
    /** Runs on the worker thread; only accepted flashes are posted to the main thread. */
    private val accept: (lat: Double, lon: Double) -> Boolean,
    private val onFlash: (lat: Double, lon: Double, timeMillis: Long) -> Unit,
    private val onStatus: (ok: Boolean, satellite: String, dataTimeMillis: Long) -> Unit,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "glm").apply { isDaemon = true }
    }
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var stopped = true

    /** Read every file (storm nearby) instead of sampling one a minute. */
    @Volatile var active = false

    /** Longitude used to pick GOES-East vs GOES-West; NaN until known. */
    @Volatile var userLon = Double.NaN

    /** Flashes seen in all files read (quality-checked, before distance filtering). */
    @Volatile var flashesSeenTotal = 0L
        private set
    @Volatile var bytesFetchedTotal = 0L
        private set

    private var lastKey: String? = null
    private var lastBucket: String? = null
    private var failures = 0

    fun start() {
        if (!stopped) return
        stopped = false
        schedule(0)
    }

    fun stop() {
        stopped = true
        pending?.cancel(false)
    }

    /** Ask for a poll soon (e.g. just switched to active mode). */
    fun pollSoon() {
        if (stopped) return
        pending?.cancel(false)
        schedule(500)
    }

    private fun schedule(delayMs: Long) {
        if (stopped) return
        pending = worker.schedule({ tick() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun tick() {
        if (stopped) return
        val lon = userLon
        if (lon.isNaN()) {
            schedule(5_000)
            return
        }
        // GOES-East (GOES-19, 75.2W) vs GOES-West (GOES-18, 137.0W); split
        // near the middle of their overlap.
        val (bucket, sat) = if (lon > -106.0) "noaa-goes19" to "GOES-19" else "noaa-goes18" to "GOES-18"
        if (bucket != lastBucket) {
            lastBucket = bucket
            lastKey = null
        }
        try {
            val keys = newKeys(bucket)
            val toRead = when {
                keys.isEmpty() -> emptyList()
                lastKey == null || !active -> listOf(keys.last())
                else -> keys.takeLast(6)  // catch up at most 2 min after a gap
            }
            var newest = 0L
            for (key in toRead) {
                readFile(bucket, key)
                lastKey = key
                newest = maxOf(newest, startTimeMillis(key))
            }
            if (keys.isNotEmpty()) lastKey = keys.last()
            failures = 0
            if (newest != 0L) {
                mainHandler.post { onStatus(true, sat, newest + 20_000) }
            }
            schedule(if (active) 20_000 else 60_000)
        } catch (e: Exception) {
            failures++
            mainHandler.post { onStatus(false, sat, 0L) }
            // 20 s, 40 s, 80 s ... capped at 5 min, +/-25% jitter
            val base = (20_000L shl (failures - 1).coerceIn(0, 4)).coerceAtMost(300_000L)
            schedule((base * (0.75 + Random.nextDouble() * 0.5)).toLong())
        }
    }

    /** Keys newer than [lastKey], oldest first, from the current (and previous) hour. */
    private fun newKeys(bucket: String): List<String> {
        val now = System.currentTimeMillis()
        val prefixes = listOf(hourPrefix(now - 3_600_000L), hourPrefix(now)).distinct()
        val out = ArrayList<String>()
        for (prefix in prefixes) {
            val last = lastKey
            // Only look at the previous hour if we're catching up from it.
            if (prefix != prefixes.last() && (last == null || !last.startsWith(prefix))) continue
            var url = "https://$bucket.s3.amazonaws.com/?list-type=2&prefix=$prefix"
            // Keys sort by start time, so a synthetic key from 2 min ago keeps
            // the first listing small instead of returning the whole hour.
            val after = when {
                last != null && last.startsWith(prefix) -> last
                last == null -> syntheticKey(prefix, bucket, now - 120_000L)
                else -> null
            }
            if (after != null) url += "&start-after=$after"
            val body = get(url, null)
            KEY_RE.findAll(String(body, Charsets.UTF_8)).forEach { out.add(it.groupValues[1]) }
        }
        return out.filter { it.endsWith(".nc") }.sorted()
    }

    private fun hourPrefix(millis: Long): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.timeInMillis = millis
        return "GLM-L2-LCFA/%04d/%03d/%02d/".format(
            java.util.Locale.US, c.get(Calendar.YEAR), c.get(Calendar.DAY_OF_YEAR), c.get(Calendar.HOUR_OF_DAY)
        )
    }

    /** "<prefix>OR_GLM-L2-LCFA_G19_sYYYYDDDHHMMSS0", or null if [millis] is in another hour. */
    private fun syntheticKey(prefix: String, bucket: String, millis: Long): String? {
        if (hourPrefix(millis) != prefix) return null
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.timeInMillis = millis
        val sid = if (bucket == "noaa-goes19") "G19" else "G18"
        return prefix + "OR_GLM-L2-LCFA_${sid}_s%04d%03d%02d%02d%02d0".format(
            java.util.Locale.US, c.get(Calendar.YEAR), c.get(Calendar.DAY_OF_YEAR),
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)
        )
    }

    private fun readFile(bucket: String, key: String) {
        val url = "https://$bucket.s3.amazonaws.com/$key"
        val source = GlmReader.CachingSource(RangeSource(url), 1024)
        val flashes = GlmReader(source).readFlashes()
        bytesFetchedTotal += source.bytesFetched
        // Flash times within the file are spread over its 20 s; the file
        // midpoint is plenty for a 30-minute window.
        val t = startTimeMillis(key) + 10_000L
        for (i in flashes.lat.indices) {
            if (flashes.quality[i].toInt() != 0) continue
            val lat = flashes.lat[i].toDouble()
            val lon = flashes.lon[i].toDouble()
            if (lat.isNaN() || lon.isNaN()) continue
            flashesSeenTotal++
            if (accept(lat, lon)) mainHandler.post { onFlash(lat, lon, t) }
        }
    }

    /** Start of coverage from the file name: ..._sYYYYDDDHHMMSSt_... */
    private fun startTimeMillis(key: String): Long {
        val m = START_RE.find(key) ?: return System.currentTimeMillis()
        val (y, doy, hh, mm, ss, tenth) = m.destructured
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(Calendar.YEAR, y.toInt())
        c.set(Calendar.DAY_OF_YEAR, doy.toInt())
        c.set(Calendar.HOUR_OF_DAY, hh.toInt())
        c.set(Calendar.MINUTE, mm.toInt())
        c.set(Calendar.SECOND, ss.toInt())
        return c.timeInMillis + tenth.toInt() * 100L
    }

    private fun get(url: String, range: String?): ByteArray {
        val b = Request.Builder().url(url)
        if (range != null) b.header("Range", range)
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.bytes() ?: throw IOException("empty body")
        }
    }

    /** HTTP range reads; [readMany] runs its requests concurrently. */
    private inner class RangeSource(private val url: String) : GlmReader.Source {
        override fun read(offset: Long, len: Int): ByteArray =
            get(url, "bytes=$offset-${offset + len - 1}")

        override fun readMany(offsets: LongArray, lens: IntArray): Array<ByteArray> {
            val out = arrayOfNulls<ByteArray>(offsets.size)
            val err = AtomicReference<IOException?>(null)
            val latch = CountDownLatch(offsets.size)
            for (i in offsets.indices) {
                val req = Request.Builder().url(url)
                    .header("Range", "bytes=${offsets[i]}-${offsets[i] + lens[i] - 1}")
                    .build()
                http.newCall(req).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        err.compareAndSet(null, e)
                        latch.countDown()
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            try {
                                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                                out[i] = it.body?.bytes() ?: throw IOException("empty body")
                            } catch (e: IOException) {
                                err.compareAndSet(null, e)
                            }
                        }
                        latch.countDown()
                    }
                })
            }
            if (!latch.await(30, TimeUnit.SECONDS)) throw IOException("range reads timed out")
            err.get()?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return out as Array<ByteArray>
        }
    }

    companion object {
        private val KEY_RE = Regex("<Key>([^<]+)</Key>")
        private val START_RE = Regex("_s(\\d{4})(\\d{3})(\\d{2})(\\d{2})(\\d{2})(\\d)_")
    }
}
