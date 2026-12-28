package io.nocturne.phone.ui.home

import io.nocturne.phone.data.catalog.ManifestJson
import io.nocturne.phone.data.catalog.ResidentEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class WeeklyPicksTest {
    @Test
    fun only_this_weeks_discovery_songs_in_the_order_published() {
        val manifest = ManifestJson(
            v = 1, generatedAt = "", capBytes = 0, usedBytes = 0,
            resident = listOf(
                ResidentEntry("c", listOf("weekly_discovery")),
                ResidentEntry("x", listOf("recent_adds")),
                ResidentEntry("a", listOf("top_played", "weekly_discovery")),
                ResidentEntry("y"),
            ),
        )
        assertEquals(listOf("c", "a"), weeklyPickIds(manifest))
    }
}
