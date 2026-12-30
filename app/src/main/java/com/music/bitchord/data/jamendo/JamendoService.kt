package com.music.bitchord.data.jamendo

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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class JamendoTrack(
    /** Numeric id, as a string. */
    val id: String = "",
    val name: String = "",
    @SerialName("artist_name") val artistNameRaw: String = "",
    @SerialName("album_name") val albumName: String = "",
    /** Album artwork, sized by the `imagesize` request parameter. */
    val image: String = "",
    /** Seconds, as the catalogue states it. */
    val duration: Int = 0,
    /**
     * Direct streaming MP3 URL, at the rendition the `audioformat` request
     * parameter asked for. This is the field to hand the player.
     */
    val audio: String = "",
    /** Download endpoint for the same track; a fallback, not the stream. */
    val audiodownload: String = "",
    @SerialName("license_ccurl") val licenseCcUrl: String = "",
    val shareurl: String = "",
) {
    val artistName: String
        get() = artistNameRaw.ifBlank { "Unknown Artist" }

    val thumbnailUrl: String?
        get() = image.ifBlank { null }
}

@Serializable
private data class JamendoHeaders(
    val status: String = "",
    val code: Int = 0,
    @SerialName("error_message") val errorMessage: String = "",
    @SerialName("results_count") val resultsCount: Int = 0,
)

@Serializable
private data class JamendoTracksResponse(
    val headers: JamendoHeaders = JamendoHeaders(),
    val results: List<JamendoTrack> = emptyList(),
)

/** What a reachability probe learned, in the source screen's own terms. */
sealed interface JamendoProbe {
    data object Ok : JamendoProbe

    /** The API answered and refused the client id; retrying will not help. */
    data class Rejected(val reason: String) : JamendoProbe

    /** No usable answer: network, HTTP error, or an API-side failure. */
    data class Unreachable(val reason: String) : JamendoProbe
}

/**
 * The Jamendo API v3.0: Creative Commons catalogue, read-only, no account —
 * but every request must carry a registered `client_id`, free from
 * devportal.jamendo.com. There is deliberately no key in this file: the id
 * is the user's own, supplied per call by
 * [JamendoSource][com.music.bitchord.data.sources.JamendoSource], and it is
 * never logged.
 *
 * Every response is a `{ headers, results }` envelope. `headers.status` is
 * `"success"` with `code` 0 when the call worked; anything else carries an
 * `error_message`, including for a missing or refused client id, which can
 * arrive under an HTTP 200 — so the envelope is checked, not just the
 * status line.
 */
object JamendoService {
    private const val TAG = "BitChord"
    private const val BASE_URL = "https://api.jamendo.com/v3.0"

    /**
     * `mp32` is the high rendition (320kbps MP3); the default `mp31` is a
     * thin stream not worth handing the player over what YouTube serves.
     */
    private const val AUDIO_FORMAT = "mp32"

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // Same shape as AudiusService: the app's transport, so the proxy
    // selector applies, and timeouts short enough that a dead API costs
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

    private sealed interface Fetch {
        data class Ok(val tracks: List<JamendoTrack>) : Fetch
        data class Failed(val reason: String, val rejected: Boolean) : Fetch
    }

    /**
     * One `GET /tracks/` with the parameters every call shares.
     *
     * A User-Agent is sent explicitly: Jamendo has been observed answering
     * requests without one with a successful-but-empty result set, which
     * would read here as a catalogue that simply has nothing.
     */
    private suspend fun fetchTracks(
        clientId: String,
        configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit,
    ): Fetch {
        if (clientId.isBlank()) {
            return Fetch.Failed("Jamendo client ID not set", rejected = true)
        }
        return runCatching {
            val response = client.get("$BASE_URL/tracks/") {
                parameter("client_id", clientId)
                parameter("format", "json")
                parameter("audioformat", AUDIO_FORMAT)
                parameter("imagesize", 500)
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, "BeatBliss")
                configure()
            }
            if (response.status != HttpStatusCode.OK) {
                // A refused client id may still be an HTTP error rather than
                // an envelope; 401/403 is the credential verdict either way.
                val rejected = response.status == HttpStatusCode.Unauthorized ||
                    response.status == HttpStatusCode.Forbidden
                return@runCatching Fetch.Failed(
                    "Jamendo HTTP ${response.status.value}",
                    rejected = rejected,
                )
            }
            val body = json.decodeFromString<JamendoTracksResponse>(response.bodyAsText())
            if (body.headers.status != "success" || body.headers.code != 0) {
                val reason = body.headers.errorMessage.ifBlank {
                    "Jamendo error ${body.headers.code}"
                }
                // The envelope does not separate "your client id is wrong"
                // from other failures with a field of its own, so the
                // message is what there is to go on.
                val rejected = reason.contains("client", ignoreCase = true)
                return@runCatching Fetch.Failed(reason, rejected = rejected)
            }
            Fetch.Ok(body.results)
        }.getOrElse {
            TrackLog.w(TAG, "Jamendo request failed: ${it.message}")
            Fetch.Failed(it.message ?: "Jamendo request failed", rejected = false)
        }
    }

    /**
     * Tracks matching [query] across title, artist, album and tags — the
     * API's free-text `search`, rather than `namesearch`, which only matches
     * the track name and would miss "artist title" queries entirely.
     * Empty when the catalogue has nothing, the id is unset, or the call
     * failed; the log says which.
     */
    suspend fun searchTracks(clientId: String, query: String, limit: Int): List<JamendoTrack> =
        when (val fetch = fetchTracks(clientId) {
            parameter("search", query)
            parameter("limit", limit.coerceIn(1, 200))
        }) {
            is Fetch.Ok -> fetch.tracks.filter { it.id.isNotBlank() && it.name.isNotBlank() }
            is Fetch.Failed -> {
                TrackLog.w(TAG, "Jamendo search failed: ${fetch.reason}")
                emptyList()
            }
        }

    /** One track by its numeric id, or null when the catalogue has no such id. */
    suspend fun track(clientId: String, trackId: String): JamendoTrack? =
        when (val fetch = fetchTracks(clientId) {
            parameter("id", trackId)
            parameter("limit", 1)
        }) {
            is Fetch.Ok -> fetch.tracks.firstOrNull { it.id == trackId }
                ?: fetch.tracks.firstOrNull()
            is Fetch.Failed -> {
                TrackLog.w(TAG, "Jamendo track $trackId failed: ${fetch.reason}")
                null
            }
        }

    /**
     * Whether the API answers and accepts [clientId] — the sources screen's
     * reachability line. A one-row popular-tracks call, because it exercises
     * the credential without depending on any particular track existing.
     */
    suspend fun probe(clientId: String): JamendoProbe =
        when (val fetch = fetchTracks(clientId) {
            parameter("order", "popularity_total")
            parameter("limit", 1)
        }) {
            is Fetch.Ok -> JamendoProbe.Ok
            is Fetch.Failed ->
                if (fetch.rejected) JamendoProbe.Rejected(fetch.reason)
                else JamendoProbe.Unreachable(fetch.reason)
        }
}
