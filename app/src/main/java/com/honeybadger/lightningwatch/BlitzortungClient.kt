package com.honeybadger.lightningwatch

import android.os.Handler
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Live strike feed from the Blitzortung.org community lightning-detection
 * network (the data behind lightningmaps.org). Frames are LZW-compressed
 * JSON: {"time": <ns since epoch>, "lat": .., "lon": ..}. Free for
 * non-commercial personal use with attribution.
 *
 * Reconnects use exponential backoff with jitter: a fixed fast retry loop
 * while the network is down (or a server is refusing us) is exactly what
 * gets an IP blocked by Blitzortung.
 */
class BlitzortungClient(
    private val mainHandler: Handler,
    /** Runs on the socket thread for every strike; only strikes it accepts are posted to the main thread. */
    private val accept: (latitude: Double, longitude: Double) -> Boolean,
    private val onStrike: (latitude: Double, longitude: Double, timeMillis: Long) -> Unit,
    private val onStatus: (connected: Boolean, host: String) -> Unit,
) {
    private val hosts = listOf(
        "wss://ws1.blitzortung.org/",
        "wss://ws3.blitzortung.org/",
        "wss://ws7.blitzortung.org/",
        "wss://ws8.blitzortung.org/",
    )
    private var hostIndex = Random.nextInt(hosts.size)
    private var webSocket: WebSocket? = null
    @Volatile private var stopped = false

    /** Consecutive failed attempts; reset once a connection delivers data. */
    @Volatile private var failures = 0
    private var reconnectPending = false
    private val reconnectRunnable = Runnable {
        reconnectPending = false
        connect()
    }

    @Volatile
    var lastMessageAtMillis = 0L
        private set
    @Volatile
    private var connectedAtMillis = 0L

    /** Every strike received worldwide (written only by the socket thread). */
    @Volatile
    var strikesSeenTotal = 0L
        private set

    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    fun start() {
        stopped = false
        connect()
    }

    fun stop() {
        stopped = true
        mainHandler.removeCallbacks(reconnectRunnable)
        reconnectPending = false
        webSocket?.cancel()
        webSocket = null
    }

    /** Call periodically on the main thread; reconnects if the feed has gone quiet. */
    fun watchdog() {
        if (stopped) return
        val now = System.currentTimeMillis()
        // The network detects strikes worldwide continuously, so a silent
        // minute means a dead connection, not a quiet planet. Also covers a
        // socket that opened but never delivered anything.
        val last = maxOf(lastMessageAtMillis, connectedAtMillis)
        if (webSocket != null && last != 0L && now - last > 60_000) {
            lastMessageAtMillis = 0L
            connectedAtMillis = 0L
            webSocket?.cancel()  // -> onFailure -> scheduleReconnect
        }
    }

    private fun connect() {
        if (stopped) return
        val host = hosts[hostIndex % hosts.size]
        hostIndex++
        val request = Request.Builder().url(host).build()
        connectedAtMillis = 0L
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                connectedAtMillis = System.currentTimeMillis()
                ws.send("{\"a\":111}")
                mainHandler.post { onStatus(true, host) }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                lastMessageAtMillis = System.currentTimeMillis()
                failures = 0
                // Frames are always LZW-coded; plain ASCII JSON decodes to itself.
                val json = try {
                    JSONObject(lzwDecode(text))
                } catch (_: Exception) {
                    return
                }
                val lat = json.optDouble("lat")
                val lon = json.optDouble("lon")
                if (lat.isNaN() || lon.isNaN()) return
                strikesSeenTotal++
                if (!accept(lat, lon)) return
                val timeMs = json.optLong("time", 0L) / 1_000_000L
                mainHandler.post { onStrike(lat, lon, timeMs) }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect(ws)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                scheduleReconnect(ws)
            }
        })
    }

    private fun scheduleReconnect(ws: WebSocket) {
        if (stopped) return
        failures++
        val n = failures
        mainHandler.post {
            // Ignore callbacks from a socket we've already replaced.
            if (stopped || ws !== webSocket || reconnectPending) return@post
            onStatus(false, "")
            // 3 s, 6 s, 12 s ... capped at 5 min, +/-25% jitter.
            val base = (3_000L shl (n - 1).coerceIn(0, 7)).coerceAtMost(300_000L)
            val delay = (base * (0.75 + Random.nextDouble() * 0.5)).toLong()
            reconnectPending = true
            mainHandler.postDelayed(reconnectRunnable, delay)
        }
    }

    companion object {
        /** LZW variant used by the Blitzortung websocket frames. */
        fun lzwDecode(input: String): String {
            if (input.isEmpty()) return input
            val dict = HashMap<Int, String>()
            var currChar = input[0]
            var oldPhrase = currChar.toString()
            val out = StringBuilder(input.length * 3)
            out.append(currChar)
            var code = 256
            for (i in 1 until input.length) {
                val currCode = input[i].code
                val phrase = if (currCode < 256) {
                    input[i].toString()
                } else {
                    dict[currCode] ?: (oldPhrase + currChar)
                }
                out.append(phrase)
                currChar = phrase[0]
                dict[code] = oldPhrase + currChar
                code++
                oldPhrase = phrase
            }
            return out.toString()
        }
    }
}
