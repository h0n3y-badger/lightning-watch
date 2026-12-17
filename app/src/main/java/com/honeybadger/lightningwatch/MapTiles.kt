package com.honeybadger.lightningwatch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI

/** A square piece of the map: level z has 2^z tiles across the world. Packed into a Long to be cheap. */
object TileKey {
    fun of(z: Int, x: Int, y: Int): Long = (z.toLong() shl 48) or (x.toLong() shl 24) or y.toLong()
    fun z(k: Long) = (k ushr 48).toInt()
    fun x(k: Long) = ((k ushr 24) and 0xFFFFFF).toInt()
    fun y(k: Long) = (k and 0xFFFFFF).toInt()
}

/** [bitmap] is null when there is nothing to draw there. [stamp] tells old radar from new. */
class Tile(val bitmap: Bitmap?, val stamp: Long)

/**
 * Finished tiles, plus workers that make missing ones in the background so
 * touch never waits for them. Used from the main thread; [make] runs on the
 * workers and returns null when it failed.
 */
class TileStore(
    private val threads: Int, private val keep: Int,
    private val make: (Long) -> Tile?, private val onReady: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "map").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val tiles = object : LinkedHashMap<Long, Tile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Tile>) = size > keep
    }
    private val failedAt = HashMap<Long, Long>()
    private var generation = 0

    // Shared with the workers, guarded by lock.
    private val lock = Any()
    private val queue = LinkedHashSet<Long>()
    private val busy = HashSet<Long>()
    private var working = 0

    operator fun get(key: Long): Tile? = tiles[key]

    /** Replaces the to-do list: whatever is no longer on screen is never made. */
    fun want(keys: List<Long>) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            queue.clear()
            for (k in keys) if (k !in busy && now - (failedAt[k] ?: -RETRY_MS) >= RETRY_MS) queue += k
            while (working < minOf(threads, queue.size) && !pool.isShutdown) {
                working++
                pool.execute(::work)
            }
        }
    }

    private fun work() {
        while (true) {
            val (key, gen) = synchronized(lock) {
                val k = queue.firstOrNull()
                if (k == null) {
                    working--
                    return
                }
                queue -= k
                busy += k
                k to generation
            }
            val tile = try { make(key) } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            main.post {
                synchronized(lock) { busy -= key }
                if (gen == generation) {
                    if (tile != null) {
                        tiles[key] = tile
                        failedAt -= key
                    } else failedAt[key] = SystemClock.uptimeMillis()
                }
                onReady()
            }
        }
    }

    /** Forgets everything, including what is being made right now. */
    fun clear() {
        synchronized(lock) {
            generation++
            queue.clear()
        }
        tiles.clear()
        failedAt.clear()
    }

    fun close() {
        clear()
        pool.shutdownNow()
    }

    companion object {
        const val RETRY_MS = 20_000L
    }
}

/** Draws base map tiles from [MapData]. */
class BaseMap(private val ctx: Context, private val density: Float) {
    private val data by lazy { MapData(ctx.assets.open("map.bin").use { it.readBytes() }) }
    private val water = ctx.getColor(R.color.map_water)

    private class Style(val firstLevel: Int, val color: Int, val widthDp: Float)

    /** By layer number. Width 0 means filled. */
    private val styles = arrayOf(
        Style(0, ctx.getColor(R.color.map_land), 0f),
        Style(0, water, 0f),
        Style(0, ctx.getColor(R.color.map_coast), 0.8f),
        Style(5, ctx.getColor(R.color.map_river), 0.9f),
        Style(0, ctx.getColor(R.color.map_state), 1.1f),
        Style(7, ctx.getColor(R.color.map_county), 0.6f),
        Style(7, ctx.getColor(R.color.map_road_minor), 0.9f),
        Style(6, ctx.getColor(R.color.map_road_major), 1.4f),
    )

