package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.radiobrowser.RadioBrowserService
import com.music.bitchord.data.radiobrowser.RadioStation
import io.ktor.http.HttpHeaders

private const val TAG = "BitChord"

/**
 * Radio Browser: live radio stations from the community directory at
 * radio-browser.info, streamed free with no account.
 *
 * This source is a deliberate mismatch with [MusicSource], and it is worth
 * being plain about where: a station is not a track. It has no duration,
 * no artist and no renditions — it is whatever is on air right now. So the
 * mapping is honest rather than flattering:
 *
 *  - a station row's title is the station's name, its byline is
 *    country/tags, its artwork is the station favicon, and its
 *    `durationText` is null because there is no duration to state;
 *  - [stream] hands back the station's one live URL (HLS playlist or
 *    progressive Icecast/Shoutcast stream, whichever the station runs)
 *    with `durationSec = null`, and declines [StreamRequest.Lossless]:
 *    even the rare FLAC station is a broadcast, not a bit-exact copy of a
 *    master anyone asked for.
 *
 * The one place this mismatch could actually hurt is queued-track
 * resolution, where a station row must never be mistaken for the recording
 * a queue entry names. Two things stand in the way, and only one of them
 * is load-bearing. The weak one: [TrackMatcher] duration matching gets no
 * evidence from a null `durationText` — but unknown duration scores 0
 * there, it is not a veto, and a station named after a song with the
 * artist in its tags could in principle score on title/artist alone. So
 * the load-bearing one is explicit: when [search] is called with a
 * [TrackMatcher.Target] — a known track being looked for, as opposed to
 * the user typing in the search box — this source returns nothing. A live
 * station can never be that recording, and saying so is cheaper than
 * hoping the matcher keeps saying it for us.
 */
class RadioBrowserSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.RADIO_BROWSER
    override val displayName: String get() = config.label.ifBlank { SourceKind.RADIO_BROWSER.label }

    override suspend fun health(): SourceHealth =
        if (RadioBrowserService.reachable()) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Unreachable("No Radio Browser mirror answered")
        }

    /**
     * Stations matching [query] by name, most-clicked first.
     *
     * [waitForAll] is moot — one directory, walked mirror by mirror until
     * one answers. A [request] of [StreamRequest.Lossless] and any
     * non-null [target] both get an empty answer, for the reasons in the
     * class doc: this source has no lossless rendition and no recordings.
     */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        if (target != null || request is StreamRequest.Lossless) return emptyList()
        TrackLog.d(TAG, "▶ Radio Browser searchStations() query=\"$query\" limit=$limit")
        val results = RadioBrowserService.searchStations(query, limit)
        TrackLog.d(TAG, "  ✓ Radio Browser returned ${results.size} stations" + results.take(5)
            .joinToString(prefix = ": ", separator = "; ") {
                "'${it.name.trim()}' ${it.codec} ${it.bitrate}kbps uuid=${it.stationUuid}"
            }.takeIf { results.isNotEmpty() }.orEmpty())
        return results.map { station ->
            Song(
                videoId = SourceRegistry.trackKey(config.id, station.stationUuid),
                title = station.name.trim(),
                artist = station.byline(),
                thumbnailUrl = station.favicon.trim()
                    .takeIf { it.startsWith("http://") || it.startsWith("https://") },
                // Live radio has no duration to state; inventing one would
                // also give TrackMatcher something false to match against.
                durationText = null,
                sourceQuality = station.qualityTier(),
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        // A broadcast is never the bit-exact copy Lossless asks for, so
        // decline rather than substitute — exactly as AudiusSource does.
        // The resolver already skips non-lossless kinds on that walk; this
        // covers a station queued straight from this source.
        if (request is StreamRequest.Lossless) return null
        TrackLog.d(TAG, "▶ Radio Browser stream() stationUuid=$trackId request=$request")
        val station = RadioBrowserService.station(trackId)
        if (station == null || station.streamUrl.isBlank()) {
            TrackLog.w(TAG, "  ✗ Radio Browser station $trackId not found")
            return null
        }
        TrackLog.d(
            TAG,
            "  ✓ Radio Browser '${station.name.trim()}' ${station.codec} " +
                "${station.bitrate}kbps hls=${station.isHls} ${station.streamUrl.take(96)}",
        )
        return SourceStream(
            url = station.streamUrl,
            // The codec/bitrate the directory's checker measured, stated
            // as-is: kbps is null when the checker could not tell (0 in
            // the directory), never inferred from the tier asked for.
            // A Capped request gets this same single rendition — a station
            // broadcasts at one rate and there is no transcode to ask for —
            // which is why the measured kbps travels with the stream: the
            // caller can see what it is paying for.
            format = StreamFormat(
                codec = station.normalizedCodec,
                kbps = station.bitrate.takeIf { it > 0 },
            ),
            // Some station servers refuse unknown agents; naming the app
            // is also what the directory's own rules ask of clients.
            headers = mapOf(HttpHeaders.UserAgent to RadioBrowserService.USER_AGENT),
            // Live: no duration exists, and claiming one would let the
            // quality-upgrade duration check compare against fiction.
            durationSec = null,
        )
    }

    /** "United Kingdom · pop, dance" — country and tags, or just "Live radio". */
    private fun RadioStation.byline(): String {
        val parts = listOfNotNull(
            country.trim().ifBlank { countryCode.trim() }.ifBlank { null },
            tagList().joinToString(", ").ifBlank { null },
        )
        return if (parts.isEmpty()) "Live radio" else "Live radio · " + parts.joinToString(" · ")
    }

    /**
     * The row tier in [Song.sourceQuality]'s LOSSLESS/HIGH/LOW vocabulary,
     * from the measured bitrate. Never LOSSLESS, even for a FLAC station:
     * that tier is a claim about a recording, and this is a broadcast.
     * An unmeasured bitrate (0) tiers LOW rather than HIGH on no evidence.
     */
    private fun RadioStation.qualityTier(): String =
        if (bitrate >= 128 || normalizedCodec == "flac") "HIGH" else "LOW"
}
