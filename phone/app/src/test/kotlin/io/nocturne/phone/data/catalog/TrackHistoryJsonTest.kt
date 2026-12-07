package io.nocturne.phone.data.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackHistoryJsonTest {

    @Test fun reads_names_and_new_ids() {
        val h = TrackHistory.parse(
            """{"v":1,"tracks":[
              {"id":"a","title":"Lore","artist":["Unprocessed"],"album":"X","album_artist":["Unprocessed"],"genre":["Metal"],"now":"b"},
              {"id":"c","title":null,"artist":[],"album":null,"album_artist":[],"genre":[],"now":null,"later":1}
            ]}""",
        )
        assertEquals(mapOf("a" to "b"), h.currentIds)
        assertEquals("Lore", h.byId["a"]?.title)
        assertEquals(setOf("a", "c"), h.byId.keys)
    }

    @Test fun half_synced_or_newer_file_reads_as_empty() {
        assertTrue(TrackHistory.parse("{\"v\":1,\"tracks\":[{\"id\"").byId.isEmpty())
        assertTrue(TrackHistory.parse("{\"v\":2,\"tracks\":[{\"id\":\"a\"}]}").byId.isEmpty())
    }
}
