package io.nocturne.phone.ui.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * StatsAggregator unit tests.
 *
 * Pure JVM. Hand-written JSONL strings (NOT roundtripped through
 * encodeToString) so the test asserts against a literal byte shape and
 * therefore catches unintentional schema drift.
 *
 * `now` is fixed to 2026-04-28 12:00:00 UTC for reproducibility. Tests pass
 * `zone = ZoneOffset.UTC` so heatmap day/hour math does not depend on the
 * CI machine's default time zone.
 */
class StatsAggregatorTest {
    private val nowMs = 1745842800000L  // 2026-04-28 11:00:00 UTC (placeholder; recomputed below)
    // Use a deterministic value that maps cleanly: 2026-04-28T12:00:00Z.
    private val now = LocalDateTime.of(2026, 4, 28, 12, 0, 0)
        .toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun empty_input_yields_zero_view() {
        val v = StatsAggregator.aggregate(emptyList<String>().iterator(), now, ZoneOffset.UTC)
        assertEquals(0, v.playCount)
        assertEquals(0, v.skipCount)
        assertEquals(0L, v.totalListenedMs)
        assertEquals(0, v.uniqueTrackCount)
        assertTrue(v.topPlayed.isEmpty())
        // Heatmap dimensions present, all zero.
        assertEquals(7, v.heatmap.size)
        v.heatmap.forEach { row -> assertEquals(24, row.size); row.forEach { assertEquals(0L, it) } }
        assertEquals(7, v.heatmapNormalized.size)
        v.heatmapNormalized.forEach { row -> assertEquals(24, row.size); row.forEach { assertEquals(0f, it, 0f) } }
    }

    @Test
    fun three_plays_and_one_skip_in_window_aggregate_correctly() {
        // All in window. Two distinct tracks.
        // Track A played twice (60_000 + 60_000 ms), Track B once (90_000 ms), B skipped once (10_000 ms).
        val lines = listOf(
            "{\"v\":1,\"ts\":${now - 1000},\"kind\":\"play\",\"track\":\"a\",\"played_ms\":60000,\"duration_ms\":120000}",
            "{\"v\":1,\"ts\":${now - 2000},\"kind\":\"play\",\"track\":\"b\",\"played_ms\":90000,\"duration_ms\":180000}",
            "{\"v\":1,\"ts\":${now - 3000},\"kind\":\"play\",\"track\":\"a\",\"played_ms\":60000,\"duration_ms\":120000}",
            "{\"v\":1,\"ts\":${now - 4000},\"kind\":\"skip\",\"track\":\"b\",\"played_ms\":10000,\"duration_ms\":180000}",
        )
        val v = StatsAggregator.aggregate(lines.iterator(), now, ZoneOffset.UTC)
        assertEquals(3, v.playCount)
        assertEquals(1, v.skipCount)
        // Skipped time was still listened to.
        assertEquals(60_000L + 90_000L + 60_000L + 10_000L, v.totalListenedMs)
        assertEquals(100_000L, v.perTrackListenedMs["b"])
        assertEquals(1, v.perTrackPlays["b"])
        assertEquals(220_000L, v.heatmap.sumOf { it.sum() })
        assertEquals(2, v.uniqueTrackCount)
        // topPlayed: A (2 plays) ahead of B (1 play).
        assertEquals(2, v.topPlayed.size)
        assertEquals("a", v.topPlayed[0].trackId)
        assertEquals(2, v.topPlayed[0].playCount)
        assertEquals("b", v.topPlayed[1].trackId)
        assertEquals(1, v.topPlayed[1].playCount)
    }

    @Test
    fun line_before_window_start_is_ignored() {
        val before = now - 8L * 24L * 60L * 60L * 1000L  // 8 days back
        val lines = listOf(
            "{\"v\":1,\"ts\":$before,\"kind\":\"play\",\"track\":\"old\",\"played_ms\":60000,\"duration_ms\":120000}",
            "{\"v\":1,\"ts\":${now - 1000},\"kind\":\"play\",\"track\":\"new\",\"played_ms\":60000,\"duration_ms\":120000}",
        )
        val v = StatsAggregator.aggregate(lines.iterator(), now, ZoneOffset.UTC)
        assertEquals(1, v.playCount)
        assertEquals(1, v.uniqueTrackCount)
        assertEquals("new", v.topPlayed.single().trackId)
    }

    @Test
    fun malformed_line_is_skipped_silently() {
        val lines = listOf(
            "not-json",
            "",
            "{\"v\":1,\"ts\":${now - 1000},\"kind\":\"play\",\"track\":\"a\",\"played_ms\":60000,\"duration_ms\":120000}",
            "{partial",
        )
        val v = StatsAggregator.aggregate(lines.iterator(), now, ZoneOffset.UTC)
        assertEquals(1, v.playCount)
        assertEquals(60_000L, v.totalListenedMs)
    }

