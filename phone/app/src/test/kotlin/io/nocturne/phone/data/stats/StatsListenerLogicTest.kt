package io.nocturne.phone.data.stats

import androidx.media3.common.C
import androidx.media3.common.Player
import io.nocturne.phone.data.stats.StatsListener.Companion.decideEmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Exhaustive table for
 * `StatsListener.decideEmission`. Covers AUTO_TRANSITION above/below
 * threshold, SEEK across vs intra-item, time past the track length,
 * unresolved duration drop, missing track-id drop, and
 * unrelated discontinuity reasons.
 *
 * Uses `Player`/`C` constants from media3 — these are JVM constants and
 * don't require Robolectric or a running player.
 */
class StatsListenerLogicTest {

    @Test fun auto_transition_above_threshold_emits_play() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 100_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertEquals("play", r?.kind)
        assertEquals(100_000L, r?.playedMs)
        assertEquals(200_000L, r?.durationMs)
        assertEquals("abc", r?.trackId)
    }

    @Test fun auto_transition_below_threshold_emits_skip() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 30_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertEquals("skip", r?.kind)
    }

    @Test fun seek_across_items_below_threshold_emits_skip() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_SEEK,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 30_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertEquals("skip", r?.kind)
    }

    @Test fun seek_intra_item_does_not_emit() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_SEEK,
            oldMediaItemIndex = 0, newMediaItemIndex = 0,
            listenedMs = 30_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertNull(r)
    }

    @Test fun listening_longer_than_the_track_is_kept() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 300_000L,                    // rewound and heard a part twice
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertEquals(300_000L, r?.playedMs)
        assertEquals("play", r?.kind)
    }

    @Test fun unresolved_duration_does_not_emit() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 100_000L,
            cachedDurationMs = C.TIME_UNSET,
            cachedTrackId = "abc",
        )
        assertNull(r)
    }

    @Test fun zero_duration_does_not_emit() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 100_000L,
            cachedDurationMs = 0L,
            cachedTrackId = "abc",
        )
        assertNull(r)
    }

    @Test fun missing_track_id_does_not_emit() {
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0, newMediaItemIndex = 1,
            listenedMs = 100_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = null,
        )
        assertNull(r)
    }

    @Test fun other_discontinuity_reasons_do_not_emit() {
        for (reason in listOf(Player.DISCONTINUITY_REASON_INTERNAL, Player.DISCONTINUITY_REASON_SKIP)) {
            val r = decideEmission(
                reason = reason,
                oldMediaItemIndex = 0, newMediaItemIndex = 1,
                listenedMs = 100_000L,
                cachedDurationMs = 200_000L,
                cachedTrackId = "abc",
            )
            assertNull(r)
        }
    }

    @Test fun removing_the_current_item_emits() {
        // setMediaItems(otherAlbum) mid-song: the interrupted listen counts.
        val r = decideEmission(
            reason = Player.DISCONTINUITY_REASON_REMOVE,
            oldMediaItemIndex = 0, newMediaItemIndex = 0,
            listenedMs = 150_000L,
            cachedDurationMs = 200_000L,
            cachedTrackId = "abc",
        )
        assertEquals("play", r?.kind)
    }
}
