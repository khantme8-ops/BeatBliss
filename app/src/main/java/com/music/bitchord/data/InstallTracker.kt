package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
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
 * The same install ID also sends a last-seen heartbeat when the app is
 * opened, at most once every [HEARTBEAT_INTERVAL_MS], so the developer can
 * tell how many installs are still in use. It carries only the install ID,
 * device model and app version — nothing about what was played.
 *
 * No key or credential is sent: the endpoints accept the pings as-is, and
 * the statistics they feed stay behind the developer's own key on the
 * server side. Failures are silent and retried on the next launch. Both
 * pings are called from the deferred startup block, after the intro.
 */
object InstallTracker {
    private const val ENDPOINT = "https://khant-api-khantme8-6543.vercel.app/api/track/install"
    private const val HEARTBEAT_ENDPOINT =
        "https://khant-api-khantme8-6543.vercel.app/api/track/heartbeat"
    private const val PREFS = "install_tracker"

    /** At most one heartbeat per few hours, however often the app is opened. */
    private const val HEARTBEAT_INTERVAL_MS = 3 * 60 * 60 * 1000L

    fun ping(context: Context) {
        val prefs = prefs(context)
        val version = BuildConfig.VERSION_NAME
        if (prefs.getString("pinged_version", null) == version) return
        val body = JSONObject()
            .put("install_id", installId(prefs))
            .put("device_model", deviceModel())
            .put("app_version", version)
            .put("android_version", Build.VERSION.RELEASE ?: "")
            .put("app", "BeatBliss")
        post(ENDPOINT, body) {
            prefs.edit()
                .putString("pinged_version", version)
                // The install ping is itself a sighting; the heartbeat
                // clock starts from it rather than pinging twice in a row.
                .putLong("last_heartbeat_at", System.currentTimeMillis())
                .apply()
        }
    }

    /**
     * The last-seen heartbeat: fire-and-forget on app open, throttled to
     * once per [HEARTBEAT_INTERVAL_MS]. The throttle stamp is only written
     * when the server answers, so a failed ping is retried on the next open
     * instead of being lost for hours.
     */
    fun heartbeat(context: Context) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_heartbeat_at", 0L) < HEARTBEAT_INTERVAL_MS) return
        val body = JSONObject()
            .put("install_id", installId(prefs))
            .put("device_model", deviceModel())
            .put("app_version", BuildConfig.VERSION_NAME)
        post(HEARTBEAT_ENDPOINT, body) {
            prefs.edit().putLong("last_heartbeat_at", now).apply()
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The random per-install ID both pings share, minted on first use. */
    private fun installId(prefs: SharedPreferences): String {
        prefs.getString("install_id", null)?.let { return it }
        val installId = UUID.randomUUID().toString()
        prefs.edit().putString("install_id", installId).apply()
        return installId
    }

    private fun deviceModel(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    /** One silent POST; [onSuccess] runs on the ping's own thread. */
    private fun post(endpoint: String, body: JSONObject, onSuccess: () -> Unit) {
        thread {
            try {
                val conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) onSuccess()
                conn.disconnect()
            } catch (e: Exception) {
                // Silent: statistics must never affect the app; retry next launch.
            }
        }
    }
}
