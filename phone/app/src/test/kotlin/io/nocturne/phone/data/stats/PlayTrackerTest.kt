package io.nocturne.phone.data.stats

import androidx.media3.common.C
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * PlayTracker sits between Media3's callbacks and the stats file. These tests
 * replay the callback sequences a real ExoPlayer produces.
 *
 * The bug this guards against (found 2026-11-08 from the phone's own log): in
 * gapless playback the player never leaves STATE_READY between tracks, so a
 * duration cached on "entered READY" was unknown for every track after the
 * first auto-transition, and those plays were dropped. Only 34 of 515
 * consecutive full plays were logged back to back.
 */
class PlayTrackerTest {

    private var clock = 1_000_000L
    private fun tracker(maxRemembered: Int = 512) = PlayTracker(maxRemembered) { clock }

    private fun PlayTracker.listen(ms: Long) {
        onPlayingChanged(true)
        clock += ms
        onPlayingChanged(false)
    }

    private fun PlayTracker.autoTransition(from: String, fromIndex: Int) =
        onDiscontinuity(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = fromIndex, newMediaItemIndex = fromIndex + 1,
            oldTrackId = from,
        )

    private fun PlayTracker.next(from: String) =
        onDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 0, 1, from)

    /** A seek inside the current item: Media3 reports it with equal indices. */
    private fun PlayTracker.seekWithin(track: String) =
        assertNull(onDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, 0, 0, track))

    @Test fun gapless_run_logs_every_track_with_its_own_time() {
        val t = tracker()
        // The player stays READY and playing from one track to the next.
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onDurationKnown("b", 180_000L)
        t.onPlayingChanged(true)
        clock += 200_000L
        val a = t.autoTransition("a", 0)
        assertEquals("play", a?.kind)
        assertEquals(200_000L, a?.playedMs)
        t.onItemStarted("b")
        t.onDurationKnown("c", 240_000L)
        clock += 180_000L
        val b = t.autoTransition("b", 1)
        assertEquals("b", b?.trackId)
        assertEquals("play", b?.kind)
        assertEquals(180_000L, b?.playedMs)
        assertEquals(180_000L, b?.durationMs)
    }

    @Test fun jumping_ahead_counts_only_what_was_heard() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onPlayingChanged(true)
        clock += 5_000L
        t.seekWithin("a") // to 3:00
        clock += 10_000L
        val r = t.next("a")
        assertEquals(15_000L, r?.playedMs)
        assertEquals("skip", r?.kind)
    }

    @Test fun rewinding_counts_the_repeated_part() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onPlayingChanged(true)
        clock += 190_000L
        t.seekWithin("a") // back to the start
        clock += 200_000L
        assertEquals(390_000L, t.autoTransition("a", 0)?.playedMs)
    }

    @Test fun paused_time_is_not_listening() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.listen(30_000L)
        clock += 3_600_000L
        t.listen(20_000L)
        assertEquals(50_000L, t.next("a")?.playedMs)
    }

    @Test fun repeated_playing_reports_do_not_lose_or_double_time() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onPlayingChanged(true)
        clock += 10_000L
        t.onPlayingChanged(true)
        clock += 10_000L
        t.onPlayingChanged(false)
        t.onPlayingChanged(false)
        assertEquals(20_000L, t.next("a")?.playedMs)
    }

    @Test fun resumed_queue_keeps_the_part_heard_before_the_app_was_killed() {
        val t = tracker()
        t.onItemStarted("a", startPositionMs = 150_000L)
        t.onDurationKnown("a", 200_000L)
        t.onPlayingChanged(true)
        clock += 50_000L
        val r = t.autoTransition("a", 0)
        assertEquals(200_000L, r?.playedMs)
        assertEquals("play", r?.kind)
    }

    @Test fun queue_resumed_at_the_end_does_not_log_the_finished_song_again() {
        val t = tracker()
        t.onItemStarted("a", startPositionMs = 200_000L)
        t.onDurationKnown("a", 200_000L)
        assertNull(t.onEnded("a"))
    }

    @Test fun a_track_passed_over_while_paused_is_not_logged() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        assertNull(t.next("a"))
        t.onItemStarted("b")
        t.onDurationKnown("b", 200_000L)
        t.listen(150_000L)
        assertEquals("b", t.next("b")?.trackId)
    }

    @Test fun announcing_the_open_track_again_keeps_its_time() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.listen(60_000L)
        t.onItemStarted("a")
        t.listen(60_000L)
        assertEquals(120_000L, t.next("a")?.playedMs)
    }

    @Test fun unknown_duration_still_drops() {
        val t = tracker()
        t.onItemStarted("a")
        t.listen(200_000L)
        assertNull(t.autoTransition("a", 0))
    }

    @Test fun replacing_the_queue_logs_the_interrupted_track() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.listen(150_000L)
        // setMediaItems(newAlbum): Media3 reports the current item's removal.
        val r = t.onDiscontinuity(Player.DISCONTINUITY_REASON_REMOVE, 0, 0, "a")
        assertEquals("a", r?.trackId)
        assertEquals("play", r?.kind)
        assertEquals(150_000L, r?.playedMs)
    }

    @Test fun a_listen_is_logged_once() {
        val t = tracker()
        t.onItemStarted("z")
        t.onDurationKnown("z", 200_000L)
        t.listen(200_000L)
        assertEquals("play", t.onEnded("z")?.kind)
        // Picking a new album after the end removes the ended item.
        assertNull(t.onDiscontinuity(Player.DISCONTINUITY_REASON_REMOVE, 0, 0, "z"))
        assertNull(t.onEnded("z"))
    }

    @Test fun repeat_one_logs_each_loop() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onPlayingChanged(true)
        clock += 200_000L
        assertEquals(200_000L, t.autoTransition("a", 0)?.playedMs)
        t.onItemStarted("a")
        clock += 200_000L
        assertEquals(200_000L, t.autoTransition("a", 0)?.playedMs)
    }

    @Test fun unset_duration_reports_are_ignored() {
        val t = tracker()
        t.onItemStarted("a")
        t.onDurationKnown("a", 200_000L)
        t.onDurationKnown("a", C.TIME_UNSET)
        t.listen(200_000L)
        assertEquals("a", t.autoTransition("a", 0)?.trackId)
    }

    @Test fun duration_memory_is_bounded() {
        val t = tracker(maxRemembered = 3)
        for (i in 0 until 10) t.onDurationKnown("t$i", 100_000L)
        t.onItemStarted("t0")
        t.listen(100_000L)
        assertNull(t.autoTransition("t0", 0))
        t.onItemStarted("t9")
        t.listen(100_000L)
        assertEquals("t9", t.autoTransition("t9", 0)?.trackId)
    }
}
