package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.jamendo.JamendoProbe
import com.music.bitchord.data.jamendo.JamendoService
import com.music.bitchord.data.model.Song
import java.util.Locale

private const val TAG = "BitChord"

/**
 * Jamendo: a Creative Commons catalogue artists upload to themselves,
 * streamed free. Like Audius it answers a different question from YouTube's
 * — independent recordings rather than the major-label catalogue — so a
 * same-title track matching a queued song is a real way for this source to
 * be wrong, and it belongs behind the catalogue sources, opt-in.
 *
 * Unlike Audius it needs a credential: every API call carries a registered
 * `client_id` (free from devportal.jamendo.com). No key ships with the app;
 * [clientId] reads the user's own from wherever the coordinator stores it,
 * per call, so pasting one into settings takes effect without rebuilding
 * the source. Until one is set the source reports itself rejected rather
 * than unreachable — nothing is down, there is simply nothing to ask with —
 * and search and stream decline quietly instead of spending a request the
 * API is certain to refuse.
 */
class JamendoSource(
    override val config: SourceConfig,
    private val clientId: () -> String,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.JAMENDO
    override val displayName: String get() = config.label.ifBlank { SourceKind.JAMENDO.label }

    override suspend fun health(): SourceHealth {
        val id = clientId()
        if (id.isBlank()) return SourceHealth.Rejected("Jamendo client ID not set")
        return when (val probe = JamendoService.probe(id)) {
            JamendoProbe.Ok -> SourceHealth.Ok()
            is JamendoProbe.Rejected -> SourceHealth.Rejected(probe.reason)
            is JamendoProbe.Unreachable -> SourceHealth.Unreachable(probe.reason)
        }
    }

    /** [waitForAll] and [request] are moot: one catalogue, one rendition. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        val id = clientId()
        if (id.isBlank()) {
            TrackLog.w(TAG, "Jamendo search skipped: client ID not set")
            return emptyList()
        }
        TrackLog.d(TAG, "▶ Jamendo searchTracks() query=\"$query\" limit=$limit")
        val results = JamendoService.searchTracks(id, query, limit)
        TrackLog.d(TAG, "  ✓ Jamendo returned ${results.size} tracks" + results.take(5)
            .joinToString(prefix = ": ", separator = "; ") {
                "'${it.name}' by '${it.artistName}' ${it.duration}s id=${it.id}"
            }.takeIf { results.isNotEmpty() }.orEmpty())
        return results.map { raw ->
            Song(
                videoId = SourceRegistry.trackKey(config.id, raw.id),
                title = raw.name,
                artist = raw.artistName,
                albumName = raw.albumName.ifBlank { null },
                thumbnailUrl = raw.thumbnailUrl,
                durationText = raw.duration.takeIf { it > 0 }?.let { seconds ->
                    String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                },
                sourceQuality = "HIGH",
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        // The rendition asked for is 320kbps MP3; a lossless request is one
        // this source should decline rather than substitute for, exactly as
        // [StreamRequest.Lossless] asks. The resolver already skips
        // non-lossless kinds on that walk, so this is belt and braces for a
        // track queued straight from this source.
        if (request is StreamRequest.Lossless) return null
        val id = clientId()
        if (id.isBlank()) {
            TrackLog.w(TAG, "Jamendo stream skipped: client ID not set")
            return null
        }
        TrackLog.d(TAG, "▶ Jamendo stream() trackId=$trackId request=$request")
        val track = JamendoService.track(id, trackId)
        // `audio` is the streaming URL the catalogue itself hands out, so
        // the cache and downloads get range requests against the MP3 rather
        // than a redirect chain; `audiodownload` is the same recording
        // through the download endpoint, kept as the fallback for a row
        // that states one without the other.
        val url = track?.audio?.ifBlank { null }
            ?: track?.audiodownload?.ifBlank { null }
        if (url == null) {
            TrackLog.w(TAG, "  ✗ Jamendo had no stream URL for $trackId")
            return null
        }
        TrackLog.d(TAG, "  ✓ Jamendo ${url.take(96)}")
        return SourceStream(
            url = url,
            // `mp32` is Jamendo's 320kbps MP3 rendition, but a thin
            // original stays thin, so the rate is the tier asked for
            // rather than a measurement — see [StreamFormat.kbpsInferred].
            format = StreamFormat(codec = "mp3", kbps = 320, kbpsInferred = true),
            durationSec = track?.duration?.takeIf { it > 0 },
        )
    }
}
