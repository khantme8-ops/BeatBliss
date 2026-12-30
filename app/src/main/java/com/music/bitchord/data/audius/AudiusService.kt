package com.music.bitchord.data.audius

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AudiusArtwork(
    @SerialName("150x150") val small: String? = null,
    @SerialName("480x480") val medium: String? = null,
    @SerialName("1000x1000") val large: String? = null,
)

@Serializable
data class AudiusUser(
    val name: String = "",
    val handle: String = "",
)

@Serializable
data class AudiusStreamInfo(
    val url: String? = null,
)

@Serializable
data class AudiusTrack(
    val id: String = "",
    val title: String = "",
    /** Seconds, as the catalogue states it. */
    val duration: Int = 0,
    val genre: String? = null,
    @SerialName("is_streamable") val isStreamable: Boolean = false,
    @SerialName("is_available") val isAvailable: Boolean = true,
    val artwork: AudiusArtwork? = null,
    val user: AudiusUser? = null,
    val stream: AudiusStreamInfo? = null,
) {
    val artistName: String
        get() = user?.name?.ifBlank { null } ?: user?.handle?.ifBlank { null } ?: "Unknown Artist"

    val thumbnailUrl: String?
        get() = artwork?.medium ?: artwork?.large ?: artwork?.small
}

@Serializable
private data class AudiusTracksResponse(
    val data: List<AudiusTrack> = emptyList(),
)

@Serializable
private data class AudiusTrackResponse(
    val data: AudiusTrack? = null,
)

@Serializable
private data class AudiusDiscoveryResponse(
    val data: List<String> = emptyList(),
)

/**
 * The Audius public API: no key, no account, just an `app_name` the network
 * uses to attribute traffic.
 *
 * Audius is a network of discovery nodes rather than one server, so the host
 * is not pinned: [discoverHosts] asks `https://api.audius.co` which nodes are
 * healthy, and every request walks that list until one answers. The list is
 * cached for an hour — asking on every search would double the round trips
 * for a fact that changes slowly — and refreshed early when every cached
 * host fails, which is exactly the moment the cache is lying.
 */
object AudiusService {
    private const val TAG = "BitChord"
    private const val APP_NAME = "BeatBliss"
    private const val DISCOVERY_URL = "https://api.audius.co"
    private const val HOST_CACHE_MS = 60 * 60 * 1000L

    /**
     * Where to start before discovery has answered, and where to end up if it
     * never does. `api.audius.co` currently names itself as the only host;
     * the older discovery provider stays as a second door.
     */
    private val FALLBACK_HOSTS = listOf(
        "https://api.audius.co",
        "https://discoveryprovider.audius.co",
    )

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // Same shape as JioSaavnService: the app's transport, so the proxy
    // selector applies, and timeouts short enough that a dead node costs
    // seconds rather than the track.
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

    private val hostMutex = Mutex()
    private var cachedHosts: List<String> = emptyList()
    private var cachedAtMs: Long = 0L

    private suspend fun discoverHosts(force: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        if (!force && cachedHosts.isNotEmpty() && now - cachedAtMs < HOST_CACHE_MS) {
            return cachedHosts
        }
        return hostMutex.withLock {
            // Re-check inside the lock: another caller may have refreshed
            // while this one waited, and discovery is not free.
            val lockedNow = System.currentTimeMillis()
            if (!force && cachedHosts.isNotEmpty() && lockedNow - cachedAtMs < HOST_CACHE_MS) {
                return@withLock cachedHosts
            }
            val discovered = runCatching {
                val response = client.get(DISCOVERY_URL) {
                    headers.append(HttpHeaders.Accept, "application/json")
                }
                if (response.status != HttpStatusCode.OK) return@runCatching emptyList()
                json.decodeFromString<AudiusDiscoveryResponse>(response.bodyAsText()).data
                    .map { it.trim().trimEnd('/') }
                    .filter { it.startsWith("https://") }
                    .distinct()
            }.getOrElse {
                TrackLog.w(TAG, "Audius discovery failed: ${it.message}")
                emptyList()
            }
            // A failed refresh keeps the stale list rather than forgetting
            // hosts that worked an hour ago; the fallbacks ride along either
            // way, deduplicated, behind whatever discovery named.
            val hosts = (discovered.ifEmpty { cachedHosts } + FALLBACK_HOSTS).distinct()
            if (discovered.isNotEmpty()) {
                cachedHosts = hosts
                cachedAtMs = lockedNow
            }
            hosts
        }
    }

