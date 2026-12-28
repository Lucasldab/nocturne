package io.nocturne.phone.data.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyScoresTest {
    @Test
    fun reads_places_and_tells_short_tracks_from_unknown_ones() {
        val s = EnergyScores.parse("""{"v":1,"tracks":{"a":74,"b":null}}""")
        assertEquals(74, s.of("a"))
        assertNull(s.of("b"))
        assertTrue(s.isShort("b"))
        assertFalse(s.isShort("a"))
        assertFalse("not scored yet", s.isShort("c"))
    }

    @Test
    fun a_broken_or_newer_file_reads_as_no_scores() {
        for (text in listOf("", "{", """{"v":2,"tracks":{"a":1}}""", """{"v":1,"tracks":{"a":"x"}}""")) {
            assertNull(EnergyScores.parse(text).of("a"))
        }
    }
}
