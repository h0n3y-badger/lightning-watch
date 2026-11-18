package com.honeybadger.lightningwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

/**
 * Once a day, asks GitHub for the latest release and, if it is newer than
 * this build, posts a notification that opens the release page. Nothing is
 * downloaded or installed automatically; the user installs the APK.
 * Each new version is announced once. Can be turned off in settings.
 */
object UpdateChecker {
    private const val LATEST_URL =
        "https://api.github.com/repos/h0n3y-badger/lightning-watch/releases/latest"
    private const val RELEASES_PAGE = "https://github.com/h0n3y-badger/lightning-watch/releases/latest"
    private const val CHANNEL = "updates"
    private const val NOTIF_ID = 3
    private const val INTERVAL_MS = 24 * 60 * 60_000L

    /** Call often (e.g. every service tick); only hits the network once a day. */
    fun maybeCheck(ctx: Context, http: OkHttpClient) {
        if (!Prefs.updateCheckEnabled(ctx)) return
        val prefs = Prefs.of(ctx)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(Prefs.KEY_UPDATE_LAST_CHECK, 0L) < INTERVAL_MS) return
        prefs.edit().putLong(Prefs.KEY_UPDATE_LAST_CHECK, now).apply()

        val req = Request.Builder().url(LATEST_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "LightningWatch-update-check")
            .build()
        val app = ctx.applicationContext
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return
                    val json = try { JSONObject(it.body?.string() ?: return) } catch (_: Exception) { return }
                    if (json.optBoolean("draft") || json.optBoolean("prerelease")) return
                    val tag = json.optString("tag_name")
                    val current = try {
                        app.packageManager.getPackageInfo(app.packageName, 0).versionName
                    } catch (_: Exception) { null } ?: return
                    if (!isNewer(tag, current)) return
                    if (Prefs.of(app).getString(Prefs.KEY_UPDATE_NOTIFIED, null) == tag) return
                    Prefs.of(app).edit().putString(Prefs.KEY_UPDATE_NOTIFIED, tag).apply()
                    // Only ever open a page on this repo, whatever the API returned.
                    val page = json.optString("html_url").takeIf {
                        it.startsWith("https://github.com/h0n3y-badger/lightning-watch/releases/")
                    } ?: RELEASES_PAGE
                    notify(app, tag.removePrefix("v"), page)
                }
            }
        })
    }

    /** "v3.1" vs "3.0" -> true. Compares dotted numbers; anything unparsable is not newer. */
    fun isNewer(tag: String, current: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-').map { it.toIntOrNull() }
        val a = parts(tag)
        val b = parts(current)
        if (a.isEmpty() || a.any { it == null }) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrNull(i) ?: 0
            val y = b.getOrNull(i) ?: 0
            if (x != y) return x > y
        }
        return false
    }

    private fun notify(ctx: Context, version: String, page: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "A new Lightning Watch version is available on GitHub"
            }
        )
        val open = PendingIntent.getActivity(
            ctx, 2, Intent(Intent.ACTION_VIEW, Uri.parse(page)), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Lightning Watch $version is available")
            .setContentText("Tap to open the release page and download the new APK.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID, n)
    }
}
