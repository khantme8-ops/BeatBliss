package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.audius.AudiusService
import com.music.bitchord.data.model.Song
import java.util.Locale

private const val TAG = "BitChord"

/**
 * Audius: independent artists uploading their own recordings, streamed free
 * with no account. The catalogue is remixes, edits and originals rather than
 * the major-label catalogue, so it answers a different question from
 * YouTube's — which is also why it sits behind JioSaavn in the walk and is
 * off until the user opts in, like JioSaavn: a same-title remix matching a
 * queued track is a real way for this source to be wrong.
 */
class AudiusSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.AUDIUS
    override val displayName: String get() = config.label.ifBlank { SourceKind.AUDIUS.label }

    override suspend fun health(): SourceHealth =
        if (AudiusService.reachable()) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Unreachable("No Audius host answered")
        }

    /** [waitForAll] and [request] are moot: one catalogue, one rendition. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        TrackLog.d(TAG, "▶ Audius searchTracks() query=\"$query\" limit=$limit")
        val results = AudiusService.searchTracks(query, limit)
        TrackLog.d(TAG, "  ✓ Audius returned ${results.size} tracks" + results.take(5)
            .joinToString(prefix = ": ", separator = "; ") {
                "'${it.title}' by '${it.artistName}' ${it.duration}s id=${it.id}"
            }.takeIf { results.isNotEmpty() }.orEmpty())
        return results.map { raw ->
            Song(
                videoId = SourceRegistry.trackKey(config.id, raw.id),
                title = raw.title,
                artist = raw.artistName,
                thumbnailUrl = raw.thumbnailUrl,
                durationText = raw.duration.takeIf { it > 0 }?.let { seconds ->
                    String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                },
                sourceQuality = "HIGH",
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        // Audius serves one lossy rendition; a lossless request is one this
        // source should decline rather than substitute for, exactly as
        // [StreamRequest.Lossless] asks. The resolver already skips
        // non-lossless kinds on that walk, so this is belt and braces for a
        // track queued straight from this source.
        if (request is StreamRequest.Lossless) return null
        TrackLog.d(TAG, "▶ Audius stream() trackId=$trackId request=$request")
        val track = AudiusService.track(trackId)
        if (track != null && (!track.isStreamable || !track.isAvailable)) {
            TrackLog.w(TAG, "  ✗ Audius track $trackId is not streamable")
            return null
        }
        // The signed URL the catalogue itself hands out, so the cache and
        // downloads get range requests against the audio rather than a
        // redirect chain. The plain endpoint is the fallback when a host
        // answered the search but not the track lookup.
        val url = track?.stream?.url?.ifBlank { null }
            ?: AudiusService.streamEndpoint(trackId)
        TrackLog.d(TAG, "  ✓ Audius ${url.take(96)}")
        return SourceStream(
            url = url,
            // Audius transcodes uploads to 320kbps MP3 for streaming, but a
            // thin original stays thin, so the rate is the tier asked for
            // rather than a measurement — see [StreamFormat.kbpsInferred].
            format = StreamFormat(codec = "mp3", kbps = 320, kbpsInferred = true),
            durationSec = track?.duration?.takeIf { it > 0 },
        )
    }
}
