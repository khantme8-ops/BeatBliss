package com.music.bitchord.data

import android.content.Context
import android.os.Build
import com.music.bitchord.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Anonymous install statistics for the developer: once per app version, on
 * first launch after install or update, the app sends a random install ID,
 * the device model, the app version and the Android version to the
 * developer's server. No account, phone number, location or listening data
 * is sent. Disclosed in the Privacy Policy on the BeatBliss website.
 *
 * The app key is injected at build time from CI (TRACKING_APP_KEY); builds
 * without it simply skip the ping. Failures are silent and retried on the
 * next launch.
 */
object InstallTracker {
    private const val ENDPOINT = "https://khant-api-khantme8-6543.vercel.app/api/track/install"
    private const val PREFS = "install_tracker"

    fun ping(context: Context) {
        val appKey = BuildConfig.TRACKING_APP_KEY
        if (appKey.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = BuildConfig.VERSION_NAME
        if (prefs.getString("pinged_version", null) == version) return
        var installId = prefs.getString("install_id", null)
        if (installId == null) {
            installId = UUID.randomUUID().toString()
            prefs.edit().putString("install_id", installId).apply()
        }
        thread {
            try {
                val body = JSONObject()
                    .put("install_id", installId)
                    .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("app_version", version)
                    .put("android_version", Build.VERSION.RELEASE ?: "")
                    .put("app", "BeatBliss")
                    .toString()
                val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-app-key", appKey)
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) {
                    prefs.edit().putString("pinged_version", version).apply()
                }
                conn.disconnect()
            } catch (e: Exception) {
                // Silent: statistics must never affect the app; retry next launch.
            }
        }
    }
}
