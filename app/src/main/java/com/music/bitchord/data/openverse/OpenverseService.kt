package com.music.bitchord.data.openverse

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
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One openly licensed audio file as Openverse indexes it.
 *
 * Openverse is an index, not a host: [streamUrl] points at the provider the
 * file actually lives on (Jamendo, Freesound, Wikimedia Commons and the
 * like), and [foreignLandingUrl] at the page it was published on. That is
 * also why every field is nullable or defaulted — the providers describe
 * their files unevenly, and a row missing a creator is still a row that
 * plays.
 */
@Serializable
data class OpenverseTrack(
    val id: String = "",
    val title: String? = null,
    val creator: String? = null,
    /** Milliseconds, as the catalogue states it. Null when it doesn't. */
    val duration: Long? = null,
    /** The direct file URL on the provider's host. */
    val url: String? = null,
    /** The same file, named the other way some providers answer with. */
    @SerialName("direct_url") val directUrl: String? = null,
    @SerialName("foreign_landing_url") val foreignLandingUrl: String? = null,
    /** The Creative Commons licence slug — `cc0`, `by`, `by-nc`, … */
    val license: String? = null,
    @SerialName("license_url") val licenseUrl: String? = null,
    val attribution: String? = null,
    val thumbnail: String? = null,
    /** `mp3`, `ogg`, `flac`, … as the provider filed it. */
    val filetype: String? = null,
    /** Bits per second when the provider states it; often absent. */
    @SerialName("bit_rate") val bitRate: Long? = null,
) {
    val artistName: String
        get() = creator?.ifBlank { null } ?: "Unknown Artist"

    /** Where the audio itself is, whichever field the provider filled in. */
    val streamUrl: String?
        get() = directUrl?.ifBlank { null } ?: url?.ifBlank { null }

    val durationSec: Int?
        get() = duration?.takeIf { it > 0 }?.let { (it / 1000).toInt() }?.takeIf { it > 0 }

    /** Kilobits per second, when [bitRate] is a figure worth believing. */
    val kbps: Int?
        get() = bitRate?.takeIf { it > 0 }?.let { rate ->
            // Providers state this in bits per second, but a figure already
            // in the hundreds is a kilobit figure wearing the wrong label;
            // dividing it again would report a 320kbps file as 0.
            if (rate >= 1000) (rate / 1000).toInt() else rate.toInt()
        }?.takeIf { it in 8..10_000 }
}

@Serializable
private data class OpenverseSearchResponse(
    val results: List<OpenverseTrack> = emptyList(),
)

/**
 * The Openverse public API: openly licensed audio, no key and no account.
 *
 * Anonymous use is rate limited hard — a burst allowance per minute and a
 * sustained one per day, per address — and the catalogue behind it is
 * Creative Commons material rather than the commercial one, so this source
 * is a supplement, never the walk's backbone. Two consequences shape the
 * code below: a 429 is an expected answer rather than a failure, and every
 * search result is kept in memory, because the track lookup that re-resolves
 * a stream URL spends the same scarce allowance the search already spent.
 */
object OpenverseService {
    private const val TAG = "BitChord"
    private const val BASE_URL = "https://api.openverse.org/v1"

    /** Anonymous requests may not ask for a larger page than this. */
    private const val MAX_PAGE_SIZE = 20

    /** How long a 429 with no `Retry-After` keeps us from asking again. */
    private const val DEFAULT_COOLDOWN_MS = 60_000L

    /**
     * Named, not disguised: Openverse asks anonymous callers to identify
     * themselves, and an app that says who it is is the kind of traffic a
     * rate limit is meant to shape rather than stop.
     */
    private const val USER_AGENT =
        "BeatBliss/1.1 (open-source music app; +https://hein-min-khant.github.io/BeatBliss/)"

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // Same shape as AudiusService: the app's transport, so the proxy
    // selector applies, and timeouts short enough that a dead catalogue
    // costs seconds rather than the track.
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
     * Search results by id, for the stream lookup that follows a search.
     *
     * The lookup exists to re-resolve a direct URL that may have gone stale
     * since the row was queued, but when it cannot run — throttled, offline,
     * the row aged out of the index — the URL the search handed out is a
     * better answer than no track at all. Bounded loosely: this is a
     * session's worth of rows, not a catalogue mirror.
     */
    private val cache = ConcurrentHashMap<String, OpenverseTrack>()
    private const val CACHE_LIMIT = 500

    /** When the anonymous allowance is expected back; 0 when not throttled. */
    @Volatile
    private var throttledUntilMs: Long = 0L

