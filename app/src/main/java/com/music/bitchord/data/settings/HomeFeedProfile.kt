package com.music.bitchord.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.math.pow

/** Script/language family a search or a song title is written in. */
enum class FeedLanguage {
    MYANMAR, LATIN, DEVANAGARI, BENGALI, TAMIL, TELUGU, KANNADA, MALAYALAM,
    THAI, KOREAN, JAPANESE, CHINESE, ARABIC, CYRILLIC, OTHER,
}

/**
 * The dominant script of [text], by Unicode block. Latin covers English and
 * most romanised titles (including romanised Myanmar/Hindi), so it is kept
 * as its own family rather than guessed at further.
 */
fun detectFeedLanguage(text: String): FeedLanguage {
    val counts = mutableMapOf<FeedLanguage, Int>()
    for (ch in text) {
        val lang = when (ch.code) {
            in 0x1000..0x109F, in 0xA9E0..0xA9FF, in 0xAA60..0xAA7F -> FeedLanguage.MYANMAR
            in 0x0900..0x097F -> FeedLanguage.DEVANAGARI
            in 0x0980..0x09FF -> FeedLanguage.BENGALI
            in 0x0B80..0x0BFF -> FeedLanguage.TAMIL
            in 0x0C00..0x0C7F -> FeedLanguage.TELUGU
            in 0x0C80..0x0CFF -> FeedLanguage.KANNADA
            in 0x0D00..0x0D7F -> FeedLanguage.MALAYALAM
            in 0x0E00..0x0E7F -> FeedLanguage.THAI
            in 0xAC00..0xD7AF, in 0x1100..0x11FF -> FeedLanguage.KOREAN
            in 0x3040..0x30FF -> FeedLanguage.JAPANESE
            in 0x4E00..0x9FFF -> FeedLanguage.CHINESE
            in 0x0600..0x06FF, in 0x0750..0x077F -> FeedLanguage.ARABIC
            in 0x0400..0x04FF -> FeedLanguage.CYRILLIC
            in 0x0041..0x005A, in 0x0061..0x007A, in 0x00C0..0x024F -> FeedLanguage.LATIN
            else -> null
        }
        if (lang != null) counts[lang] = (counts[lang] ?: 0) + 1
    }
    return counts.maxByOrNull { it.value }?.key ?: FeedLanguage.OTHER
}

@Serializable
data class SearchSignal(
    val query: String,
    val language: String,
    val artist: String = "",
    val title: String = "",
    val atMs: Long,
    /** 1 for a submitted search, 2 for tapping a result. */
    val weight: Double,
)

/** What Home ranking knows about this listener, all from on-device signals. */
data class FeedProfile(
    /** Share of search weight per language, 0..1, sums to 1 when non-empty. */
    val languageShare: Map<FeedLanguage, Double> = emptyMap(),
    /** Normalised 0..1 affinity per lower-cased artist name. */
    val artistAffinity: Map<String, Double> = emptyMap(),
    /** Lower-cased words from searched queries/titles. */
    val terms: Set<String> = emptySet(),
) {
    val isCold: Boolean get() = languageShare.isEmpty() && artistAffinity.isEmpty()
}

/**
 * Learns from Search: what was typed, in which language/script, and which
 * result was tapped. Stored on device only, next to [SearchHistory], and
 * cleared with it. Feeds [com.music.bitchord.data.HomeRanker].
 */
object HomeFeedProfile {

    private const val MAX_SIGNALS = 100
    private const val KEY = "home_feed_signals"
    private const val HALF_LIFE_MS = 14.0 * 24 * 60 * 60 * 1000

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(SearchSignal.serializer())
    private var signals: List<SearchSignal> = emptyList()

    fun init(context: Context) {
        prefs = context.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
        signals = runCatching {
            json.decodeFromString(serializer, prefs.getString(KEY, null) ?: "[]")
        }.getOrDefault(emptyList())
    }

    fun recordQuery(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        add(SearchSignal(q, detectFeedLanguage(q).name, atMs = System.currentTimeMillis(), weight = 1.0))
    }

    fun recordClick(query: String, title: String, artist: String) {
        val q = query.trim()
        // The tapped result's own language counts too: a Latin query that
        // lands on a Myanmar song still says the listener wants Myanmar.
        val lang = detectFeedLanguage("$title $artist").takeIf { it != FeedLanguage.OTHER }
            ?: detectFeedLanguage(q)
        add(
            SearchSignal(
                query = q,
                language = lang.name,
                artist = artist.trim(),
                title = title.trim(),
                atMs = System.currentTimeMillis(),
                weight = 2.0,
            ),
        )
    }

    fun clear() {
        signals = emptyList()
        if (this::prefs.isInitialized) prefs.edit().remove(KEY).apply()
    }

    private fun add(signal: SearchSignal) {
        if (!this::prefs.isInitialized) return
        signals = (listOf(signal) + signals).take(MAX_SIGNALS)
        prefs.edit().putString(KEY, json.encodeToString(serializer, signals)).apply()
    }

    /** Recency-decayed profile; older searches fade with a 14-day half-life. */
    fun profile(nowMs: Long = System.currentTimeMillis()): FeedProfile {
        val langWeight = mutableMapOf<FeedLanguage, Double>()
        val artistWeight = mutableMapOf<String, Double>()
        val terms = mutableSetOf<String>()
        for (signal in signals) {
            val age = (nowMs - signal.atMs).coerceAtLeast(0L).toDouble()
            val decayed = signal.weight * 0.5.pow(age / HALF_LIFE_MS)
            val lang = runCatching { FeedLanguage.valueOf(signal.language) }
                .getOrDefault(FeedLanguage.OTHER)
            if (lang != FeedLanguage.OTHER) {
                langWeight[lang] = (langWeight[lang] ?: 0.0) + decayed
            }
            val artist = signal.artist.trim().lowercase()
            if (artist.isNotEmpty()) {
                artistWeight[artist] = (artistWeight[artist] ?: 0.0) + decayed
            }
            terms += wordsOf(signal.query) + wordsOf(signal.title)
        }
        // Existing search history (from before this profile existed) counts
        // lightly, newest first, so returning users are not cold.
        SearchHistory.recent.value.forEachIndexed { index, entity ->
            val w = 0.4 * 0.85.pow(index.toDouble())
            val lang = detectFeedLanguage("${entity.title} ${entity.subtitle}")
            if (lang != FeedLanguage.OTHER) {
                langWeight[lang] = (langWeight[lang] ?: 0.0) + w
            }
            val artist = entity.subtitle.substringBefore('·').trim().lowercase()
            if (artist.isNotEmpty()) {
                artistWeight[artist] = (artistWeight[artist] ?: 0.0) + w
            }
            terms += wordsOf(entity.title)
        }
        val langTotal = langWeight.values.sum()
        val artistMax = artistWeight.values.maxOrNull() ?: 0.0
        return FeedProfile(
            languageShare = if (langTotal > 0) {
                langWeight.mapValues { it.value / langTotal }
            } else {
                emptyMap()
            },
            artistAffinity = if (artistMax > 0) {
                artistWeight.mapValues { it.value / artistMax }
            } else {
                emptyMap()
            },
            terms = terms,
        )
    }

    private fun wordsOf(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 }
            .toSet()
}
