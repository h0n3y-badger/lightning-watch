package com.honeybadger.lightningwatch

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightning flashes from NOAA's GOES Geostationary Lightning Mapper (GLM),
 * read straight from NOAA's public open-data buckets (no key, no account,
 * no restriction on use, alerts included).
 *
 * A new file appears every 20 s. [GlmReader] pulls only the flash positions
 * (~17 KB) out of each ~250 KB file. This class does nothing on its own: the
 * service calls [update] when it wakes up, everything is fetched in one
 * short parallel burst, and the radio can go back to sleep.
 */
class GlmClient(base: OkHttpClient) {

    class FlashFile(val startMillis: Long, val lat: FloatArray, val lon: FloatArray)

    /**
     * Few connections, all reused within a check. Each new one costs a TLS
     * handshake of several KB, more than the data it would fetch. (OkHttp's
     * default pool keeps only five and would reopen the rest over and over.)
     */
    private val http = base.newBuilder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = CONNECTIONS; maxRequestsPerHost = CONNECTIONS })
        .connectionPool(okhttp3.ConnectionPool(CONNECTIONS, 30, TimeUnit.SECONDS))
        .build()
    private val layout = GlmReader.Layout()
    private var lastBucket = ""
    val bytesFetched = AtomicLong()

    /** Close the connections now, while the radio is on anyway, instead of minutes later. */
    fun sleep() = http.connectionPool.evictAll()

    /**
     * Reads what [Schedule.pick] selects. Files that fail are left out, so
     * the next call tries them again; throws only if nothing could be read.
     */
    fun update(lon: Double, read: Set<Long>, full: Boolean, now: Long): List<FlashFile> {
        val bucket = bucketFor(lon)
        if (bucket != lastBucket) {
            layout.forget()
            lastBucket = bucket
        }
        val windowStart = now - StormWatch.WINDOW_MS - StormWatch.FILE_MS
        val from = if (full) Schedule.firstGap(read, windowStart) else maxOf(windowStart, read.maxOrNull() ?: 0L)
        val keys = list(bucket, from, now)
        val chosen = Schedule.pick(keys.keys.toList(), read, full, now)
        if (chosen.isEmpty()) return emptyList()

        val out = ArrayList<FlashFile>()
        var error: IOException? = null
        fun attempt(block: () -> FlashFile) {
            try { out.add(block()) } catch (e: IOException) { error = e }
        }
        // The first two teach the reader the file layout; the rest go in parallel.
        val first = if (layout.known()) 0 else minOf(2, chosen.size)
        for (t in chosen.take(first)) attempt { readFile(bucket, keys.getValue(t), t) }
        val rest = chosen.drop(first)
        if (rest.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(minOf(6, rest.size))
            try {
                val jobs = rest.map { t -> pool.submit(Callable { readFile(bucket, keys.getValue(t), t) }) }
                for (j in jobs) attempt {
                    try {
                        j.get()
                    } catch (e: ExecutionException) {
                        throw e.cause as? IOException ?: IOException(e.cause)
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
        if (out.isEmpty()) throw error ?: IOException("no data")
        return out
    }

    /** Start time -> key for every file that started after [from]. */
    private fun list(bucket: String, from: Long, now: Long): Map<Long, String> {
        val out = HashMap<Long, String>()
        for (prefix in setOf(hourPrefix(from), hourPrefix(now))) {
            var url = "https://$bucket.s3.amazonaws.com/?list-type=2&prefix=$prefix"
            // Keys sort by time, so start the listing where we left off.
            if (prefix == hourPrefix(from)) url += "&start-after=" + keyAt(bucket, from + 1_000)
            for (m in KEY_RE.findAll(String(get(url), Charsets.UTF_8))) {
                val key = m.groupValues[1]
                startMillis(key)?.let { out[it] = key }
            }
        }
        return out
    }

    private fun readFile(bucket: String, key: String, start: Long): FlashFile {
        val url = "https://$bucket.s3.amazonaws.com/$key"
        val flashes = try {
            parse(url, true)
        } catch (_: IOException) {
            layout.forget()
            parse(url, false)
        }
        val good = flashes.lat.indices.filter {
            flashes.quality[it].toInt() == 0 && !flashes.lat[it].isNaN() && !flashes.lon[it].isNaN()
        }
        return FlashFile(
            start,
            FloatArray(good.size) { flashes.lat[good[it]] },
            FloatArray(good.size) { flashes.lon[good[it]] },
        )
    }

    private fun parse(url: String, warm: Boolean): GlmReader.Flashes {
        val source = GlmReader.CachingSource(RangeSource(url), 1024, layout)
        try {
            if (warm) source.warmUp()
            return GlmReader(source).readFlashes().also { source.learn() }
        } catch (e: RuntimeException) {
            // Truncated or corrupt data shows up as buffer errors in the parser.
            throw IOException("unreadable GOES file", e)
        } finally {
            bytesFetched.addAndGet(source.bytesFetched)
        }
    }

    private fun get(url: String): ByteArray {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val b = r.body?.bytes() ?: throw IOException("empty body")
            bytesFetched.addAndGet(b.size.toLong())
            return b
        }
    }

    /** HTTP range reads; [readMany] runs its requests concurrently. */
    private inner class RangeSource(private val url: String) : GlmReader.Source {
        private fun request(offset: Long, len: Int) = http.newCall(
            Request.Builder().url(url).header("Range", "bytes=$offset-${offset + len - 1}").build()
        )

        private fun body(r: Response): ByteArray {
            // 206 only: a 200 would mean the whole file came back from offset 0.
            if (r.code != 206) throw IOException("HTTP ${r.code}")
            return r.body?.bytes() ?: throw IOException("empty body")
        }

        override fun read(offset: Long, len: Int): ByteArray = request(offset, len).execute().use { body(it) }

        override fun readMany(offsets: LongArray, lens: IntArray): Array<ByteArray> {
            val out = arrayOfNulls<ByteArray>(offsets.size)
            val err = AtomicReference<IOException?>(null)
            val latch = CountDownLatch(offsets.size)
            for (i in offsets.indices) {
                request(offsets[i], lens[i]).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        err.compareAndSet(null, e)
                        latch.countDown()
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            out[i] = response.use { body(it) }
                        } catch (e: IOException) {
                            err.compareAndSet(null, e)
                        }
                        latch.countDown()
                    }
                })
            }
            if (!latch.await(30, TimeUnit.SECONDS)) throw IOException("range reads timed out")
            err.get()?.let { throw it }
            return Array(out.size) { out[it]!! }
        }
    }

    companion object {
        private const val CONNECTIONS = 8
        private val KEY_RE = Regex("<Key>([^<]+\\.nc)</Key>")
        private val START_RE = Regex("_s(\\d{4})(\\d{3})(\\d{2})(\\d{2})(\\d{2})(\\d)_")

        /** GOES-East (75.2 W) or GOES-West (137.0 W), split near the middle of their overlap. */
        fun bucketFor(lon: Double) = if (lon > -106.0) "noaa-goes19" else "noaa-goes18"

        fun satelliteFor(lon: Double) = if (lon > -106.0) "GOES-19" else "GOES-18"

        private fun utc(millis: Long): OffsetDateTime = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC)

        fun hourPrefix(millis: Long): String = utc(millis).let {
            "GLM-L2-LCFA/%04d/%03d/%02d/".format(Locale.US, it.year, it.dayOfYear, it.hour)
        }

        fun keyAt(bucket: String, millis: Long): String = hourPrefix(millis) + utc(millis).let {
            "OR_GLM-L2-LCFA_G%s_s%04d%03d%02d%02d%02d0".format(
                Locale.US, bucket.takeLast(2), it.year, it.dayOfYear, it.hour, it.minute, it.second
            )
        }

        /** Start of coverage from the file name: ..._sYYYYDDDHHMMSSt_... */
        fun startMillis(key: String): Long? {
            val (y, doy, hh, mm, ss, tenth) = (START_RE.find(key) ?: return null).destructured
            return OffsetDateTime.of(y.toInt(), 1, 1, hh.toInt(), mm.toInt(), ss.toInt(), 0, ZoneOffset.UTC)
                .plusDays(doy.toLong() - 1).toInstant().toEpochMilli() + tenth.toInt() * 100L
        }
    }
}
