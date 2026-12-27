package io.nocturne.phone.ui.browser

import io.nocturne.phone.data.db.entity.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TrackSorter unit tests (pure JVM).
 *
 * Exercises every sort mode (Alphabetical / MostListened / RecentlyListened
 * / RecentlyDownloaded) plus the empty-input contract and the deterministic
 * tiebreak chain (lowercase title is the final tie-breaker for every mode).
 */
class TrackSorterTest {

    /**
     * Minimal TrackEntity factory. The non-sort-relevant fields are zeroed /
     * empty. Tests must NOT rely on equality of the elided fields.
     */
    private fun mkTrack(
        id: String,
        title: String,
        dateAdded: String = "",
        isResident: Boolean = false,
    ): TrackEntity = TrackEntity(
        id = id,
        title = title,
        artist = emptyList(),
        albumArtist = emptyList(),
        album = "",
        albumId = "",
        albumArtistId = "",
        genre = emptyList(),
        genreId = null,
        trackNumber = null,
        discNumber = null,
        year = null,
        durationMs = null,
        sizeBytes = 0L,
        format = "",
        mtimeNs = 0L,
        dateAdded = dateAdded,
        path = "",
        isResident = isResident,
        searchBlob = "",
    )

    @Test
    fun empty_input_yields_empty_output_for_every_mode() {
        TrackSortMode.values().forEach { mode ->
            assertTrue(
                "mode=$mode",
                TrackSorter.sort(emptyList(), mode).isEmpty(),
            )
        }
    }

    @Test
    fun alphabetical_is_case_insensitive_ascending() {
        val tracks = listOf(
            mkTrack("1", "banana"),
            mkTrack("2", "Apple"),
            mkTrack("3", "cherry"),
        )
        val sorted = TrackSorter.sort(tracks, TrackSortMode.Alphabetical)
        assertEquals(listOf("Apple", "banana", "cherry"), sorted.map { it.title })
    }

    @Test
    fun most_listened_orders_by_play_count_desc_with_missing_default_zero() {
        val a = mkTrack("a", "Alpha")
        val b = mkTrack("b", "Bravo")
        val c = mkTrack("c", "Charlie")
        val plays = mapOf("a" to 5, "b" to 2)  // c missing -> 0
        val sorted = TrackSorter.sort(
            tracks = listOf(c, a, b),
            mode = TrackSortMode.MostListened,
            perTrackPlays = plays,
        )
        assertEquals(listOf("a", "b", "c"), sorted.map { it.id })
    }

    @Test
    fun most_listened_takes_quick_skips_off_the_play_count() {
        val a = mkTrack("a", "Alpha")
        val b = mkTrack("b", "Bravo")
        val sorted = TrackSorter.sort(
            tracks = listOf(a, b),
            mode = TrackSortMode.MostListened,
            perTrackPlays = mapOf("a" to 5, "b" to 3),
            perTrackQuickSkips = mapOf("a" to 3),
        )
        assertEquals(listOf("b", "a"), sorted.map { it.id })
    }

    @Test
    fun most_listened_puts_only_skipped_tracks_below_unplayed_ones() {
        val skipped = mkTrack("s", "Alpha")
        val unplayed = mkTrack("u", "Bravo")
        val sorted = TrackSorter.sort(
            tracks = listOf(skipped, unplayed),
            mode = TrackSortMode.MostListened,
            perTrackQuickSkips = mapOf("s" to 1),
        )
        assertEquals(listOf("u", "s"), sorted.map { it.id })
    }

    @Test
    fun most_listened_tiebreak_falls_through_to_last_ts_then_title() {
        // A and B both have 3 plays; B was played more recently -> B first.
        val a = mkTrack("a", "Alpha")
        val b = mkTrack("b", "Bravo")
        val plays = mapOf("a" to 3, "b" to 3)
        val lastTs = mapOf("a" to 1000L, "b" to 2000L)
        val sorted = TrackSorter.sort(
            tracks = listOf(a, b),
            mode = TrackSortMode.MostListened,
            perTrackPlays = plays,
            perTrackLastTs = lastTs,
        )
        assertEquals(listOf("b", "a"), sorted.map { it.id })
    }