    private fun remember(tracks: List<OpenverseTrack>) {
        if (cache.size > CACHE_LIMIT) cache.clear()
        tracks.forEach { cache[it.id] = it }
    }

    private fun noteThrottled(retryAfter: String?) {
        val seconds = retryAfter?.toLongOrNull()?.takeIf { it > 0 }
        val cooldownMs = seconds?.times(1000) ?: DEFAULT_COOLDOWN_MS
        throttledUntilMs = System.currentTimeMillis() + cooldownMs
        TrackLog.w(TAG, "Openverse throttled (429); backing off ${cooldownMs / 1000}s")
    }

    private fun coolingDown(): Boolean = System.currentTimeMillis() < throttledUntilMs

    /**
     * Music matching [query], or empty when the catalogue didn't answer.
     *
     * `category=music` is doing real work here: unfiltered, Openverse is
     * mostly sound effects and pronunciation clips, and a two-second
     * doorbell sharing a title with a queued track is exactly the wrong
     * match this source must not offer. Rows without an HTTPS file URL are
     * dropped for the same reason cleartext is refused elsewhere — a stream
     * the player will not open is not a result.
     */
    suspend fun searchTracks(query: String, limit: Int): List<OpenverseTrack> {
        if (coolingDown()) {
            TrackLog.w(TAG, "Openverse search skipped: still throttled")
            return emptyList()
        }
        return runCatching {
            val response = client.get("$BASE_URL/audio/") {
                parameter("q", query)
                parameter("category", "music")
                parameter("page_size", limit.coerceIn(1, MAX_PAGE_SIZE))
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            when (response.status) {
                HttpStatusCode.OK -> {
                    json.decodeFromString<OpenverseSearchResponse>(response.bodyAsText())
                        .results
                        .filter { track ->
                            track.id.isNotBlank() &&
                                !track.title.isNullOrBlank() &&
                                track.streamUrl?.startsWith("https://") == true
                        }
                        .also { remember(it) }
                }
                HttpStatusCode.TooManyRequests -> {
                    noteThrottled(response.headers[HttpHeaders.RetryAfter])
                    emptyList()
                }
                else -> {
                    TrackLog.w(TAG, "Openverse search failed: HTTP ${response.status.value}")
                    emptyList()
                }
            }
        }.getOrElse {
            TrackLog.w(TAG, "Openverse search failed: ${it.message}")
            emptyList()
        }
    }

    /**
     * One track by its Openverse id, re-resolved from the catalogue.
     *
     * Falls back to the cached search row whenever the lookup cannot run or
     * does not answer — throttled included, since spending a request we
     * already know will be refused helps nobody, and the cached direct URL
     * is usually the same one the lookup would have returned.
     */
    suspend fun track(trackId: String): OpenverseTrack? {
        val cached = cache[trackId]
        if (coolingDown()) {
            if (cached != null) TrackLog.d(TAG, "Openverse throttled; using cached row $trackId")
            return cached
        }
        return runCatching {
            val response = client.get("$BASE_URL/audio/$trackId/") {
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            when (response.status) {
                HttpStatusCode.OK -> {
                    json.decodeFromString<OpenverseTrack>(response.bodyAsText())
                        .takeIf { it.streamUrl?.startsWith("https://") == true }
                        ?.also { remember(listOf(it)) }
                        ?: cached
                }
                HttpStatusCode.TooManyRequests -> {
                    noteThrottled(response.headers[HttpHeaders.RetryAfter])
                    cached
                }
                else -> {
                    TrackLog.w(
                        TAG,
                        "Openverse track $trackId failed: HTTP ${response.status.value}",
                    )
                    cached
                }
            }
        }.getOrElse {
            TrackLog.w(TAG, "Openverse track $trackId failed: ${it.message}")
            cached
        }
    }

    /**
     * Whether the catalogue answers at all — the sources screen's line.
     *
     * Asked of the stats endpoint rather than a search: it proves the API is
     * up without spending a search from the anonymous allowance, and a 429
     * here is reported as unreachable rather than retried, because throttled
     * is what the user would experience anyway.
     */
    suspend fun reachable(): Boolean {
        if (coolingDown()) return false
        return runCatching {
            val response = client.get("$BASE_URL/audio/stats/") {
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            when (response.status) {
                HttpStatusCode.OK -> true
                HttpStatusCode.TooManyRequests -> {
                    noteThrottled(response.headers[HttpHeaders.RetryAfter])
                    false
                }
                else -> false
            }
        }.getOrElse {
            TrackLog.w(TAG, "Openverse reachability failed: ${it.message}")
            false
        }
    }
}
