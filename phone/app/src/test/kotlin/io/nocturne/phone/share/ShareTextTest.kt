package io.nocturne.phone.share

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareTextTest {
    @Test
    fun names_the_song_and_links_a_youtube_search() {
        assertEquals(
            "Deftones – Sextape\n" +
                "https://www.youtube.com/results?search_query=Deftones+Sextape",
            shareText(artist = "Deftones", title = "Sextape"),
        )
    }

    @Test
    fun escapes_everything_that_would_break_the_link() {
        assertEquals(
            "Молчат Дома – A & B #1?\n" +
                "https://www.youtube.com/results?search_query=" +
                "%D0%9C%D0%BE%D0%BB%D1%87%D0%B0%D1%82+%D0%94%D0%BE%D0%BC%D0%B0+A+%26+B+%231%3F",
            shareText(artist = "Молчат Дома", title = "A & B #1?"),
        )
    }

    @Test
    fun leaves_out_a_missing_artist() {
        assertEquals(
            "Overture\nhttps://www.youtube.com/results?search_query=Overture",
            shareText(artist = "", title = "Overture"),
        )
    }
}