    @Test
    fun most_listened_full_tiebreak_chain_uses_title_when_plays_and_ts_tied() {
        // Same play count, same lastTs -> ascending title.lowercase.
        val a = mkTrack("a", "Zulu")
        val b = mkTrack("b", "Alpha")
        val plays = mapOf("a" to 3, "b" to 3)
        val lastTs = mapOf("a" to 1000L, "b" to 1000L)
        val sorted = TrackSorter.sort(
            tracks = listOf(a, b),
            mode = TrackSortMode.MostListened,
            perTrackPlays = plays,
            perTrackLastTs = lastTs,
        )
        assertEquals(listOf("b", "a"), sorted.map { it.id })
    }

    @Test
    fun recently_listened_orders_by_last_ts_desc_with_missing_at_bottom() {
        val a = mkTrack("a", "Alpha")
        val b = mkTrack("b", "Bravo")
        val c = mkTrack("c", "Charlie")
        val lastTs = mapOf("a" to 300L, "b" to 100L)  // c missing -> last
        val sorted = TrackSorter.sort(
            tracks = listOf(c, a, b),
            mode = TrackSortMode.RecentlyListened,
            perTrackLastTs = lastTs,
        )
        assertEquals(listOf("a", "b", "c"), sorted.map { it.id })
    }

