package io.nocturne.phone.data.stats

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player

/**
 * Turns Media3 callbacks into play/skip emissions, with no Player of its own,
 * so the callback sequences can be replayed in plain JVM tests.
 *
 * Durations are remembered per track id as the player learns them (READY,
 * timeline updates, transitions) instead of being cached on "entered READY".
 * In gapless playback the player stays READY from one track to the next, so
 * that cache was empty for every track after the first auto-transition and
 * those plays were silently dropped (fixed 2026-11-08).
 *
 * One listen is open at a time: [onItemStarted] opens it and the first
 * emission for that track closes it, so a track that ended and is then removed
 * from the queue is not logged twice.
 *
 * Listening time is measured with a monotonic clock that only runs while the
 * player is playing. The playback position is not used for it: jumping ahead
 * would count music nobody heard, and rewinding would hide music heard twice.
 */
class PlayTracker(
    private val maxRemembered: Int = 512,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {

    private val durations = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) =
            size > maxRemembered
    }

    var openTrackId: String? = null
        private set

    /** Heard before this process started: a queue resumed in the middle of a song. */
    private var resumedMs = 0L
    private var listenedMs = 0L
    private var playingSinceMs: Long? = null

    fun onPlayingChanged(isPlaying: Boolean) {
        settle()
        playingSinceMs = if (isPlaying) clockMs() else null
    }

    /** Move the time since the last call into [listenedMs]. */
    private fun settle() {
        val since = playingSinceMs ?: return
        val now = clockMs()
        listenedMs += now - since
        playingSinceMs = now
    }

    fun onDurationKnown(trackId: String?, durationMs: Long) {
        if (trackId.isNullOrEmpty() || durationMs == C.TIME_UNSET || durationMs <= 0L) return
        durations[trackId] = durationMs
    }

    /** [startPositionMs] is non-zero only when a saved queue resumes mid-song. */
    fun onItemStarted(trackId: String?, startPositionMs: Long = 0L) {
        val id = trackId?.takeIf { it.isNotEmpty() }
        if (id != null && id == openTrackId) return
        settle()
        openTrackId = id
        listenedMs = 0L
        resumedMs = startPositionMs.coerceAtLeast(0L)
    }

    /** Auto-transition, a seek onto another item, or removal of the current item. */
    fun onDiscontinuity(
        reason: Int,
        oldMediaItemIndex: Int,
        newMediaItemIndex: Int,
        oldTrackId: String?,
    ): StatsListener.Emission? {
        val track = oldTrackId ?: openTrackId ?: return null
        if (track != openTrackId) return null
        settle()
        val durationMs = durations[track] ?: C.TIME_UNSET
        // A queue saved at the very end of a song: that listen is already logged.
        val resumed = if (resumedMs >= durationMs - END_TOLERANCE_MS) 0L else resumedMs
        val emission = StatsListener.decideEmission(
            reason = reason,
            oldMediaItemIndex = oldMediaItemIndex,
            newMediaItemIndex = newMediaItemIndex,
            listenedMs = resumed + listenedMs,
            cachedDurationMs = durationMs,
            cachedTrackId = track,
        ) ?: return null
        openTrackId = null
        return emission
    }

    /** STATE_ENDED: the last item of the queue played out, with no transition after it. */
    fun onEnded(trackId: String?): StatsListener.Emission? =
        onDiscontinuity(
            reason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
            oldMediaItemIndex = 0,
            newMediaItemIndex = 1,
            oldTrackId = trackId,
        )

    private companion object {
        const val END_TOLERANCE_MS = 1_000L
    }
}
