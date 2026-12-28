package io.nocturne.phone.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class GenreGroupsTest {
    private val songs = listOf(
        Triple("a", "Trap", true), Triple("b", "Hip Hop", true), Triple("c", "Hip Hop", true),
        Triple("d", "hip hop", false), Triple("e", "Cloud Rap", false),
        Triple("f", "Christmas", false), Triple("g", null, true),
    )
    private val groups = GenreGroups.of(songs, genre = { it.second }, onPhone = { it.third })

    @Test
    fun families_and_genres_with_most_on_the_phone_come_first() {
        assertEquals(listOf("Hip Hop", "Christmas"), groups.map { it.family })
        assertEquals(
            listOf(GenreCount("Hip Hop", 2, 3), GenreCount("Trap", 1, 1), GenreCount("Cloud Rap", 0, 1)),
            groups[0].genres,
        )
    }

    @Test
    fun a_family_adds_up_its_genres() {
        assertEquals(3, groups[0].onPhone)
        assertEquals(5, groups[0].total)
    }

    @Test
    fun a_page_shows_one_genre_or_a_whole_family() {
        fun ids(page: GenrePage) = songs.filter { page.has(it.second) }.map { it.first }
        assertEquals(listOf("b", "c", "d"), ids(GenrePage("Hip Hop", family = false)))
        assertEquals(listOf("a", "b", "c", "d", "e"), ids(GenrePage("Hip Hop", family = true)))
        assertEquals(listOf("f"), ids(GenrePage("Christmas", family = true)))
    }
}