    @Test
    fun all_time_mode_includes_old_events_outside_default_window() {
        // ts = 0 (epoch) is far older than now - WEEK_MS, so the default
        // window would reject it; allTime = true must keep it.
        val line =
            "{\"v\":1,\"ts\":0,\"kind\":\"play\",\"track\":\"old-track\",\"played_ms\":60000,\"duration_ms\":120000}"
        val v = StatsAggregator.aggregate(
            lines = listOf(line).iterator(),
            nowMs = now,
            zone = ZoneOffset.UTC,
            allTime = true,
        )
        assertEquals(1, v.playCount)
        assertEquals(1, v.uniqueTrackCount)
        assertEquals(1, v.perTrackPlays["old-track"])
    }

    @Test
    fun per_track_last_ts_exposed_on_view_and_uses_max_observed_ts() {
        // Three plays for "a" at ts 100, 200, 50 — max is 200.
        val nowFar = now  // far in the future, so window includes 50/100/200.
        // But the default window is 7 days; ts values 50/100/200 are far older
        // than now - WEEK_MS, so we use allTime = true.
        val lines = listOf(
            "{\"v\":1,\"ts\":100,\"kind\":\"play\",\"track\":\"a\",\"played_ms\":1000,\"duration_ms\":2000}",
            "{\"v\":1,\"ts\":200,\"kind\":\"play\",\"track\":\"a\",\"played_ms\":1000,\"duration_ms\":2000}",
            "{\"v\":1,\"ts\":50,\"kind\":\"play\",\"track\":\"a\",\"played_ms\":1000,\"duration_ms\":2000}",
        )
        val v = StatsAggregator.aggregate(
            lines = lines.iterator(),
            nowMs = nowFar,
            zone = ZoneOffset.UTC,
            allTime = true,
        )
        assertEquals(3, v.playCount)
        assertEquals(200L, v.perTrackLastTs["a"])
    }

