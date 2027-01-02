package com.music.bitchord.data.archive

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale
import kotlin.math.roundToInt

/** One Internet Archive item as advancedsearch states it. An item is not a track — see [InternetArchiveService]. */
data class ArchiveItem(
    val identifier: String,
    val title: String,
    /** The `creator` field, which is whoever the uploader said it was — often the artist, sometimes the uploader. */
    val creator: String = "",
    val downloads: Int? = null,
) {
    val artistName: String get() = creator.ifBlank { "Unknown Artist" }
}

/**
 * One file inside an item, as `/metadata/{id}` states it.
 *
 * [lengthSec] and [sizeBytes] arrive as strings when they arrive at all, and
 * `length` is occasionally an `m:ss` clock rather than decimal seconds, so
 * both are parsed here rather than trusted to a serializer: a field that
 * changes shape between items must cost that field, not the whole item.
 */
data class ArchiveFile(
    val name: String,
    /** The Archive's own format name: `VBR MP3`, `128Kbps MP3`, `Ogg Vorbis`, `MPEG-4 Audio`, … */
    val format: String? = null,
    val lengthSec: Double? = null,
    val sizeBytes: Long? = null,
    /** The track title from the file's own tags, when the Archive extracted one. */
    val title: String? = null,
    val track: String? = null,
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    /** Container/codec in [StreamFormat][com.music.bitchord.data.sources.StreamFormat]'s vocabulary. */
    val codec: String?
        get() = when (extension) {
            "mp3" -> "mp3"
            "ogg", "oga" -> "vorbis"
            // The container, not a claim about AAC inside it — the same
            // choice JioSaavn makes with `mp4`.
            "m4a", "mp4" -> "m4a"
            "opus" -> "opus"
            "aac" -> "aac"
            else -> null
        }

    /** The rate the format name itself states (`128Kbps MP3`), when it states one. */
    val statedKbps: Int?
        get() = format?.let { STATED_KBPS.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /**
     * The rate implied by the stated size over the stated length.
     *
     * This is how a `VBR MP3` gets a number at all — the format name carries
     * none — and it is arithmetic on two stated facts rather than a guess,
     * but it is still flagged inferred wherever it is handed on, because the
     * length it divides by is itself rounded by whoever uploaded the file.
     */
    val estimatedKbps: Int?
        get() {
            val size = sizeBytes?.takeIf { it > 0 } ?: return null
            val length = lengthSec?.takeIf { it > 0 } ?: return null
            return (size * 8.0 / length / 1000.0).roundToInt().takeIf { it in 16..512 }
        }

    val kbps: Int? get() = statedKbps ?: estimatedKbps

    /** True when [kbps] was derived rather than stated — see [estimatedKbps]. */
    val kbpsInferred: Boolean get() = statedKbps == null && estimatedKbps != null

    private companion object {
        val STATED_KBPS = Regex("""(\d+)\s*kbps""", RegexOption.IGNORE_CASE)
    }
}

/** An item opened up: what it calls itself, and every file in it. */
data class ArchiveMetadata(
    val identifier: String,
    val title: String = "",
    val creator: String = "",
    val files: List<ArchiveFile> = emptyList(),
)

/**
 * The Internet Archive's public audio catalogue: no key, no account, just a
 * User-Agent that says who is asking, which is the etiquette the Archive
 * asks automated clients to observe.
 *
 * The shape that drives everything here is that **an item is not a track**.
 * Search answers with items — an upload, an album, a concert — and only
 * `/metadata/{id}` says which files are inside. A single-song upload holds
 * that song as a VBR MP3 with an Ogg derivative beside it; an album upload
 * holds every track, each with its own derivatives. So search can only hand
 * back the item, and [streamFile] has to decide which file in it the row
 * meant. It does that from the title the row was found under (remembered by
 * [rememberWantedTitle] during search, because `stream()` is later handed a
 * bare identifier) and falls back to the item's first track when nothing
 * matches — which is the right answer for a single-song upload and a guess
 * for an album whose row named the album rather than a track.
 *
 * Two things the live API taught, both verified against it rather than
 * assumed from the documentation:
 *  - `mediatype=audio` as its own parameter is a 400. The restriction has
 *    to live inside `q` as `mediatype:audio`.
 *  - A free-text `q` searches descriptions and reviews too, so
 *    `imagine john lennon` answers with hundreds of items led by a VOA news
 *    broadcast. Fielded `title:(…) AND creator:(…)` answers with the
 *    recordings. Search here is therefore always fielded, and a search-box
 *    query is read as a title.
 */
object InternetArchiveService {
    private const val TAG = "BitChord"
    private const val BASE = "https://archive.org"
    private const val USER_AGENT =
        "BeatBliss (Android; +https://hein-min-khant.github.io/BeatBliss/)"

    /** Long enough for a search-then-play to reuse what search learned, short enough to stay honest. */
    private const val METADATA_CACHE_MS = 5 * 60 * 1000L
    private const val SEARCH_CACHE_MS = 60 * 1000L
    private const val MAX_CACHED_METADATA = 64
    private const val MAX_CACHED_SEARCHES = 32
    private const val MAX_WANTED_TITLES = 256

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // Same shape as AudiusService: the app's transport, so the proxy
    // selector applies, and timeouts short enough that a slow Archive costs
    // seconds rather than the track. A little longer than Audius gets,
    // because advancedsearch over the whole catalogue is the slower answer.
    private val client by lazy {
        HttpClient(OkHttp) {
            engine { preconfigured = Http.transportClient }
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 10_000
            }
            expectSuccess = false
        }
    }

    private class Cached<T>(val value: T, val atMs: Long)

    private val cacheLock = Any()
    private val metadataCache = LinkedHashMap<String, Cached<ArchiveMetadata>>(16, 0.75f, true)
    private val searchCache = LinkedHashMap<String, Cached<List<ArchiveItem>>>(16, 0.75f, true)

    /**
     * Which title each identifier was found under, for [streamFile]'s pick.
     *
     * Bounded and dropped wholesale by age of use rather than expired: a
     * stale title only ever costs the file pick its hint, and the pick has
     * a fallback for exactly that.
     */
    private val wantedTitles = LinkedHashMap<String, String>(16, 0.75f, true)

    fun rememberWantedTitle(identifier: String, title: String) {
        if (identifier.isBlank() || title.isBlank()) return
        synchronized(cacheLock) {
            wantedTitles[identifier] = title
            while (wantedTitles.size > MAX_WANTED_TITLES) {
                wantedTitles.remove(wantedTitles.keys.first())
            }
        }
    }

    /**
     * Items whose title (and, when given, creator) match, most-downloaded
     * first, or empty when nothing matched or the Archive did not answer.
     *
     * Creator is tried first and dropped on a miss, because the field is
     * uploader-asserted: plenty of real recordings are filed under the
     * uploader's name or nobody, and insisting on the artist would write
     * those off as missing. The title-only answer is noisier — covers and
     * same-title uploads — and telling those apart is the matcher's job,
     * with the creator on each row as its evidence.
     *
     * Downloads order rather than relevance: within a fielded title match,
     * the upload everybody actually took is a better first row than the one
     * Solr scored highest, which is routinely a cover with the title spelled
     * most exactly.
     */
    suspend fun searchItems(title: String, artist: String, limit: Int): List<ArchiveItem> {
        val cleanTitle = solrTerms(title)
        if (cleanTitle.isBlank()) return emptyList()
        val cleanArtist = solrTerms(artist)
        val rows = limit.coerceIn(1, 50)
        val cacheKey = "$cleanTitle|$cleanArtist|$rows"

        synchronized(cacheLock) {
            searchCache[cacheKey]
                ?.takeIf { System.currentTimeMillis() - it.atMs < SEARCH_CACHE_MS }
                ?.let { return it.value }
        }

        val queries = buildList {
            if (cleanArtist.isNotBlank()) {
                add("(title:($cleanTitle) AND creator:($cleanArtist)) AND mediatype:audio")
            }
            add("(title:($cleanTitle)) AND mediatype:audio")
        }
        var answered: List<ArchiveItem>? = null
        for (query in queries) {
            // Null is "the Archive did not answer", which a second, wider
            // question will not fix; empty is "answered, nothing there",
            // which is exactly when widening is worth it.
            val results = advancedSearch(query, rows) ?: break
            answered = results
            if (results.isNotEmpty()) break
        }
        val items = answered ?: return emptyList()
        synchronized(cacheLock) {
            searchCache[cacheKey] = Cached(items, System.currentTimeMillis())
            while (searchCache.size > MAX_CACHED_SEARCHES) {
                searchCache.remove(searchCache.keys.first())
            }
        }
        return items
    }

    /** One item opened up, or null when the Archive has no such item or did not answer. */
    suspend fun metadata(identifier: String): ArchiveMetadata? {
        if (identifier.isBlank()) return null
        synchronized(cacheLock) {
            metadataCache[identifier]
                ?.takeIf { System.currentTimeMillis() - it.atMs < METADATA_CACHE_MS }
                ?.let { return it.value }
        }
        val root = getJson("$BASE/metadata/${encodeSegment(identifier)}") ?: return null
        val meta = root["metadata"] as? JsonObject
        val files = (root["files"] as? JsonArray).orEmpty().mapNotNull { element ->
            val file = element as? JsonObject ?: return@mapNotNull null
            val name = file.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ArchiveFile(
                name = name,
                format = file.text("format"),
                lengthSec = parseLength(file.text("length")),
                sizeBytes = file.text("size")?.toLongOrNull()
                    ?: file.text("size")?.toDoubleOrNull()?.toLong(),
                title = file.text("title"),
                track = file.text("track"),
            )
        }
        // An identifier the Archive does not hold answers with an empty
        // object rather than a 404, so "no metadata and no files" is the
        // not-found shape — and it is not cached, because an item can be
        // uploaded after the question was first asked.
        if (meta == null && files.isEmpty()) {
            TrackLog.w(TAG, "Internet Archive has no item $identifier")
            return null
        }
        val metadata = ArchiveMetadata(
            identifier = meta?.text("identifier")?.ifBlank { null } ?: identifier,
            title = meta?.text("title").orEmpty(),
            creator = meta?.text("creator").orEmpty(),
            files = files,
        )
        synchronized(cacheLock) {
            metadataCache[identifier] = Cached(metadata, System.currentTimeMillis())
            while (metadataCache.size > MAX_CACHED_METADATA) {
                metadataCache.remove(metadataCache.keys.first())
            }
        }
        return metadata
    }

    /**
     * The file in [identifier] that should play, or null when the item holds
     * nothing this source will serve.
     *
     * [maxKbps] is a ceiling the caller is paying for, not a target: the
     * best rendition at or under it wins, and only when every rendition is
     * over it does the thinnest one play anyway — a track over budget beats
     * a track that does not play, which is the same trade Audius makes by
     * ignoring the cap entirely. The Archive usually holds several
     * renditions of one recording, so here the cap can actually be honoured
     * most of the time.
     */
    suspend fun streamFile(identifier: String, maxKbps: Int?): ArchiveFile? {
        val metadata = metadata(identifier) ?: return null
        val wanted = synchronized(cacheLock) { wantedTitles[identifier] }
            ?: metadata.title.ifBlank { null }
        val picked = pickFile(metadata.files, wanted, maxKbps)
        if (picked == null) {
            TrackLog.w(
                TAG,
                "  ✗ Internet Archive item $identifier holds no playable audio " +
                    "(${metadata.files.size} files: " +
                    metadata.files.take(6).joinToString { "${it.name} [${it.format}]" } + ")",
            )
        }
        return picked
    }

    /** The item's cover as the Archive serves it, or its tile when it has none. */
    fun thumbnailUrl(identifier: String): String =
        "$BASE/services/img/${encodeSegment(identifier)}"

    /**
     * Where a file actually streams from. The Archive answers this with a
     * redirect to whichever node holds the item; the player and the cache
     * both follow it, and range requests survive it, so the stable address
     * is the one worth handing out rather than a node name that can move.
     */
    fun downloadUrl(identifier: String, fileName: String): String =
        "$BASE/download/${encodeSegment(identifier)}/${encodeSegment(fileName)}"

    /** Whether the Archive answers at all — the sources screen's reachability line. */
    suspend fun reachable(): Boolean = advancedSearch("mediatype:audio", 1) != null

    // ── Asking ──────────────────────────────────────────────────────────

    /**
     * One advancedsearch question. Null when the Archive did not answer —
     * a distinction [searchItems] needs, because "nothing matched" and
     * "nobody answered" call for opposite next steps.
     */
    private suspend fun advancedSearch(query: String, rows: Int): List<ArchiveItem>? {
        val root = runCatching {
            val response = client.get("$BASE/advancedsearch.php") {
                parameter("q", query)
                parameter("fl[]", "identifier")
                parameter("fl[]", "title")
                parameter("fl[]", "creator")
                parameter("fl[]", "downloads")
                parameter("rows", rows)
                parameter("sort[]", "downloads desc")
                parameter("output", "json")
                headers.append(HttpHeaders.Accept, "application/json")
                headers.append(HttpHeaders.UserAgent, USER_AGENT)
            }
            if (response.status != HttpStatusCode.OK) {
                TrackLog.w(TAG, "Internet Archive search failed: HTTP ${response.status.value}")
                return null
            }
            json.parseToJsonElement(response.bodyAsText()) as? JsonObject
        }.getOrElse {
            TrackLog.w(TAG, "Internet Archive search failed: ${it.message}")
            return null
        } ?: return null
        root.text("error")?.let {
            TrackLog.w(TAG, "Internet Archive search rejected: $it")
            return null
        }
        val docs = ((root["response"] as? JsonObject)?.get("docs") as? JsonArray).orEmpty()
        return docs.mapNotNull { element ->
            val doc = element as? JsonObject ?: return@mapNotNull null
            val identifier = doc.text("identifier")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = doc.text("title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ArchiveItem(
                identifier = identifier,
                title = title,
                creator = doc.text("creator").orEmpty(),
                downloads = doc.text("downloads")?.toIntOrNull(),
            )
        }.distinctBy { it.identifier }
    }

    private suspend fun getJson(url: String): JsonObject? = runCatching {
        val response = client.get(url) {
            headers.append(HttpHeaders.Accept, "application/json")
            headers.append(HttpHeaders.UserAgent, USER_AGENT)
        }
        if (response.status != HttpStatusCode.OK) {
            TrackLog.w(TAG, "Internet Archive $url failed: HTTP ${response.status.value}")
            return null
        }
        json.parseToJsonElement(response.bodyAsText()) as? JsonObject
    }.getOrElse {
        TrackLog.w(TAG, "Internet Archive $url failed: ${it.message}")
        null
    }

    /**
     * A field as text, whatever shape the Archive filed it in.
     *
     * `creator` is a string on one item and an array of strings on the next,
     * and `downloads` is a number where `length` is a string. Reading every
     * field through here means a shape change costs that field rather than
     * throwing away the item — and joining an array of creators keeps every
     * credited name available to the matcher's shared-artist check.
     */
    private fun JsonObject.text(field: String): String? = when (val value = this[field]) {
        is JsonPrimitive -> value.contentOrNull
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .filter { it.isNotBlank() }
            .joinToString(", ")
            .ifBlank { null }
        else -> null
    }

    /** `211.42`, or the `3:31` clock some collections file instead. */
    private fun parseLength(raw: String?): Double? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        text.toDoubleOrNull()?.let { return it.takeIf { seconds -> seconds > 0 } }
        val parts = text.split(":").map { it.trim().toDoubleOrNull() ?: return null }
        if (parts.size !in 2..3) return null
        return parts.fold(0.0) { total, part -> total * 60 + part }.takeIf { it > 0 }
    }

    /**
     * Title/artist text with Solr's own punctuation taken out.
     *
     * A title carrying `(Remastered)` or `AC/DC` handed over verbatim is a
     * query-syntax error or a different question; the words are what the
     * fielded search matches on anyway.
     */
    private fun solrTerms(text: String): String =
        text.replace(Regex("""[+\-&|!(){}[\]^"~*?:\\/]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    /** One URL path segment, percent-encoded — file names here carry spaces, brackets and worse. */
    private fun encodeSegment(segment: String): String {
        val out = StringBuilder()
        for (byte in segment.toByteArray(Charsets.UTF_8)) {
            val char = byte.toInt().toChar()
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char == '-' || char == '.' || char == '_' || char == '~'
            ) {
                out.append(char)
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", byte.toInt() and 0xFF))
            }
        }
        return out.toString()
    }

    // ── Picking the file ────────────────────────────────────────────────

    /** A playable file and how much it is wanted, low [tier] first. */
    private class Candidate(val file: ArchiveFile, val tier: Int) {
        /** For ordering inside a tier; an unstated rate sorts as a middling one, not as zero. */
        val sortKbps: Int get() = file.kbps ?: UNKNOWN_KBPS
    }

    /**
     * Which recording in the item, then which rendition of it.
     *
     * The order of those two questions is the whole point. Picking the best
     * format across the whole item — the obvious implementation — plays
     * whichever track of an album happens to hold the fattest MP3, under the
     * title of the track that was asked for. So files are first grouped
     * into recordings by name stem (an original and its derivatives share
     * one), the group the wanted title names is chosen, and only inside
     * that group does format preference apply.
     */
    private fun pickFile(
        files: List<ArchiveFile>,
        wantedTitle: String?,
        maxKbps: Int?,
    ): ArchiveFile? {
        val candidates = files.mapNotNull { file -> candidateOf(file) }
        if (candidates.isEmpty()) return null

        val groups = LinkedHashMap<String, MutableList<Candidate>>()
        for (candidate in candidates) {
            groups.getOrPut(stemOf(candidate.file.name)) { mutableListOf() } += candidate
        }
        // File order is upload order, which for an album is usually track
        // order; an explicit track number, when the tags carry one, is the
        // better witness and wins where the two disagree.
        val ordered = groups.values.sortedWith(
            compareBy(
                { group: List<Candidate> -> group.mapNotNull { trackNumberOf(it.file) }.minOrNull() ?: Int.MAX_VALUE },
                { group: List<Candidate> -> candidates.indexOf(group.first()) },
            ),
        )
        val wantedWords = wordsOf(wantedTitle.orEmpty())
        val group = if (wantedWords.isEmpty()) {
            ordered.first()
        } else {
            // The group whose name covers the most of the wanted title.
            // Half coverage is the bar: below it the resemblance is a shared
            // word, not the same track, and the first track is the honester
            // guess. Ties go to the more specific name, then to track order.
            ordered
                .map { group -> group to titleScore(group, wantedWords) }
                .filter { (_, score) -> score >= 0.5 }
                .sortedWith(
                    compareByDescending<Pair<List<Candidate>, Double>> { it.second }
                        .thenBy { (group, _) -> group.minOf { wordsOf(it.file.title ?: it.file.name).size } }
                        .thenBy { (group, _) -> ordered.indexOf(group) },
                )
                .firstOrNull()?.first ?: ordered.first()
        }

        val ranked = group.sortedWith(
            compareBy<Candidate> { it.tier }.thenByDescending { it.sortKbps },
        )
        if (maxKbps == null) return ranked.first().file
        return ranked.firstOrNull { it.sortKbps <= maxKbps }?.file
            ?: ranked.minWithOrNull(
                compareBy<Candidate> { it.sortKbps }.thenBy { it.tier },
            )?.file
    }

    /**
     * Whether a file is one this source will serve, and at what preference.
     *
     * Lossless files are refused outright, not merely ranked last. The
     * Archive almost always derives a VBR MP3 and an Ogg from a FLAC
     * original, so the lossy copy exists; serving the FLAC itself would
     * present this source as bit-exact when nothing vouches for the
     * upload's provenance — a lossless container around a lossy original is
     * common in user uploads — and would do it at album-file sizes. That is
     * the same refusal [StreamRequest.Lossless][com.music.bitchord.data.sources.StreamRequest.Lossless]
     * gets, applied to the file list.
     */
    private fun candidateOf(file: ArchiveFile): Candidate? {
        val format = file.format.orEmpty().lowercase(Locale.ROOT)
        if (file.extension in LOSSLESS_EXTENSIONS) return null
        if (LOSSLESS_FORMAT_WORDS.any { it in format }) return null
        val tier = when (file.extension) {
            "mp3" -> when {
                "vbr" in format -> TIER_MP3_GOOD
                (file.kbps ?: 0) >= 128 -> TIER_MP3_GOOD
                file.kbps == null -> TIER_MP3_UNKNOWN
                else -> TIER_MP3_THIN
            }
            // An `.mp4` is only audio when the Archive says so; the same
            // extension on a video item is a film.
            "m4a" -> TIER_M4A
            "mp4" -> if ("audio" in format) TIER_M4A else return null
            "ogg", "oga", "opus", "aac" -> TIER_OGG
            else -> return null
        }
        return Candidate(file, tier)
    }

    /** How much of the wanted title a group's names cover, 0.0–1.0. */
    private fun titleScore(group: List<Candidate>, wantedWords: Set<String>): Double {
        val covered = group.maxOf { candidate ->
            val words = wordsOf(candidate.file.title.orEmpty()) + wordsOf(candidate.file.name)
            wantedWords.count { it in words }
        }
        return covered.toDouble() / wantedWords.size
    }

    private fun wordsOf(text: String): Set<String> =
        text.lowercase(Locale.ROOT)
            .split(Regex("""[^\p{L}\p{N}]+"""))
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * The recording a file belongs to, as its name stem.
     *
     * Derivatives are named after their original with a rendition suffix —
     * `song_vbr.mp3`, `song_64kb.mp3` beside `song.ogg` — so the suffix
     * comes off before grouping, or one recording reads as three.
     */
    private fun stemOf(name: String): String =
        name.substringBeforeLast('.')
            .lowercase(Locale.ROOT)
            .replace(Regex("""[_\-](vbr|\d+kb|\d+kbps)$"""), "")
            .trim()

    private fun trackNumberOf(file: ArchiveFile): Int? =
        file.track?.trim()?.substringBefore('/')?.toIntOrNull()
            ?: Regex("""^\s*(\d{1,3})[\s._\-]""").find(file.name)?.groupValues?.get(1)?.toIntOrNull()

    private const val TIER_MP3_GOOD = 0
    private const val TIER_M4A = 1
    private const val TIER_OGG = 2
    private const val TIER_MP3_UNKNOWN = 3
    private const val TIER_MP3_THIN = 4
    private const val UNKNOWN_KBPS = 160

    private val LOSSLESS_EXTENSIONS = setOf("flac", "wav", "wave", "aiff", "aif", "ape", "wv", "shn", "dsf", "dff")
    private val LOSSLESS_FORMAT_WORDS = listOf("flac", "lossless", "wave", "aiff", "shorten")
}