    @Test
    fun recently_downloaded_orders_by_date_added_desc_with_alpha_tiebreak() {
        // dateAdded is parsed as ISO-8601 UTC (matching the daemon's scan.c
        // emit shape); bare "YYYY-MM-DD" does not parse.
        val newA = mkTrack("1", "Zulu", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val newB = mkTrack("2", "Alpha", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val older = mkTrack("3", "Mike", dateAdded = "2026-04-15T10:00:00Z", isResident = true)
        val sorted = TrackSorter.sort(
            tracks = listOf(newA, older, newB),
            mode = TrackSortMode.RecentlyDownloaded,
        )
        // Both 2026-04-30 first (alpha tiebreak: Alpha then Zulu), then 2026-04-15.
        assertEquals(listOf("Alpha", "Zulu", "Mike"), sorted.map { it.title })
    }

    // -------------------------------------------------------------------------
    // pinnedAt overlay on RecentlyDownloaded.
    //
    // The bulk catalog rescan stamped every track's dateAdded with a fresh
    // timestamp, drowning out the user's mental model of "this just landed
    // on my phone via pin". Overlay PinDao.pinnedAt onto the dateAdded
    // ordering key so freshly-pinned tracks float to the top.
    // -------------------------------------------------------------------------

    @Test
    fun recently_downloaded_pinned_track_outranks_bulk_rescan_dateAdded() {
        // Realistic shape: bulk catalog rescan stamped both rows with the SAME
        // recent ISO-8601 dateAdded; the user just pinned `recent` so it must
        // outrank `older` despite the dateAdded tie. Pin epoch is AFTER the
        // shared dateAdded so max(pinnedMs, addedMs) = pinnedMs.
        val recent = mkTrack("r", "Recent", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val older = mkTrack("o", "Older", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val recentMs = java.time.Instant.parse("2026-04-30T10:00:00Z").toEpochMilli()
        val pinnedAt = mapOf("r" to (recentMs + 30_000L)) // 30s after dateAdded
        val sorted = TrackSorter.sort(
            tracks = listOf(older, recent),
            mode = TrackSortMode.RecentlyDownloaded,
            perTrackPinnedAt = pinnedAt,
        )
        assertEquals(listOf("r", "o"), sorted.map { it.id })
    }

    @Test
    fun recently_downloaded_unpinned_falls_back_to_dateAdded() {
        // No pin overlay -> behavior identical to pre-fix dateAdded ordering.
        val newer = mkTrack("n", "Newer", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val older = mkTrack("o", "Older", dateAdded = "2026-04-15T10:00:00Z", isResident = true)
        val sorted = TrackSorter.sort(
            tracks = listOf(older, newer),
            mode = TrackSortMode.RecentlyDownloaded,
            perTrackPinnedAt = emptyMap(),
        )
        assertEquals(listOf("n", "o"), sorted.map { it.id })
    }

    @Test
    fun recently_downloaded_unparseable_dateAdded_pin_overlay_still_wins() {
        // Defensive: malformed dateAdded falls back to MIN; pinnedAt still wins
        // over a parseable-but-older real timestamp. We assert that `broken`
        // beats `good` when its pin epoch is greater than good's parsed
        // dateAdded.
        val broken = mkTrack("b", "Broken", dateAdded = "not-an-iso", isResident = true)
        val good = mkTrack("g", "Good", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val goodMs = java.time.Instant.parse("2026-04-30T10:00:00Z").toEpochMilli()
        val pinnedAt = mapOf("b" to (goodMs + 60_000L)) // 1 min after good
        val sorted = TrackSorter.sort(
            tracks = listOf(good, broken),
            mode = TrackSortMode.RecentlyDownloaded,
            perTrackPinnedAt = pinnedAt,
        )
        assertEquals(listOf("b", "g"), sorted.map { it.id })
    }

    // -------------------------------------------------------------------------
    // Resident-only filter on RecentlyDownloaded.
    //
    // "Recently Downloaded" = tracks currently on the phone, ordered by when
    // they arrived. Non-resident catalog rows (visible-but-not-on-disk) must
    // be filtered out before sorting; other sort modes are unchanged.
    // -------------------------------------------------------------------------

    @Test
    fun recently_downloaded_filters_out_non_resident_tracks() {
        val resident = mkTrack("r", "Resident", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val ghost = mkTrack("g", "Ghost", dateAdded = "2026-04-30T10:00:00Z", isResident = false)
        val sorted = TrackSorter.sort(
            tracks = listOf(resident, ghost),
            mode = TrackSortMode.RecentlyDownloaded,
        )
        assertEquals(listOf("r"), sorted.map { it.id })
        assertTrue("ghost must be absent", sorted.none { it.id == "g" })
    }

    @Test
    fun recently_downloaded_orders_among_resident_only() {
        // Three resident tracks with descending dateAdded + one non-resident
        // with the newest dateAdded that must NOT take index 0.
        val newest = mkTrack("n", "Newest", dateAdded = "2026-04-30T10:00:00Z", isResident = true)
        val middle = mkTrack("m", "Middle", dateAdded = "2026-04-20T10:00:00Z", isResident = true)
        val oldest = mkTrack("o", "Oldest", dateAdded = "2026-04-10T10:00:00Z", isResident = true)
        val ghost = mkTrack("g", "Ghost", dateAdded = "2026-05-01T10:00:00Z", isResident = false)
        val sorted = TrackSorter.sort(
            tracks = listOf(oldest, ghost, newest, middle),
            mode = TrackSortMode.RecentlyDownloaded,
        )
        assertEquals(listOf("n", "m", "o"), sorted.map { it.id })
    }

    @Test
    fun recently_downloaded_empty_when_no_resident_tracks() {
        val a = mkTrack("a", "Alpha", dateAdded = "2026-04-30T10:00:00Z", isResident = false)
        val b = mkTrack("b", "Bravo", dateAdded = "2026-04-29T10:00:00Z", isResident = false)
        val sorted = TrackSorter.sort(
            tracks = listOf(a, b),
            mode = TrackSortMode.RecentlyDownloaded,
        )
        assertTrue("expected empty list when no resident tracks", sorted.isEmpty())
    }

    @Test
    fun persisted_keys_round_trip_through_from_persisted_key() {
        TrackSortMode.values().forEach { mode ->
            assertEquals(mode, TrackSortMode.fromPersistedKey(mode.persistedKey))
        }
        assertEquals(TrackSortMode.Alphabetical, TrackSortMode.fromPersistedKey(null))
        assertEquals(TrackSortMode.Alphabetical, TrackSortMode.fromPersistedKey("not-a-key"))
    }
}
