package io.nocturne.phone.ui.system

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsGroupsTest {

    @Test fun guest_credits_belong_to_the_main_artist() {
        assertEquals("Unprocessed", mainArtist("Unprocessed feat. Tim Henson & Clay Gober"))
        assertEquals("Calvin Harris", mainArtist("Calvin Harris w/ Alesso feat. Hurts"))
        assertEquals("Travis Scott", mainArtist("Travis Scott (ft. SZA)"))
        assertEquals("Drake", mainArtist("Drake Featuring Rihanna"))
    }

    @Test fun names_that_only_look_like_credits_are_left_alone() {
        for (n in listOf("Tyler, The Creator", "Florence + The Machine", "Daft Punk", "Little Feat", "Feat. Nobody")) {
            assertEquals(n, mainArtist(n))
        }
    }

    @Test fun spellings_merge_under_the_most_played_one() {
        val rows = topGroups(
            plays = mapOf("1" to 5, "2" to 2, "3" to 1),
            listenedMs = mapOf("1" to 500L, "2" to 200L, "3" to 100L),
            label = { mapOf("1" to "Erra", "2" to "ERRA", "3" to "Muse")[it] },
        )
        assertEquals(listOf(TopGroupRow("Erra", 7, 700L), TopGroupRow("Muse", 1, 100L)), rows)
    }

    @Test fun skipped_only_tracks_add_time_and_unnamed_tracks_are_left_out() {
        val rows = topGroups(
            plays = mapOf("1" to 1, "gone" to 9),
            listenedMs = mapOf("1" to 100L, "2" to 30L, "gone" to 900L),
            label = { mapOf("1" to "Muse", "2" to "Muse")[it] },
        )
        assertEquals(listOf(TopGroupRow("Muse", 1, 130L)), rows)
    }

    @Test fun only_the_ten_longest_listened_are_kept() {
        val ids = (1..12).map { "$it" }
        val rows = topGroups(ids.associateWith { 1 }, ids.associateWith { it.toLong() }) { "artist $it" }
        assertEquals((12 downTo 3).map { "artist $it" }, rows.map { it.label })
    }
}
