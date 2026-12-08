package com.expressive.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlCleanerTest {
    private fun c(s: String) = UrlCleaner.clean(s)

    @Test fun utmAndClickIdsRemoved() {
        assertEquals("https://example.com/a?x=1", c("https://example.com/a?utm_source=tg&x=1&fbclid=abc"))
        assertEquals("https://example.com/a", c("https://example.com/a?utm_medium=x&gclid=1"))
    }

    @Test fun cleanLinkUntouched() {
        assertEquals("https://example.com/a?x=1&y=2#top", c("https://example.com/a?x=1&y=2#top"))
        assertEquals("просто текст без посилання", c("просто текст без посилання"))
    }

    @Test fun youtubeKeepsVideoAndTime() {
        assertEquals("https://youtu.be/abc?t=42", c("https://youtu.be/abc?si=XYZ&t=42"))
        assertEquals("https://www.youtube.com/watch?v=abc&list=PL1", c("https://www.youtube.com/watch?v=abc&si=Q&feature=share&list=PL1"))
    }

    @Test fun twitterShareParams() {
        assertEquals("https://x.com/u/status/1", c("https://x.com/u/status/1?s=20&t=abc"))
    }

    @Test fun trackingInTextAndTrailingPunctuation() {
        assertEquals("Дивись https://example.com/p?a=1, класно.", c("Дивись https://example.com/p?a=1&utm_source=x, класно."))
        assertEquals("(https://example.com/p)", c("(https://example.com/p?igsh=1)"))
    }

    @Test fun amazonRefSegmentAndParams() {
        assertEquals("https://www.amazon.com/dp/B000", c("https://www.amazon.com/dp/B000/ref=sr_1_1?qid=1&sr=8-1&tag=x-20"))
    }

    @Test fun googleRedirectUnwrapped() {
        assertEquals("https://example.com/page?x=1", c("https://www.google.com/url?q=https%3A%2F%2Fexample.com%2Fpage%3Fx%3D1%26utm_source%3Dg&sa=U"))
    }

    @Test fun otherSitesKeepFunctionalParams() {
        assertEquals("https://www.google.com/search?q=cats", c("https://www.google.com/search?q=cats&ved=1&ei=2&sxsrf=3"))
        assertEquals("https://example.com/?s=search&t=1", c("https://example.com/?s=search&t=1"))
    }

    @Test fun spotifyAndTiktok() {
        assertEquals("https://open.spotify.com/track/1", c("https://open.spotify.com/track/1?si=abc"))
        assertEquals("https://www.tiktok.com/@u/video/1", c("https://www.tiktok.com/@u/video/1?_t=a&_r=1&is_from_webapp=1"))
    }

    @Test fun malformedDoesNotCrash() {
        assertEquals("http://", c("http://"))
        assertEquals("https://a.b/", c("https://a.b/?&&"))
    }
}
