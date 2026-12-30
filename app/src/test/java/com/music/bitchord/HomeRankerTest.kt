package com.music.bitchord

import com.music.bitchord.data.HomeRanker
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.settings.FeedLanguage
import com.music.bitchord.data.settings.FeedProfile
import com.music.bitchord.data.settings.detectFeedLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeRankerTest {

    private fun item(title: String, subtitle: String) = ShelfItem(
        title = title,
        subtitle = subtitle,
        thumbnailUrl = null,
        videoId = title,
        browseId = null,
    )

    @Test
    fun languageDetectionByScript() {
        assertEquals(FeedLanguage.MYANMAR, detectFeedLanguage("မြန်မာသီချင်း"))
        assertEquals(FeedLanguage.DEVANAGARI, detectFeedLanguage("हिंदी गाना"))
        assertEquals(FeedLanguage.LATIN, detectFeedLanguage("english song"))
    }

    @Test
    fun coldStartPutsChartsFirst() {
        val shelves = listOf(
            HomeShelf("Chill", listOf(item("a", "Artist A"))),
            HomeShelf("Top songs", listOf(item("hit", "Famous • 10M views"))),
        )
        val ranked = HomeRanker.rank(shelves, FeedProfile())
        assertEquals("Top songs", ranked.first().title)
    }

    @Test
    fun searchLanguageLiftsMatchingSongs() {
        val shelf = HomeShelf(
            "Quick picks",
            listOf(
                item("english hit", "Singer One • 5M views"),
                item("မြန်မာသီချင်း", "အဆိုတော် • 100K views"),
            ),
        )
        val profile = FeedProfile(languageShare = mapOf(FeedLanguage.MYANMAR to 1.0))
        val ranked = HomeRanker.rank(listOf(shelf), profile)
        assertEquals("မြန်မာသီချင်း", ranked.single().items.first().title)
    }

    @Test
    fun viewsParsing() {
        assertEquals(1_200_000L, HomeRanker.viewsOfText("Song • Artist • 1.2M views"))
        assertEquals(null, HomeRanker.viewsOfText("Artist • Album"))
    }
}
