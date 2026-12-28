package com.music.bitchord.data

import kotlin.test.Test
import kotlin.test.assertEquals

class LocaleTagsTest {
    @Test
    fun wireLocaleIsPinnedRegardlessOfUiLanguage() {
        // Myanmar UI must not send hl=my / gl=MM: YouTube Music has not
        // launched there and answers empty. Same for every other UI tag.
        for (tag in listOf("my", "my-MM", "en", "zh-Hant", "zh-Hans", "th", "")) {
            assertEquals("en", LocaleTags.ytHl(tag), "hl for $tag")
            assertEquals("US", LocaleTags.ytGl(tag), "gl for $tag")
            assertEquals("US", LocaleTags.ytSearchGl(tag), "search gl for $tag")
            assertEquals("en-US,en;q=0.9", LocaleTags.acceptLanguage(tag), "Accept-Language for $tag")
        }
    }
}
