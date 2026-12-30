package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.openverse.OpenverseService
import java.util.Locale

private const val TAG = "BitChord"

/**
 * Openverse: the Creative Commons catalogue — Jamendo, Freesound, Wikimedia
 * Commons and their kin, indexed in one place and streamed from wherever
 * each file actually lives, with no account.
 *
 * This answers a different question from the commercial catalogues: the
 * recording a queued track names is almost never here, and what is here is
 * independent and openly licensed work that shares its title. That makes it
 * a source for finding music rather than for resolving a known track, and
 * one to keep behind the catalogues that hold the real recording — a
 * same-title CC track matching a queued song is a real way for this source
 * to be wrong, exactly as with Audius.
 *
 * Anonymous use is rate limited, so a throttled answer is an empty one, not
 * an error: the walk moves on and the allowance comes back on its own.
 */
class OpenverseSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.OPENVERSE
    override val displayName: String get() = config.label.ifBlank { SourceKind.OPENVERSE.label }

    override suspend fun health(): SourceHealth =
        if (OpenverseService.reachable()) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Unreachable("Openverse did not answer, or the anonymous limit is spent")
        }

    /** [waitForAll] and [request] are moot: one index, one file per row. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        TrackLog.d(TAG, "▶ Openverse searchTracks() query=\"$query\" limit=$limit")
        val results = OpenverseService.searchTracks(query, limit)
        TrackLog.d(TAG, "  ✓ Openverse returned ${results.size} tracks" + results.take(5)
            .joinToString(prefix = ": ", separator = "; ") {
                "'${it.title}' by '${it.artistName}' ${it.durationSec}s " +
                    "license=${it.license} id=${it.id}"
            }.takeIf { results.isNotEmpty() }.orEmpty())
        return results.map { raw ->
            Song(
                videoId = SourceRegistry.trackKey(config.id, raw.id),
                title = raw.title.orEmpty(),
                artist = raw.artistName,
                thumbnailUrl = raw.thumbnail?.ifBlank { null },
                durationText = raw.durationSec?.let { seconds ->
                    String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                },
                // No tier is claimed: the file is whatever the provider
                // holds, from a thin MP3 to a FLAC, and the row does not
                // say which until it is opened. "HIGH" would be a guess
                // dressed as a measurement.
                sourceQuality = null,
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        // Declined rather than substituted, exactly as [StreamRequest.Lossless]
        // asks. A given row may well be a FLAC, but nothing in the index
        // vouches for its provenance — a lossless container around a lossy
        // original is common in CC catalogues — so this source does not
        // present itself as bit-exact. The resolver already skips
        // non-lossless kinds on that walk; this is belt and braces for a
        // track queued straight from this source.
        if (request is StreamRequest.Lossless) return null
        TrackLog.d(TAG, "▶ Openverse stream() trackId=$trackId request=$request")
        // Re-resolved from the catalogue so a direct URL that moved since
        // the row was queued is found again; the service falls back to the
        // cached search row when the lookup is throttled or fails.
        val track = OpenverseService.track(trackId)
        val url = track?.streamUrl?.ifBlank { null }
        if (track == null || url == null) {
            TrackLog.w(TAG, "  ✗ Openverse has no stream URL for $trackId")
            return null
        }
        TrackLog.d(
            TAG,
            "  ✓ Openverse ${track.filetype ?: "?"} ${track.kbps ?: "?"}kbps " +
                "license=${track.license} ${url.take(96)}",
        )
        return SourceStream(
            url = url,
            // The codec the provider filed the row under, falling back to
            // the file extension when that looks like one; the rate only
            // when the provider stated one, and left unknown rather than
            // inferred when it didn't — an absent rate is information, a
            // guessed one is not.
            format = StreamFormat(
                codec = track.filetype?.lowercase(Locale.ROOT)?.ifBlank { null }
                    ?: url.substringBefore('?').substringAfterLast('.', "")
                        .lowercase(Locale.ROOT)
                        .takeIf { ext -> ext.length in 2..5 && ext.all { it.isLetterOrDigit() } },
                kbps = track.kbps,
            ),
            durationSec = track.durationSec,
        )
    }
}
