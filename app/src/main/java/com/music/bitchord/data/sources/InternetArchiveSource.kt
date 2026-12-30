package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.archive.InternetArchiveService
import com.music.bitchord.data.model.Song
import kotlin.math.roundToInt

private const val TAG = "BitChord"

/**
 * The Internet Archive: user uploads, 78rpm and live-music collections, and
 * a long tail of recordings no commercial catalogue carries, streamed free
 * with no account.
 *
 * It is also the least vouched-for catalogue here. `creator` is whatever the
 * uploader typed, an item titled as the song may hold a cover, a concert or
 * the whole album, and nothing states a runtime until the item is opened.
 * That makes it a source for finding music the other catalogues miss rather
 * than one to trust ahead of them — a same-title upload matching a queued
 * track is a real way for this source to be wrong, exactly as with Audius
 * and Openverse, and it belongs behind them in the walk and off until the
 * user opts in.
 */
class InternetArchiveSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.INTERNET_ARCHIVE
    override val displayName: String get() = config.label.ifBlank { SourceKind.INTERNET_ARCHIVE.label }

    override suspend fun health(): SourceHealth =
        if (InternetArchiveService.reachable()) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Unreachable("The Internet Archive did not answer")
        }

    /** [waitForAll] and [request] are moot: one catalogue, and the rendition is chosen when the item is opened. */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        // The Archive is searched by field, not by free text — see
        // [InternetArchiveService] — so the query has to be taken back
        // apart into the title and artist it was built from. With a target
        // that is known: the resolver asks "<title> <artist>" first and
        // "<title>" second, and stripping the artist back off the end
        // makes both questions the same fielded search, which the service
        // caches rather than asking twice. Without one, the search box's
        // text is read as a title, which is what people type into it.
        val artist = primaryArtist(target?.artist.orEmpty())
        val title = query.trim().let { text ->
            when {
                artist.isNotBlank() && text.endsWith(artist, ignoreCase = true) ->
                    text.dropLast(artist.length).trim()
                else -> text
            }
        }
        TrackLog.d(
            TAG,
            "▶ Internet Archive searchItems() title=\"$title\" artist=\"$artist\" limit=$limit",
        )
        val results = InternetArchiveService.searchItems(title, artist, limit)
        TrackLog.d(TAG, "  ✓ Internet Archive returned ${results.size} items" + results.take(5)
            .joinToString(prefix = ": ", separator = "; ") {
                "'${it.title}' by '${it.artistName}' downloads=${it.downloads} id=${it.identifier}"
            }.takeIf { results.isNotEmpty() }.orEmpty())
        return results.map { raw ->
            // An item may hold an album, and stream() will be handed only
            // the identifier. Remembering the title this row was found
            // under — the target's, when there is one, since that is the
            // track actually wanted — is what lets the file pick find that
            // track inside the item instead of taking its first file.
            InternetArchiveService.rememberWantedTitle(
                raw.identifier,
                target?.title?.takeIf { it.isNotBlank() } ?: raw.title,
            )
            Song(
                videoId = SourceRegistry.trackKey(config.id, raw.identifier),
                title = raw.title,
                artist = raw.artistName,
                thumbnailUrl = InternetArchiveService.thumbnailUrl(raw.identifier),
                // No duration: search does not state one for these items,
                // and the file that will play is not chosen until the item
                // is opened. A guessed runtime would be worse than none —
                // the matcher treats a stated length as evidence and would
                // rule the right recording out on a number nobody measured.
                durationText = null,
                // No tier is claimed, for the same reason Openverse claims
                // none: the item may hold anything from a 64kbps 78rpm
                // transfer to a 320kbps upload, and the row does not say
                // which until it is opened. "HIGH" would be a guess dressed
                // as a measurement.
                sourceQuality = null,
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        // Declined rather than substituted, exactly as [StreamRequest.Lossless]
        // asks. An item may well hold a FLAC, but nothing vouches for an
        // upload's provenance — a lossless container around a lossy
        // original is common here — so this source does not present itself
        // as bit-exact, and the service will not pick a lossless file even
        // for [StreamRequest.Best]. The resolver already skips non-lossless
        // kinds on that walk; this is belt and braces for a track queued
        // straight from this source.
        if (request is StreamRequest.Lossless) return null
        TrackLog.d(TAG, "▶ Internet Archive stream() trackId=$trackId request=$request")
        val maxKbps = (request as? StreamRequest.Capped)?.maxKbps
        val file = InternetArchiveService.streamFile(trackId, maxKbps)
        if (file == null) {
            TrackLog.w(TAG, "  ✗ Internet Archive item $trackId has no playable file")
            return null
        }
        val url = InternetArchiveService.downloadUrl(trackId, file.name)
        TrackLog.d(
            TAG,
            "  ✓ Internet Archive '${file.name}' [${file.format}] " +
                "${file.kbps ?: "?"}kbps ${file.lengthSec ?: "?"}s ${url.take(96)}",
        )
        return SourceStream(
            url = url,
            format = StreamFormat(
                codec = file.codec,
                kbps = file.kbps,
                // A VBR file's rate is arithmetic on its stated size and
                // length, not a stated rate — flagged so stats for nerds
                // measures the stream instead of repeating the division.
                kbpsInferred = file.kbpsInferred,
            ),
            // The chosen file's own stated length, which is the evidence
            // the upgrade path checks a substitute against before cutting
            // it into a track already playing. The search row could not
            // state one; this is where the item finally does.
            durationSec = file.lengthSec?.roundToInt()?.takeIf { it > 0 },
        )
    }

    /**
     * The first credited artist — who the Archive is most likely to file the
     * item under, and the name the resolver appended to the query.
     */
    private fun primaryArtist(artist: String): String =
        artist.split(ARTIST_SEPARATORS).firstOrNull()?.trim().orEmpty()

    private companion object {
        // Mirrors the separators TrackMatcher builds its queries with, so
        // the name stripped back off the query is the name it appended.
        val ARTIST_SEPARATORS = Regex(
            """\s*(?:[,/&;·|]|\band\b|\bx\b|\bvs\.?\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""",
            RegexOption.IGNORE_CASE,
        )
    }
}