    @Test
    fun heatmap_cell_math_30min_play_at_local_14_00_lights_today_hour14() {
        // Play at 2026-04-28 14:00 in the test zone (UTC). Today (last day in 7d window) → dayIdx 6, hourIdx 14.
        val ts = LocalDateTime.of(2026, 4, 28, 14, 0, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        val playedMs = 30L * 60L * 1000L  // 30 minutes
        // Make sure `now` is later than the play so the 7d window includes it.
        val nowLater = LocalDateTime.of(2026, 4, 28, 23, 59, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        val line =
            "{\"v\":1,\"ts\":$ts,\"kind\":\"play\",\"track\":\"x\",\"played_ms\":$playedMs,\"duration_ms\":1800000}"
        val v = StatsAggregator.aggregate(listOf(line).iterator(), nowLater, ZoneOffset.UTC)
        assertEquals(1, v.playCount)
        // Today is dayIdx 6 (last row); 14:00 → hourIdx 14.
        assertEquals(playedMs, v.heatmap[6][14])
        assertEquals(1.0f, v.heatmapNormalized[6][14], 0.0001f)
        // All other cells must be zero.
        for (d in 0..6) {
            for (h in 0..23) {
                if (d == 6 && h == 14) continue
                assertEquals(0L, v.heatmap[d][h])
                assertEquals(0f, v.heatmapNormalized[d][h], 0f)
            }
        }
        assertNotNull(v.windowStartMs)
    }

    @Test
    fun old_id_counts_as_the_same_song_under_its_new_id() {
        val lines = listOf("old", "old", "new", "other", "other").mapIndexed { i, id ->
            "{\"v\":1,\"ts\":${now - 1000 * (i + 1)},\"kind\":\"play\",\"track\":\"$id\",\"played_ms\":60000,\"duration_ms\":60000}"
        }
        val v = StatsAggregator.aggregate(
            lines.iterator(), now, ZoneOffset.UTC, currentIds = mapOf("old" to "new"),
        )
        assertEquals(listOf("new", "other"), v.topPlayed.map { it.trackId })
        assertEquals(3, v.topPlayed[0].playCount)
        assertEquals(2, v.uniqueTrackCount)
        assertEquals(180_000L, v.perTrackListenedMs["new"])
    }

    private fun playDaysAgo(days: Long, ms: Long = 60_000L) =
        "{\"v\":1,\"ts\":${now - days * 86_400_000L - 3_600_000L},\"kind\":\"play\",\"track\":\"a\",\"played_ms\":$ms,\"duration_ms\":$ms}"

    @Test
    fun longer_windows_add_up_the_same_weekday_and_hour() {
        // now is Tuesday 12:00; every play is at 11:00. 0, 7 and 21 days ago are Tuesdays.
        val lines = listOf(0L, 7L, 21L, 8L).map { playDaysAgo(it) }
        val month = StatsAggregator.aggregate(
            lines.iterator(), now, ZoneOffset.UTC, windowMs = StatsAggregator.MONTH_MS,
        )
        assertEquals(180_000L, month.heatmap[6][11])
        assertEquals(60_000L, month.heatmap[5][11])
        assertEquals(month.totalListenedMs, month.heatmap.sumOf { it.sum() })
    }

    @Test
    fun week_heatmap_keeps_to_the_last_seven_dates() {
        // 6 days 23 h ago is inside the window but on the date a week before today.
        val edge = now - StatsAggregator.WEEK_MS + 3_600_000L
        val line = "{\"v\":1,\"ts\":$edge,\"kind\":\"play\",\"track\":\"a\",\"played_ms\":1000,\"duration_ms\":1000}"
        val v = StatsAggregator.aggregate(listOf(line).iterator(), now, ZoneOffset.UTC)
        assertEquals(1, v.playCount)
        assertEquals(0L, v.heatmap.sumOf { it.sum() })
    }

    @Test
    fun last_heatmap_row_is_labelled_today_in_every_window() {
        for (w in StatsWindow.entries) {
            val v = StatsAggregator.aggregate(
                listOf(playDaysAgo(0)).iterator(), now, ZoneOffset.UTC, windowMs = w.ms,
            )
            assertEquals(60_000L, v.heatmap[6][11])
            assertEquals(java.time.DayOfWeek.TUESDAY, v.heatmapDays[6])
            assertEquals(java.time.DayOfWeek.WEDNESDAY, v.heatmapDays[0])
        }
    }

    @Test
    fun quick_skips_count_from_one_to_thirty_seconds_for_ninety_days() {
        val day = 86_400_000L
        val later = LocalDateTime.of(2027, 1, 20, 12, 0, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        val beforeFix = LocalDateTime.of(2026, 11, 8, 23, 0, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        fun skip(id: String, ts: Long, ms: Long, kind: String = "skip") =
            "{\"v\":1,\"ts\":$ts,\"kind\":\"$kind\",\"track\":\"$id\",\"played_ms\":$ms,\"duration_ms\":180000}"
        val lines = listOf(
            skip("quick", later - day, 1_000),
            skip("quick", later - 2 * day, 29_999),
            skip("flick", later - day, 999),
            skip("long", later - day, 30_000),
            skip("before-fix", beforeFix, 5_000),
            skip("short-play", later - day, 20_000, kind = "play"),
        )
        val v = StatsAggregator.aggregate(lines.iterator(), later, ZoneOffset.UTC, allTime = true)
        assertEquals(mapOf("quick" to 2), v.perTrackQuickSkips)

        val muchLater = StatsAggregator.aggregate(
            lines.iterator(), later + 100 * day, ZoneOffset.UTC, allTime = true,
        )
        assertEquals(emptyMap<String, Int>(), muchLater.perTrackQuickSkips)
    }

    @Test
    fun quick_skips_follow_a_track_to_its_current_id() {
        val later = LocalDateTime.of(2027, 1, 20, 12, 0, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        val line = "{\"v\":1,\"ts\":${later - 1000},\"kind\":\"skip\",\"track\":\"old\",\"played_ms\":5000,\"duration_ms\":180000}"
        val v = StatsAggregator.aggregate(
            listOf(line).iterator(), later, ZoneOffset.UTC,
            allTime = true, currentIds = mapOf("old" to "new"),
        )
        assertEquals(mapOf("new" to 1), v.perTrackQuickSkips)
    }

    @Test
    fun a_skip_in_a_vibe_mix_is_a_skip_but_not_a_quick_skip() {
        val later = LocalDateTime.of(2027, 1, 20, 12, 0, 0)
            .toInstant(ZoneOffset.UTC).toEpochMilli()
        val line = "{\"v\":1,\"ts\":${later - 1000},\"kind\":\"skip\",\"track\":\"t\",\"played_ms\":5000,\"duration_ms\":180000,\"mix\":\"vibe\"}"
        val v = StatsAggregator.aggregate(listOf(line).iterator(), later, ZoneOffset.UTC, allTime = true)
        assertEquals(emptyMap<String, Int>(), v.perTrackQuickSkips)
        assertEquals(1, v.skipCount)
    }
}
