package io.nocturne.phone.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class LibrarySectionTest {
    @Test
    fun the_last_section_comes_back_and_anything_else_means_albums() {
        for (s in LibrarySection.entries) assertEquals(s, LibrarySection.fromPersistedKey(s.persistedKey))
        assertEquals(LibrarySection.Albums, LibrarySection.fromPersistedKey(null))
        assertEquals(LibrarySection.Albums, LibrarySection.fromPersistedKey("moods"))
    }
}
