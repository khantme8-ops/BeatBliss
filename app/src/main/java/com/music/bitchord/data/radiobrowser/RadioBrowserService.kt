package com.music.bitchord.data.radiobrowser

import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One live radio station, as the Radio Browser directory describes it.
 *
 * This is not a track and never becomes one: there is no duration, no
 * artist and no rendition to choose between — [streamUrl] is whatever the
 * station is broadcasting right now, at the one [codec]/[bitrate] it
 * broadcasts at. [com.music.bitchord.data.sources.RadioBrowserSource] is
 * where that mismatch with the track-shaped [com.music.bitchord.data.sources.MusicSource]
 * interface is dealt with honestly.
 */
@Serializable
data class RadioStation(
    @SerialName("stationuuid") val stationUuid: String = "",
    val name: String = "",
    /** The address as submitted; may be a playlist (.pls/.m3u) wrapping the stream. */
    val url: String = "",
    /** [url] after the directory resolved playlists/redirects — the one to play. */
    @SerialName("url_resolved") val urlResolved: String = "",
    val homepage: String = "",
    val favicon: String = "",
    /** Comma-separated, community-edited: "pop,dance,top 40". Often empty, sometimes junk. */
    val tags: String = "",
    val country: String = "",
    @SerialName("countrycode") val countryCode: String = "",
    val language: String = "",
    /** As the directory's checker measured it: "MP3", "AAC+", "OGG", occasionally "FLAC". */
    val codec: String = "",
    /** kbps as measured by the checker; 0 when it could not tell. */
    val bitrate: Int = 0,
    /** 1 when [streamUrl] is an HLS playlist rather than a progressive stream. */
    val hls: Int = 0,
    @SerialName("lastcheckok") val lastCheckOk: Int = 0,
    @SerialName("clickcount") val clickCount: Int = 0,
) {
    val streamUrl: String
        get() = urlResolved.ifBlank { url }.trim()

    val isHls: Boolean
        get() = hls == 1 || streamUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    /**
     * [codec] in the lowercase vocabulary
     * [StreamFormat][com.music.bitchord.data.sources.StreamFormat] expects.
     * "AAC+" is HE-AAC, still AAC to the decoder; an unstated codec stays
     * null rather than being guessed from the URL.
     */
    val normalizedCodec: String?
        get() = when (val raw = codec.trim().lowercase(Locale.ROOT)) {
            "" -> null
            "aac+" -> "aac"
            "mpeg" -> "mp3"
            else -> raw
        }

    /** Up to [max] tags, trimmed and de-duplicated, for the row's byline. */
    fun tagList(max: Int = 3): List<String> =
        tags.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(max)
}

/**
 * The Radio Browser public API (radio-browser.info): a community directory
 * of live radio stations, no key and no account.
 *
 * Two rules the API asks of clients, both honoured here:
 *
 *  - **A descriptive User-Agent.** The project blocks generic/library
 *    agents because it cannot tell abusive traffic from a real app without
 *    one, so every request names BeatBliss — see [USER_AGENT].
 *  - **Pick a mirror, fall back to another.** The directory is served from
 *    several mirrors of the same database (de1, de2, nl1, at1, …) and any
 *    one of them can be down while the others are fine — measured while
 *    writing this, nl1 was not answering at all while de1/de2/at1 were.
 *    Every request walks [MIRRORS] until one answers, the same shape as
 *    [AudiusService][com.music.bitchord.data.audius.AudiusService]'s host walk.
 *
 * Search results are cached by station uuid so [station] can still hand
 * back a playable URL when the mirrors are unreachable at play time; the
 * fresh by-uuid lookup is tried first, because stations move and the
 * directory's `url_resolved` is the field that tracks that.
 */
object RadioBrowserService {
    private const val TAG = "BitChord"

    /**
     * Sent on every API request, as the Radio Browser rules require, and
     * also handed to the player as a stream header: some station servers
     * refuse unknown agents, and naming the app is the honest version of
     * getting past that.
     */
    const val USER_AGENT =
        "BeatBliss/1.1 (Android music player; +https://hein-min-khant.github.io/BeatBliss/)"

    private val MIRRORS = listOf(
        "https://de1.api.radio-browser.info",
        "https://de2.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info",
    )

    private const val CACHE_LIMIT = 500

