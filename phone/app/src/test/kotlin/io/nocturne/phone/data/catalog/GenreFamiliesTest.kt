package io.nocturne.phone.data.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GenreFamiliesTest {
    @Test
    fun related_genres_share_a_family_whatever_the_case() {
        assertEquals(GenreFamilies.of("Shoegaze"), GenreFamilies.of("slowcore"))
        assertEquals(GenreFamilies.of("Synth-Pop"), GenreFamilies.of("Synthpop"))
        assertEquals(GenreFamilies.of("Darkwave"), GenreFamilies.of("Dark Wave "))
        assertNotEquals(GenreFamilies.of("Metalcore"), GenreFamilies.of("Pop"))
    }

    @Test
    fun neighbours_go_both_ways() {
        assertTrue(GenreFamilies.near("Soul", "Trap"))
        assertTrue(GenreFamilies.near("Trap", "Soul"))
        assertFalse(GenreFamilies.near("Soul", "Metalcore"))
        assertFalse(GenreFamilies.near("Zydeco", "Pop"))
    }

    @Test
    fun an_unknown_genre_is_its_own_family() {
        assertEquals("Zydeco", GenreFamilies.of("Zydeco"))
    }
}
