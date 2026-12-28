package io.nocturne.phone.data.stats

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import io.nocturne.phone.player.isVibe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Play-vs-skip emitter hooked into Media3's `Player.Listener` callbacks.
 *
 * The callback bookkeeping lives in [PlayTracker] (durations remembered per
 * track id, one open listen at a time); this class only adapts Media3:
 *   - READY, timeline changes and transitions report durations of the
 *     current and next items. Gapless playback stays READY between tracks,
 *     so READY alone is not enough (the bug fixed 2026-11-08).
 *   - `onMediaItemTransition` opens the new item's listen.
 *   - `onIsPlayingChanged` runs and stops the listening clock.
 *   - `onPositionDiscontinuity` (auto-transition, seek onto another item,
 *     removal of the current item) and STATE_ENDED (last item played out)
 *     close it and emit via `StatsWriter.record` on `scope` (FGS-immune).
 *
 * `decideEmission` is factored out as an `internal companion fun` so the
 * decision table can be exercised by a pure-JVM unit test without a real
 * Media3 Player.
 */
class StatsListener(
    private val player: Player,
    private val writer: StatsWriter,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val tracker: PlayTracker = PlayTracker(),
) : Player.Listener {

    private val window = Timeline.Window()

    /** Record the duration of the timeline item at [index], if the player knows it. */
    private fun rememberWindow(index: Int) {
        val timeline = player.currentTimeline
        if (index == C.INDEX_UNSET || index < 0 || index >= timeline.windowCount) return
        timeline.getWindow(index, window)
        tracker.onDurationKnown(window.mediaItem.mediaId, window.durationMs)
    }

    private fun rememberCurrentAndNext() {
        rememberWindow(player.currentMediaItemIndex)
        rememberWindow(player.nextMediaItemIndex)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val current = player.currentMediaItem?.mediaId
        when (playbackState) {
            Player.STATE_READY -> {
                tracker.onDurationKnown(current, player.contentDuration)
                rememberCurrentAndNext()
                // Restored queue, or a replay after STATE_ENDED: no transition
                // announces the item, so open its listen here.
                if (tracker.openTrackId == null) tracker.onItemStarted(current)
            }
            Player.STATE_ENDED -> emit(tracker.onEnded(current), player.currentMediaItem)
            Player.STATE_BUFFERING, Player.STATE_IDLE -> Unit
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = tracker.onPlayingChanged(isPlaying)

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        // Gapless: the next item's duration arrives here (SOURCE_UPDATE) while
        // the playback state stays READY.
        rememberCurrentAndNext()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        // Media3 calls onPositionDiscontinuity for the OLD item first, so the
        // previous listen is already closed when this opens the next one.
        // Only a resumed queue is set with a start position; new queues start at 0.
        val startMs = if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            player.currentPosition
        } else {
            0L
        }
        tracker.onItemStarted(mediaItem?.mediaId, startMs)
        rememberCurrentAndNext()
    }

    @OptIn(UnstableApi::class)
    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        emit(
            tracker.onDiscontinuity(
                reason = reason,
                oldMediaItemIndex = oldPosition.mediaItemIndex,
                newMediaItemIndex = newPosition.mediaItemIndex,
                oldTrackId = oldPosition.mediaItem?.mediaId,
            ),
            oldPosition.mediaItem,
        )
    }

    private fun emit(decision: Emission?, item: MediaItem?) {
        decision ?: return
        val mix = if (item?.isVibe() == true) StatsEvent.MIX_VIBE else null
        scope.launch {
            writer.record(
                track = decision.trackId,
                playedMs = decision.playedMs,
                durationMs = decision.durationMs,
                kind = decision.kind,
                tsMs = nowMs(),
                mix = mix,
            )
        }
    }

    data class Emission(
        val trackId: String,
        val playedMs: Long,
        val durationMs: Long,
        val kind: String,
    )

    internal companion object {
        /**
         * Decide whether to emit a StatsEvent. Returns null when no emission
         * should be made: intra-track seek (user scrubbing within the same
         * item), unresolved duration, missing track id, nothing heard (passed
         * over while paused), or an unrelated discontinuity reason.
         *
         * `listenedMs` may exceed the duration: rewinding replays music.
         *
         * Emits for AUTO_TRANSITION (track played to natural end)
         * AND for SEEK that crosses a media-item boundary (user pressed Next
         * mid-song = skip), and for REMOVE (the current item left the queue
         * mid-song). Intra-track seeks do not emit.
         */
        fun decideEmission(
            reason: Int,
            oldMediaItemIndex: Int,
            newMediaItemIndex: Int,
            listenedMs: Long,
            cachedDurationMs: Long,
            cachedTrackId: String?,
        ): Emission? {
            val crossesItem = oldMediaItemIndex != newMediaItemIndex
            val emitting = when (reason) {
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> true
                Player.DISCONTINUITY_REASON_SEEK -> crossesItem
                // The current item left the queue (setMediaItems for another
                // album, or a swipe-remove): the interrupted listen counts.
                Player.DISCONTINUITY_REASON_REMOVE -> true
                else -> false
            }
            if (!emitting) return null
            if (cachedDurationMs == C.TIME_UNSET || cachedDurationMs <= 0L) return null
            val trackId = cachedTrackId ?: return null
            if (listenedMs <= 0L) return null
            val kind = if (PlayClassifier.isPlay(listenedMs, cachedDurationMs)) "play" else "skip"
            return Emission(
                trackId = trackId,
                playedMs = listenedMs,
                durationMs = cachedDurationMs,
                kind = kind,
            )
        }
    }
}
