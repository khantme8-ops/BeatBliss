package com.music.bitchord.data

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.settings.FeedProfile
import com.music.bitchord.data.settings.detectFeedLanguage
import kotlin.math.log10
import kotlin.math.min

/**
 * Ranks Home shelves and the items inside them: famous artists' hit songs
 * first, bent toward the languages and artists this listener searches for
 * (see [com.music.bitchord.data.settings.HomeFeedProfile]).
 *
 * Item score, roughly:
 *  - chart shelf origin +35, falling with chart position — hits first
 *  - stated views/plays, log-scaled, up to +28
 *  - artist fame: how often the artist appears across all shelves, up to +20
 *  - language match: share of the listener's searches in that language × 40
 *  - artist affinity from searches/taps × 35, searched words in title +10
 *  - original position up to +10, so YouTube's own order still counts
 *  - music videos −3 (songs before videos)
 * Cold start (no searches yet) is therefore charts/hits first, then the
 * feed's own order. A diversity pass then stops one artist filling a shelf.
 */
object HomeRanker {

    fun rank(shelves: List<HomeShelf>, profile: FeedProfile): List<HomeShelf> {
        if (shelves.isEmpty()) return shelves
        val artistFreq = mutableMapOf<String, Int>()
        for (shelf in shelves) {
            for (item in shelf.items) {
                artistOf(item)?.let { artistFreq[it] = (artistFreq[it] ?: 0) + 1 }
            }
        }
        val ranked = shelves.map { shelf ->
            val scored = shelf.items.mapIndexed { index, item ->
                item to itemScore(shelf, item, index, artistFreq, profile)
            }
            shelf.copy(items = diversify(scored)) to shelfScore(shelf, scored)
        }
        // Greedy shelf order with a penalty for repeating the same lead
        // artist shelf after shelf, so the feed does not turn monotonous.
        val out = mutableListOf<HomeShelf>()
        val remaining = ranked.toMutableList()
        val leadArtists = mutableMapOf<String, Int>()
        while (remaining.isNotEmpty()) {
            val next = remaining.maxByOrNull { (shelf, score) ->
                val lead = shelf.items.firstOrNull()?.let { artistOf(it) }
                score - 10.0 * (lead?.let { leadArtists[it] } ?: 0)
            } ?: break
            remaining.remove(next)
            out += next.first
            next.first.items.firstOrNull()?.let { artistOf(it) }?.let {
                leadArtists[it] = (leadArtists[it] ?: 0) + 1
            }
        }
        return out
    }

    private fun shelfScore(shelf: HomeShelf, scored: List<Pair<ShelfItem, Double>>): Double {
        val top = scored.map { it.second }.sortedDescending().take(5)
        val avg = if (top.isEmpty()) 0.0 else top.average()
        return avg + shelfKindBonus(shelf.title)
    }

    private fun shelfKindBonus(title: String): Double {
        val t = title.lowercase()
        return when {
            listOf("chart", "top songs", "top artists", "top albums", "trending", "hit")
                .any { it in t } -> 30.0
            listOf("quick picks", "listen again", "recently", "mixed for you", "supermix")
                .any { it in t } -> 18.0
            listOf("new release", "new album", "new single").any { it in t } -> 12.0
            listOf("radio", "mix").any { it in t } -> 8.0
            else -> 0.0
        }
    }

    private fun isChartShelf(title: String): Boolean {
        val t = title.lowercase()
        return listOf("chart", "top songs", "top artists", "top albums", "trending")
            .any { it in t }
    }

    private fun itemScore(
        shelf: HomeShelf,
        item: ShelfItem,
        index: Int,
        artistFreq: Map<String, Int>,
        profile: FeedProfile,
    ): Double {
        var score = (10.0 - index * 0.5).coerceAtLeast(0.0)
        if (isChartShelf(shelf.title)) score += (35.0 - index * 0.8).coerceAtLeast(12.0)
        viewsOf(item)?.let { views ->
            score += min(28.0, log10(views.toDouble() + 1.0) * 4.0)
        }
        val artist = artistOf(item)
        if (artist != null) {
            score += min(artistFreq[artist] ?: 0, 8) * 2.5
            score += (profile.artistAffinity[artist] ?: 0.0) * 35.0
        }
        val lang = detectFeedLanguage("${item.title} ${item.subtitle}")
        score += (profile.languageShare[lang] ?: 0.0) * 40.0
        if (profile.terms.isNotEmpty()) {
            val words = "${item.title} ${item.subtitle}".lowercase()
                .split(Regex("[^\\p{L}\\p{N}]+")).toSet()
            score += min(10.0, words.count { it in profile.terms } * 5.0)
        }
        if (item.isVideo) score -= 3.0
        if (item.videoId == null && item.browseId != null) score -= 2.0
        return score
    }

    /** Highest score first, but each repeat of an artist costs 12. */
    private fun diversify(scored: List<Pair<ShelfItem, Double>>): List<ShelfItem> {
        val remaining = scored.toMutableList()
        val out = mutableListOf<ShelfItem>()
        val picked = mutableMapOf<String, Int>()
        while (remaining.isNotEmpty()) {
            val next = remaining.maxByOrNull { (item, score) ->
                val artist = artistOf(item)
                score - 12.0 * (artist?.let { picked[it] } ?: 0)
            } ?: break
            remaining.remove(next)
            out += next.first
            artistOf(next.first)?.let { picked[it] = (picked[it] ?: 0) + 1 }
        }
        return out
    }

    /**
     * The credited artist from a card subtitle ("Artist • Album • 2024" or
     * "Song • Artist • 1.2M views"), lower-cased; null when it states none.
     */
    internal fun artistOf(item: ShelfItem): String? {
        val parts = item.subtitle.split('•', '·').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val first = parts[0].lowercase()
        val artist = if (first in setOf("song", "video", "album", "single", "ep", "playlist", "artist")) {
            parts.getOrNull(1)
        } else {
            parts[0]
        } ?: return null
        val cleaned = artist.substringBefore(',').trim().lowercase()
        return cleaned.takeIf { it.isNotEmpty() && viewsOfText(it) == null }
    }

    private fun viewsOf(item: ShelfItem): Long? = viewsOfText(item.subtitle)

    /** "1.2M views", "345K plays", "12,345 views" — null when unstated. */
    internal fun viewsOfText(text: String): Long? {
        val match = Regex("""([\d][\d,.]*)\s*([KMB])?\s*(views|plays|streams)""", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        val number = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].uppercase()) {
            "K" -> 1_000.0
            "M" -> 1_000_000.0
            "B" -> 1_000_000_000.0
            else -> 1.0
        }
        return (number * multiplier).toLong()
    }
}
