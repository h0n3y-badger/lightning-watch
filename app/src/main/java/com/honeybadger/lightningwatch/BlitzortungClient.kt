package com.honeybadger.lightningwatch

import android.os.Handler
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Live strike feed from the Blitzortung.org community lightning-detection
 * network (the data behind lightningmaps.org). Frames are LZW-compressed
 * JSON: {"time": <ns since epoch>, "lat": .., "lon": ..}. Free for
 * non-commercial personal use with attribution.
 */
class BlitzortungClient(
    private val mainHandler: Handler,
    private val onStrike: (latitude: Double, longitude: Double, timeMillis: Long) -> Unit,
    private val onStatus: (connected: Boolean, host: String) -> Unit,
) {
    private val hosts = listOf(
        "wss://ws1.blitzortung.org/",
        "wss://ws3.blitzortung.org/",
        "wss://ws7.blitzortung.org/",
        "wss://ws8.blitzortung.org/",
    )
    private var hostIndex = 0
    private var webSocket: WebSocket? = null
    private var stopped = false

    @Volatile
    var lastMessageAtMillis = 0L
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
        webSocket?.cancel()
        webSocket = null
    }

    /** Call periodically; reconnects if the feed has gone quiet. */
    fun watchdog() {
        if (stopped) return
        // The network detects strikes worldwide continuously, so a silent
        // minute means a dead connection, not a quiet planet.
        if (lastMessageAtMillis != 0L && System.currentTimeMillis() - lastMessageAtMillis > 60_000) {
            lastMessageAtMillis = 0L
            webSocket?.cancel()
        }
    }

    private fun connect() {
        if (stopped) return
        val host = hosts[hostIndex % hosts.size]
        hostIndex++
        val request = Request.Builder().url(host).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send("{\"a\":111}")
                mainHandler.post { onStatus(true, host) }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                lastMessageAtMillis = System.currentTimeMillis()
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    try { JSONObject(lzwDecode(text)) } catch (_: Exception) { return }
                }
                if (!json.has("lat") || !json.has("lon")) return
                val lat = json.optDouble("lat")
                val lon = json.optDouble("lon")
                val timeMs = json.optLong("time", 0L) / 1_000_000L
                mainHandler.post { onStrike(lat, lon, timeMs) }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        mainHandler.post { onStatus(false, "") }
        mainHandler.postDelayed({ connect() }, 3_000)
    }

    companion object {
        /** LZW variant used by the Blitzortung websocket frames. */
        fun lzwDecode(input: String): String {
            if (input.isEmpty()) return input
            val dict = HashMap<Int, String>()
            var currChar = input[0].toString()
            var oldPhrase = currChar
            val out = StringBuilder(currChar)
            var code = 256
            for (i in 1 until input.length) {
                val currCode = input[i].code
                val phrase = if (currCode < 256) {
                    input[i].toString()
                } else {
                    dict[currCode] ?: (oldPhrase + currChar)
                }
                out.append(phrase)
                currChar = phrase[0].toString()
                dict[code] = oldPhrase + currChar
                code++
                oldPhrase = phrase
            }
            return out.toString()
        }
    }
}