    fun tile(key: Long): Tile {
        val z = TileKey.z(key)
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(water)
        val units = MapData.UNITS.toDouble() / (1 shl z)      // map units per tile
        val scale = (SIZE / units).toFloat()
        val left = (TileKey.x(key) * units).toInt()
        val top = (TileKey.y(key) * units).toInt()
        val margin = (4 * density / scale).toInt() + 1        // so lines along the edge aren't cut thin
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path()
        for (s in data.sections) {
            val style = styles.getOrNull(s.layer) ?: continue
            if (z < s.firstLevel || z > s.lastLevel || z < style.firstLevel) continue
            path.rewind()
            path.fillType = Path.FillType.EVEN_ODD
            for (i in 0 until s.shapes) {
                val b = 4 * i
                if (s.box[b] > left + units + margin || s.box[b + 2] < left - margin ||
                    s.box[b + 1] > top + units + margin || s.box[b + 3] < top - margin
                ) continue
                if (style.widthDp == 0f) path.rewind()
                for (r in s.shapeStart[i] until s.shapeStart[i + 1]) {
                    for (p in s.ringStart[r] until s.ringStart[r + 1]) {
                        val x = (s.xy[2 * p] - left) * scale
                        val y = (s.xy[2 * p + 1] - top) * scale
                        if (p == s.ringStart[r]) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                }
                // Filled pieces overlap slightly, so each is painted by itself.
                if (style.widthDp == 0f) {
                    paint.style = Paint.Style.FILL
                    paint.color = style.color
                    canvas.drawPath(path, paint)
                }
            }
            if (style.widthDp > 0f) {
                paint.style = Paint.Style.STROKE
                paint.color = style.color
                paint.strokeWidth = style.widthDp * density * if (z <= 4) 0.55f else if (z <= 5) 0.75f else 1f
                canvas.drawPath(path, paint)
            }
        }
        return Tile(bitmap, 0)
    }

    companion object {
        const val SIZE = 512
    }
}

/**
 * Rain radar: the weather service's own MRMS mosaics, public and keyless.
 * Only what is on screen is fetched, and only while the app is open.
 */
class Radar {
    private val http by lazy {
        OkHttpClient.Builder()
            .callTimeout(20, TimeUnit.SECONDS)
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = THREADS })
            .connectionPool(ConnectionPool(THREADS, 30, TimeUnit.SECONDS))
            .build()
    }

    @Volatile var region = "conus"

    fun tile(key: Long): Tile? {
        val stamp = stamp()
        http.newCall(Request.Builder().url(url(region, key, stamp)).build()).execute().use { r ->
            if (!r.isSuccessful || r.body?.contentType()?.type != "image") return null
            val png = r.body!!.bytes()
            val b = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
            return Tile(b.takeUnless(::isBlank), stamp)
        }
    }

    private fun isBlank(b: Bitmap): Boolean {
        val row = IntArray(b.width)
        for (y in 0 until b.height) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            if (row.any { it ushr 24 != 0 }) return false
        }
        return true
    }

    fun sleep() = http.connectionPool.evictAll()

    companion object {
        const val THREADS = 4

        /** The radar sees about 1 km, so tiles beyond this level would only be bigger, not sharper. */
        const val MAX_LEVEL = 7

        /** New images every few minutes. */
        fun stamp() = System.currentTimeMillis() / 300_000

        fun regionFor(lat: Double, lon: Double) = when {
            lon > 130 -> "guam"
            lon < -150 && lat < 30 -> "hawaii"
            lat > 50 && lon < -129 -> "alaska"
            lat < 21 && lon > -72 -> "carib"
            else -> "conus"
        }

        fun url(region: String, key: Long, stamp: Long): String {
            val half = PI * 6_378_137
            val size = 2 * half / (1 shl TileKey.z(key))
            val west = -half + TileKey.x(key) * size
            val north = half - TileKey.y(key) * size
            val box = "%.3f,%.3f,%.3f,%.3f".format(Locale.US, west, north - size, west + size, north)
            return "https://opengeo.ncep.noaa.gov/geoserver/$region/${region}_bref_qcd/ows" +
                "?service=WMS&version=1.1.1&request=GetMap&layers=${region}_bref_qcd&styles=&format=image/png" +
                "&transparent=true&srs=EPSG:3857&width=512&height=512&bbox=$box&t=$stamp"
        }
    }
}
