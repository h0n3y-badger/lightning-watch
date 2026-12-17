package com.honeybadger.lightningwatch

import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln

/**
 * Small on-device storm forecast: a 37k-parameter convolutional network
 * trained on NOAA's public GOES lightning archive (tools/model/train.py).
 *
 * It looks at the last 30 minutes of flashes on a map centred on the user
 * (48 x 48 cells of 8 km, six 5-minute frames) and gives the chance of a
 * flash within [REACH_KM] for each quarter of the next hour and for the
 * whole hour. Runs on the phone in milliseconds; nothing is sent anywhere.
 */
class StormModel(weights: InputStream) {

    /** [quarters]: chance in 0-15, 15-30, 30-45, 45-60 min. [hour]: any time in the hour. */
    class Forecast(val quarters: FloatArray, val hour: Float) {
        /** Start minute of the first quarter that carries real weight in the forecast. */
        fun likelyFromMin(): Int {
            val max = quarters.maxOrNull() ?: return 0
            return 15 * quarters.indexOfFirst { it >= 0.6f * max }.coerceAtLeast(0)
        }
    }

    private class Layer(val w: FloatArray, val b: FloatArray)

    private val layers: List<Layer>

    init {
        DataInputStream(weights.buffered(1 shl 16)).use { d ->
            val magic = ByteArray(4).also { d.readFully(it) }
            require(String(magic, Charsets.US_ASCII) == "LWM1") { "not a storm model" }
            fun arr() = FloatArray(d.readInt()) { d.readFloat() }
            layers = List(5) { Layer(arr(), arr()) }
        }
    }

    /** Null when no flash is on the model's map (the forecast would be meaningless). */
    fun forecast(lat: Double, lon: Double, nowMillis: Long, flashes: Iterable<Flash>): Forecast? {
        val grid = IntArray(FRAMES * CELLS * CELLS)
        val kx = 111.32 * cos(Math.toRadians(lat))
        var any = false
        for (f in flashes) {
            val age = nowMillis - f.timeMillis
            if (age < 0 || age > WINDOW_MS) continue
            val dx = (f.lon - lon) * kx
            val dy = (f.lat - lat) * 110.57
            if (abs(dx) >= HALF || abs(dy) >= HALF) continue
            val frame = (age / FRAME_MS).toInt().coerceAtMost(FRAMES - 1)
            val cx = floor((dx + HALF) / CELL_KM).toInt()
            val cy = floor((dy + HALF) / CELL_KM).toInt()
            grid[(frame * CELLS + cy) * CELLS + cx]++
            any = true
        }
        return if (any) run(grid) else null
    }

    /** [grid] holds flash counts as frame, row (south to north), column (west to east). */
    fun run(grid: IntArray): Forecast {
        var x = FloatArray(grid.size) { ln(1f + grid[it].coerceAtMost(255)) }
        x = conv(x, FRAMES, 48, layers[0])
        x = conv(x, 16, 24, layers[1])
        x = conv(x, 24, 12, layers[2])
        x = dense(x, layers[3])
        for (i in x.indices) if (x[i] < 0f) x[i] = 0f
        x = dense(x, layers[4])
        for (i in x.indices) x[i] = 1f / (1f + exp(-x[i]))
        return Forecast(x.copyOf(4), x[4])
    }

    /** 3x3 convolution, stride 2, padding 1, then ReLU. */
    private fun conv(x: FloatArray, inCh: Int, size: Int, l: Layer): FloatArray {
        val outCh = l.b.size
        val half = size / 2
        val out = FloatArray(outCh * half * half)
        for (o in 0 until outCh) for (r in 0 until half) for (c in 0 until half) {
            var sum = l.b[o]
            for (i in 0 until inCh) {
                val wBase = (o * inCh + i) * 9
                val xBase = i * size * size
                for (kr in 0..2) {
                    val rr = r * 2 + kr - 1
                    if (rr < 0 || rr >= size) continue
                    for (kc in 0..2) {
                        val cc = c * 2 + kc - 1
                        if (cc < 0 || cc >= size) continue
                        sum += l.w[wBase + kr * 3 + kc] * x[xBase + rr * size + cc]
                    }
                }
            }
            out[(o * half + r) * half + c] = if (sum > 0f) sum else 0f
        }
        return out
    }

    private fun dense(x: FloatArray, l: Layer): FloatArray = FloatArray(l.b.size) { o ->
        var sum = l.b[o]
        val base = o * x.size
        for (i in x.indices) sum += l.w[base + i] * x[i]
        sum
    }

    companion object {
        const val REACH_KM = 30.0
        const val CELLS = 48
        const val FRAMES = 6
        private const val CELL_KM = 8.0
        private const val HALF = CELLS * CELL_KM / 2
        private const val FRAME_MS = 300_000L
        private const val WINDOW_MS = 30 * 60_000L
    }
}
