package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Developer announcements for the Home bell: a plain GET of a JSON list from
 * the developer's server, shown in a sheet, with an unread badge on the bell.
 *
 * Nothing personal is sent — no account, install ID or listening data, only
 * the app's User-Agent. The last list fetched is cached in preferences, so
 * the sheet and the badge still work offline; a failed fetch simply keeps
 * whatever was cached. Which announcements have been seen is remembered as
 * the newest one's ID (and date, for when that ID later leaves the list),
 * so the badge only counts what arrived since the sheet was last opened.
 *
 * The parser is deliberately tolerant about the server's shape: a bare JSON
 * array or an object wrapping one under "announcements", and each entry's
 * date under "created_at", "createdAt" or "date", as an ISO-8601 string or
 * epoch seconds/millis. Entries with neither a title nor a body are dropped.
 */
object Announcements {

    data class Announcement(
        val id: String,
        val title: String,
        val body: String,
        /** As the server sent it, for display when it cannot be parsed. */
        val dateText: String?,
        /** Parsed [dateText], or null when it could not be read as a date. */
        val dateMillis: Long?,
    )

    private const val ENDPOINT =
        "https://khant-api-khantme8-6543.vercel.app/api/announcements"
    private const val PREFS = "announcements"
    private const val KEY_CACHE = "cached_json"
    private const val KEY_LAST_SEEN_ID = "last_seen_id"
    private const val KEY_LAST_SEEN_AT = "last_seen_at"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _items = MutableStateFlow<List<Announcement>>(emptyList())
    val items: StateFlow<List<Announcement>> = _items.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** True once a fetch has failed with nothing cached to fall back on. */
    private val _unavailable = MutableStateFlow(false)
    val unavailable: StateFlow<Boolean> = _unavailable.asStateFlow()

    @Volatile
    private var initialised = false

    @Volatile
    private var fetching = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Loads the cached list and badge count. No network: the caller fetches
     * with [refresh] once the intro is out of the way.
     */
    fun init(context: Context) {
        if (initialised) return
        initialised = true
        val cached = prefs(context).getString(KEY_CACHE, null) ?: return
        val parsed = parse(cached)
        if (parsed.isNotEmpty()) {
            _items.value = parsed
            _unread.value = unreadCount(context, parsed)
        }
    }

    /** Fetches the current list. Failures are silent and keep the cache. */
    fun refresh(context: Context) {
        if (fetching) return
        fetching = true
        val appContext = context.applicationContext
        scope.launch {
            _loading.value = true
            try {
                val text = fetch()
                val parsed = parse(text)
                prefs(appContext).edit().putString(KEY_CACHE, text).apply()
                _items.value = parsed
                _unread.value = unreadCount(appContext, parsed)
                _unavailable.value = false
            } catch (e: Exception) {
                // Offline or the server is down: whatever is cached stands.
                if (_items.value.isEmpty()) _unavailable.value = true
            } finally {
                _loading.value = false
                fetching = false
            }
        }
    }

    /** The sheet has been opened: everything currently listed counts as read. */
    fun markAllRead(context: Context) {
        val newest = _items.value.firstOrNull() ?: return
        prefs(context).edit()
            .putString(KEY_LAST_SEEN_ID, newest.id)
            .putLong(KEY_LAST_SEEN_AT, newest.dateMillis ?: System.currentTimeMillis())
            .apply()
        _unread.value = 0
    }

    private fun unreadCount(context: Context, items: List<Announcement>): Int {
        if (items.isEmpty()) return 0
        val prefs = prefs(context)
        val lastSeenId = prefs.getString(KEY_LAST_SEEN_ID, null)
            ?: return items.size
        val seenAt = items.indexOfFirst { it.id == lastSeenId }
        if (seenAt >= 0) return seenAt
        // The last one seen has left the list; fall back to its date.
        val lastSeenAt = prefs.getLong(KEY_LAST_SEEN_AT, 0L)
        if (lastSeenAt <= 0L) return items.size
        return items.count { (it.dateMillis ?: Long.MAX_VALUE) > lastSeenAt }
    }

    private fun fetch(): String {
        val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty(
                "User-Agent",
                "BeatBliss/${BuildConfig.VERSION_NAME} " +
                    "(+https://github.com/Hein-Min-Khant/BeatBliss)",
            )
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    internal fun parse(text: String): List<Announcement> {
        val array: JSONArray = runCatching {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val root = JSONObject(trimmed)
                root.optJSONArray("announcements")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("data")
                    ?: JSONArray()
            }
        }.getOrElse { return emptyList() }

        val parsed = ArrayList<Announcement>(array.length())
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val title = entry.optString("title").trim()
            val body = entry.optString("body").ifBlank { entry.optString("message") }
                .ifBlank { entry.optString("text") }.trim()
            if (title.isBlank() && body.isBlank()) continue
            val dateText = listOf("created_at", "createdAt", "date", "published_at")
                .firstNotNullOfOrNull { key ->
                    entry.opt(key)?.takeIf { it != JSONObject.NULL }
                        ?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                }
            val id = entry.opt("id")?.takeIf { it != JSONObject.NULL }
                ?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                // No ID from the server: title+date still tells entries apart
                // well enough for the last-seen marker.
                ?: "$title|${dateText.orEmpty()}"
            parsed += Announcement(id, title, body, dateText, parseDate(dateText))
        }
        // One row per ID, however the server repeats itself: the sheet keys
        // its list by ID, and a duplicate key there is a crash.
        val unique = parsed.distinctBy { it.id }
        // Newest first when dates can be read; otherwise the server's order.
        return if (unique.any { it.dateMillis != null }) {
            unique.sortedByDescending { it.dateMillis ?: Long.MIN_VALUE }
        } else {
            unique
        }
    }

    private fun parseDate(text: String?): Long? {
        val value = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { epoch ->
            // Seconds vs millis, told apart by size; anything smaller is not
            // a plausible announcement date.
            return when {
                epoch >= 100_000_000_000L -> epoch
                epoch >= 100_000_000L -> epoch * 1_000L
                else -> null
            }
        }
        runCatching { return Instant.parse(value).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(value).toInstant().toEpochMilli() }
        runCatching {
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        runCatching {
            return LocalDateTime.parse(
                value,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        runCatching {
            return LocalDate.parse(value).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli()
        }
        return null
    }
}