    /**
     * Runs [block] against each known host until one returns non-null.
     *
     * A host answering with an HTTP error or throwing is a miss, not a
     * verdict on the catalogue: the next node may be fine. Only when every
     * cached host misses is discovery forced once and the fresh list tried,
     * so a node that died since the cache was written costs one refresh
     * rather than an hour of failures.
     */
    private suspend fun <T> withHosts(block: suspend (String) -> T?): T? {
        val tried = mutableSetOf<String>()
        for (host in discoverHosts()) {
            tried += host
            runCatching { block(host) }
                .onFailure { TrackLog.w(TAG, "Audius host $host failed: ${it.message}") }
                .getOrNull()
                ?.let { return it }
        }
        for (host in discoverHosts(force = true)) {
            if (host in tried) continue
            runCatching { block(host) }
                .onFailure { TrackLog.w(TAG, "Audius host $host failed: ${it.message}") }
                .getOrNull()
                ?.let { return it }
        }
        return null
    }

    /** Streamable tracks matching [query], or empty when no host answered. */
    suspend fun searchTracks(query: String, limit: Int): List<AudiusTrack> =
        withHosts { host ->
            val response = client.get("$host/v1/tracks/search") {
                parameter("query", query)
                parameter("app_name", APP_NAME)
                parameter("limit", limit.coerceIn(1, 100))
                headers.append(HttpHeaders.Accept, "application/json")
            }
            if (response.status != HttpStatusCode.OK) {
                TrackLog.w(TAG, "Audius search failed on $host: HTTP ${response.status.value}")
                return@withHosts null
            }
            json.decodeFromString<AudiusTracksResponse>(response.bodyAsText()).data
                .filter { it.id.isNotBlank() && it.title.isNotBlank() && it.isStreamable && it.isAvailable }
        } ?: emptyList()

    /** One track by its short string id, or null when no host has it. */
    suspend fun track(trackId: String): AudiusTrack? =
        withHosts { host ->
            val response = client.get("$host/v1/tracks/$trackId") {
                parameter("app_name", APP_NAME)
                headers.append(HttpHeaders.Accept, "application/json")
            }
            if (response.status != HttpStatusCode.OK) {
                TrackLog.w(TAG, "Audius track $trackId failed on $host: HTTP ${response.status.value}")
                return@withHosts null
            }
            json.decodeFromString<AudiusTrackResponse>(response.bodyAsText()).data
        }

    /**
     * The stream endpoint for [trackId] on the first host discovery names.
     *
     * Only a fallback for when the track lookup came back without a signed
     * stream URL: the endpoint redirects to the audio, which the player
     * follows, but a signed URL is the better thing to hand the cache.
     */
    suspend fun streamEndpoint(trackId: String): String =
        "${discoverHosts().first()}/v1/tracks/$trackId/stream?app_name=$APP_NAME"

    /** Whether any host answers at all — the sources screen's reachability line. */
    suspend fun reachable(): Boolean =
        withHosts { host ->
            val response = client.get("$host/v1/tracks/trending") {
                parameter("app_name", APP_NAME)
                parameter("limit", 1)
                headers.append(HttpHeaders.Accept, "application/json")
            }
            if (response.status == HttpStatusCode.OK) true else null
        } ?: false
}