    /** Stations seen in search (or a by-uuid lookup), by [RadioStation.stationUuid]. */
    private val cache = ConcurrentHashMap<String, RadioStation>()

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // Same shape as AudiusService: the app's transport, so the proxy
    // selector applies, and timeouts short enough that a dead mirror costs
    // seconds rather than the station.
    private val client by lazy {
        HttpClient(OkHttp) {
            engine { preconfigured = Http.transportClient }
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout) {
                requestTimeoutMillis = 8_000
                connectTimeoutMillis = 4_000
                socketTimeoutMillis = 8_000
            }
            expectSuccess = false
        }
    }

    /**
     * Runs [block] against each mirror until one returns non-null.
     *
     * A mirror answering with an HTTP error or throwing is a miss, not a
     * verdict on the directory: the mirrors are independent hosts and the
     * next one may be fine.
     */
    private suspend fun <T> withMirrors(block: suspend (String) -> T?): T? {
        for (mirror in MIRRORS) {
            runCatching { block(mirror) }
                .onFailure { TrackLog.w(TAG, "Radio Browser mirror $mirror failed: ${it.message}") }
                .getOrNull()
                ?.let { return it }
        }
        return null
    }

    private fun remember(stations: List<RadioStation>) {
        // Bounded crudely: this is a play-time fallback, not a library, so
        // dropping everything when it grows past a few searches is fine.
        if (cache.size > CACHE_LIMIT) cache.clear()
        for (station in stations) {
            if (station.stationUuid.isNotBlank()) cache[station.stationUuid] = station
        }
    }

    /**
     * Stations whose name matches [query], most-clicked first, or empty
     * when no mirror answered.
     *
     * `hidebroken=true` keeps stations the directory's checker could not
     * reach out of the results — a station row that cannot play is worse
     * than no row. A blank [query] omits the name filter and returns the
     * most-clicked stations overall, which is the closest thing this
     * directory has to a browse page.
     */
    suspend fun searchStations(query: String, limit: Int): List<RadioStation> =
        withMirrors { mirror ->
            val response = client.get("$mirror/json/stations/search") {
                if (query.isNotBlank()) parameter("name", query)
                parameter("hidebroken", "true")
                parameter("order", "clickcount")
                parameter("reverse", "true")
                parameter("limit", limit.coerceIn(1, 100))
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            if (response.status != HttpStatusCode.OK) {
                TrackLog.w(TAG, "Radio Browser search failed on $mirror: HTTP ${response.status.value}")
                return@withMirrors null
            }
            json.decodeFromString<List<RadioStation>>(response.bodyAsText())
                .filter { it.stationUuid.isNotBlank() && it.name.isNotBlank() && it.streamUrl.isNotBlank() }
                .distinctBy { it.stationUuid }
                .also { remember(it) }
        } ?: emptyList()

    /**
     * One station by its uuid, freshly looked up so a moved stream is
     * followed, falling back to the search cache when no mirror answers —
     * a slightly stale URL that plays beats a fresh failure. Null only
     * when the station is in neither place.
     */
    suspend fun station(stationUuid: String): RadioStation? {
        // The uuid travels in the path; anything that is not uuid-shaped is
        // not one of ours to look up, whatever a stored row claims.
        if (!stationUuid.matches(UUID_SHAPE)) return cache[stationUuid]
        val fresh = withMirrors { mirror ->
            val response = client.get("$mirror/json/stations/byuuid/$stationUuid") {
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            if (response.status != HttpStatusCode.OK) {
                TrackLog.w(TAG, "Radio Browser byuuid failed on $mirror: HTTP ${response.status.value}")
                return@withMirrors null
            }
            // An empty array is a real answer ("no such station"), not a
            // mirror failure — but the mirrors sync on their own schedule,
            // so it is still worth asking the next one before believing it.
            json.decodeFromString<List<RadioStation>>(response.bodyAsText())
                .firstOrNull { it.streamUrl.isNotBlank() }
                ?.also { remember(listOf(it)) }
        }
        return fresh ?: cache[stationUuid]
    }

    /** Whether any mirror answers at all — the sources screen's reachability line. */
    suspend fun reachable(): Boolean =
        withMirrors { mirror ->
            val response = client.get("$mirror/json/stats") {
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            if (response.status == HttpStatusCode.OK) true else null
        } ?: false

    private val UUID_SHAPE = Regex("[0-9a-fA-F-]{8,64}")
}
