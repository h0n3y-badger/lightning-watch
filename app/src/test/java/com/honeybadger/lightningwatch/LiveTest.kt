package com.honeybadger.lightningwatch

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Talks to NOAA for real, so it only runs when asked:
 *   LIVE=1 ./gradlew testDebugUnitTest --tests '*LiveTest*' -i
 * Guards the cost of a check: every new connection is a TLS handshake of
 * several KB and keeps the phone's radio busy.
 */
class LiveTest {
    @Test fun checksReuseConnections() {
        assumeTrue(System.getenv("LIVE") == "1")
        val connections = AtomicInteger()
        val requests = AtomicInteger()
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { requests.incrementAndGet() }
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                connections.incrementAndGet()
            }
        }).build()
        val glm = GlmClient(http)
        val read = HashSet<Long>()
        fun check(name: String, full: Boolean): Int {
            connections.set(0); requests.set(0)
            val bytes = glm.bytesFetched.get()
            val t = System.nanoTime()
            val files = glm.update(-82.5, read, full, System.currentTimeMillis())
            glm.sleep()
            println("$name: ${files.size} files, ${requests.get()} requests, ${connections.get()} connections, " +
                "${(glm.bytesFetched.get() - bytes) / 1024} KB of data, ${(System.nanoTime() - t) / 1_000_000} ms")
            files.forEach { read += it.startMillis }
            return connections.get()
        }
        check("first check, sampled", false)
        read.removeIf { it > System.currentTimeMillis() - 5 * 60_000 }
        assertTrue(check("quiet check after 5 min", false) <= 14)
        read.removeIf { it > System.currentTimeMillis() - 4 * 60_000 }
        assertTrue(check("storm check after 4 min", true) <= 14)
    }
}
