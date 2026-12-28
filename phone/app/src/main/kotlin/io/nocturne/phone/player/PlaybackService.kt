package io.nocturne.phone.player

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.nocturne.phone.MainActivity
import kotlinx.coroutines.flow.first
import io.nocturne.phone.NocturneApp
import io.nocturne.phone.data.stats.StatsListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.nocturne.phone.ui.system.StatsAggregator
import io.nocturne.phone.ui.system.loadPhoneStats
import kotlinx.coroutines.Job
import kotlin.random.Random

/**
 * Media3 MediaSessionService.
 *
 * Owns a single ExoPlayer instance configured with:
 *   - setAudioAttributes(USAGE_MEDIA + CONTENT_TYPE_MUSIC, handleAudioFocus = true)
 *     → audio focus on play, transient duck on incoming call, stop on
 *     permanent loss. Internal AudioFocusRequest is built by Media3.
 *   - handleAudioBecomingNoisy=true — BT/headphone unplug auto-pause. Media3
 *     registers an internal BroadcastReceiver for ACTION_AUDIO_BECOMING_NOISY.
 *   - WAKE_MODE_LOCAL (see onCreate).
 *   - No gapless override — ExoPlayer's gapless playback is on by default.
 *
 * Deliberately avoided:
 *   - No manual FGS promotion — MediaSessionService manages FGS lifecycle.
 *   - No custom BroadcastReceiver for becoming-noisy.
 *   - No custom AudioFocusRequest state machine.
 *
 * Queue persistence:
 *   1. ResumptionCallback.onPlaybackResumption reads QueueRepository via
 *      PlaybackResumption (reboot resumption).
 *   2. A Player.Listener emits queue snapshots into a Channel that is debounced
 *      500ms before writing to QueueRepository.saveQueue (avoids write storms
 *      on rapid seek / track transitions).
 *   3. Shuffle mode, repeat mode and ExoPlayer's shuffle play order ride
 *      along in the snapshot and are re-applied once Media3 has set the
 *      resumed items (see applyPendingRestore) — otherwise a process death
 *      (e.g. switching Android user profiles) brought back the song but
 *      dropped shuffle / repeat.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Channel for debounced queue persistence. Capacity CONFLATED keeps only
    // the latest snapshot (older ones are overwritten before the debounce fires).
    private val queueSaveChannel = Channel<SavedQueue>(Channel.CONFLATED)

    // Modes + shuffle order from the last onPlaybackResumption, waiting for
    // Media3 to setMediaItems the resumed queue. They can't be applied up
    // front: setMediaItems replaces ExoPlayer's shuffle order with a fresh
    // random one, and flipping modes on the still-empty player would emit an
    // empty-queue snapshot. Main thread only.
    private var pendingRestore: PlaybackResumption.Restored? = null

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()

        val container = (application as NocturneApp).container
        val queueRepository = container.queueRepository
        val trackDao = container.db.trackDao()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(UnstableContentDataSource.Factory(contentResolver)),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Wake mode: explicit LOCAL acquires a partial wake-lock while
            // playback is active. Without this, CPU sleep on screen-off can
            // stall the decoder mid-track on GrapheneOS / aggressively-doze
            // devices (the original "stopped while working out" bug).
            // Released automatically on pause/stop. Local files only — no
            // network, so WAKE_MODE_LOCAL (not WAKE_MODE_NETWORK) is correct.
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        // Keep play-next / add-to-queue meaningful with shuffle on (the
        // default order scatters inserted items at random). See QueueShuffleOrder.
        player.setShuffleOrder(QueueShuffleOrder())

        // Surface playback errors via Toast AND auto-skip on missing file.
        // Without this the player silently transitions to STATE_ENDED on URI
        // failure / format failure / permission failure and the user sees
        // nothing but a play→pause flicker. With auto-skip, queueing a track
        // whose audio file isn't synced to the phone yet (Syncthing-Fork
        // still pulling) jumps to the next loadable item instead of stalling.
        //
        // Toast debounce: a cascade of N missing files would otherwise spam N
        // toasts. We collapse consecutive missing-file events within a 5s
        // window into a single counted toast: 'Skipped N tracks — files not on
        // phone yet'.
        player.addListener(object : Player.Listener {
            private var lastMissingToastMs = 0L
            private var skippedCount = 0
            private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            private val toastWindowMs = 5_000L
            private val missingGuard = MissingFileGuard()

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) missingGuard.onPlayable()
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val item = player.currentMediaItem
                val uri = item?.localConfiguration?.uri?.toString() ?: "<no item>"
                val title = item?.mediaMetadata?.title?.toString() ?: "?"
                android.util.Log.e("nocturne", "Player error ${error.errorCodeName}: ${error.message} | URI: $uri", error)

                val isMissingFile =
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED

                if (!isMissingFile) {
                    val toast = "Player error ${error.errorCodeName}: ${error.message}"
                    mainHandler.post {
                        android.widget.Toast.makeText(applicationContext, toast, android.widget.Toast.LENGTH_LONG).show()
                    }
                    return
                }

                // Missing file — auto-skip first, then suppress repeat toasts
                // within the rolling 5s window.
                val queueSize = player.mediaItemCount
                val canRecover = queueSize > 1
                if (canRecover && !missingGuard.shouldSkip(queueSize)) {
                    mainHandler.post {
                        val toast = "Stopped: none of the $queueSize queued songs could be read."
                        android.widget.Toast.makeText(applicationContext, toast, android.widget.Toast.LENGTH_LONG).show()
                        skippedCount = 0
                    }
                    return
                }
                mainHandler.post {
                    if (canRecover) {
                        // Follows shuffle order, and wraps only with repeat-all
                        // on. At the end of the queue: stay stopped, as after
                        // any last song.
                        try {
                            if (player.hasNextMediaItem()) {
                                player.seekToNextMediaItem()
                                // Keeps playWhenReady, so a paused player stays paused.
                                player.prepare()
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("nocturne", "auto-skip failed: ${e.message}", e)
                        }
                    }

                    val now = System.currentTimeMillis()
                    val withinWindow = now - lastMissingToastMs < toastWindowMs

                    if (!canRecover) {
                        // Single-item queue — nothing else to skip to.
                        val toast = "'$title' is not on the phone yet. Wait for Syncthing to finish."
                        android.widget.Toast.makeText(applicationContext, toast, android.widget.Toast.LENGTH_LONG).show()
                        skippedCount = 0
                        return@post
                    }

                    if (!withinWindow) {
                        // Start of a new cascade — show the first toast immediately,
                        // reset the counter so any follow-ups accumulate cleanly.
                        skippedCount = 1
                        lastMissingToastMs = now
                        val toast = "Skipping '$title' — file not on phone yet."
                        android.widget.Toast.makeText(applicationContext, toast, android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        // Inside the window — silent count.
                        skippedCount++
                        lastMissingToastMs = now
                    }
                }
            }
        })

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(buildSessionActivityIntent())
            .setCallback(ResumptionCallback(queueRepository, trackDao, container.syncPrefs))
            .build()

        // ExoPlayer parses embedded APIC frames and fires onMediaMetadataChanged
        // with the raw art bytes. We scale them down to 300x300 JPEG q=85
        // (ArtworkLoader) and re-publish via player.replaceMediaItem so the lock-screen /
        // notification surface receives Binder-IPC-safe bytes.
        player.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(metadata: MediaMetadata) {
                // Snapshot mediaId at listener entry. The artwork-scaling
                // coroutine below may resume AFTER an auto-skip (missing-file
                // → seekToNextMediaItem) has advanced the player. Without this
                // guard, replaceMediaItem(currentIndex, updated) would clobber
                // the NEW track's metadata with the OLD track's title/artist
                // — visible as the queue row showing the past song's name.
                val capturedMediaId = player.currentMediaItem?.mediaId ?: return
                val raw = metadata.artworkData
                serviceScope.launch {
                    val finalBytes: ByteArray? = if (raw != null) {
                        val scaled = ArtworkLoader.scaleTo300(raw) ?: return@launch
                        // Guard: if the bytes didn't actually change (already scaled),
                        // skip the replaceMediaItem to avoid a redundant listener cycle.
                        if (scaled.contentEquals(raw)) return@launch
                        scaled
                    } else {
                        // Opus residents have no embedded art — fall back to the
                        // cover.jpg sidecar the daemon hardlinks alongside each
                        // album. Without this branch the lock-screen / media
                        // notification surface stays blank for transcoded tracks.
                        val albumId = trackDao.byId(capturedMediaId)?.albumId ?: return@launch
                        val bytes = container.albumArt.loadSidecarBytes(albumId) ?: return@launch
                        ArtworkLoader.scaleTo300(bytes) ?: bytes
                    }
                    withContext(Dispatchers.Main) {
                        // Bail if the player moved on while we were loading.
                        if (player.currentMediaItem?.mediaId != capturedMediaId) return@withContext
                        val current = player.currentMediaItem ?: return@withContext
                        val updated = current.buildUpon()
                            .setMediaMetadata(
                                metadata.buildUpon()
                                    .setArtworkData(
                                        finalBytes,
                                        MediaMetadata.PICTURE_TYPE_FRONT_COVER,
                                    )
                                    .build(),
                            )
                            .build()
                        // Index read now, not at listener entry: the queue may
                        // have been reordered meanwhile, and a stale index would
                        // overwrite another song with a copy of this one.
                        player.replaceMediaItem(player.currentMediaItemIndex, updated)
                    }
                }
            }

            // --- queue persistence ---
            // Every salient state change emits a snapshot into queueSaveChannel.
            // The channel is CONFLATED so rapid events only keep the latest.
            // The debounce(500ms) downstream coalesces bursts into a single write.

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                enqueueSnapshot(player)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                enqueueSnapshot(player)
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                enqueueSnapshot(player)
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                enqueueSnapshot(player)
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                // Queue edits (add / remove / move / setShuffleOrder) don't
                // always transition the current item, so persist them here.
                if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
                applyPendingRestore(player)
                keepPlayNextNext(player)
                if (newQueue && player.mediaItemCount > 0) {
                    newQueue = false
                    // A vibe mix comes in its play order, with shuffle on too.
                    if (player.getMediaItemAt(0).isVibe()) {
                        skipShuffleJob?.cancel()
                        val order = IntArray(player.mediaItemCount) { it }
                        player.setShuffleOrder(QueueShuffleOrder(order, System.currentTimeMillis()))
                    } else {
                        playSkippedLater(player)
                    }
                }
                enqueueSnapshot(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // Capture position on pause so resumption starts at the right spot.
                if (!isPlaying) enqueueSnapshot(player)
            }
        })

        // Play/skip JSONL emission. Hosted on serviceScope (FGS — Doze-immune)
        // so writes survive when the screen is off. Writes go to the SAF tree
        // URI from SyncPrefs.metaTreeUri; if not provisioned the writer drops
        // events silently.
        val statsWriter = container.statsWriter
        player.addListener(StatsListener(player, statsWriter, serviceScope))

        // Drain any pending pin/download events on service start.
        // The serviceScope (FGS) hosts the drain so it survives Doze; if metaTreeUri
        // is not yet provisioned (first run), drain returns 0 and the rows stay
        // unsynced for the next attempt.
        serviceScope.launch {
            container.pinsWriter.drain()
            runCatching { container.downloadsWriter.drain() }
        }

        // Consume the debounced channel and write to DataStore on the IO dispatcher.
        serviceScope.launch {
            queueSaveChannel.consumeAsFlow()
                .debounce(500L)
                .collect { snapshot -> queueRepository.saveQueue(snapshot) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    // Media3 1.10 still crashes when a background start (e.g. MediaButton
    // broadcast on cold boot) lands with no playback to perform: onStartCommand
    // routes to stopSelfSafely, which calls startForeground() with a tombstone
    // notification to satisfy the FGS-must-promote contract — Android 12+
    // denies the promotion and throws. Swallow the denial and stop cleanly.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            super.onStartCommand(intent, flags, startId)
        } catch (e: IllegalStateException) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                e !is android.app.ForegroundServiceStartNotAllowedException
            ) {
                throw e
            }
            android.util.Log.w("nocturne", "FGS promotion denied during graceful stop — ignoring", e)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User swiped the app away from recents. Only stop the service if the
        // queue is genuinely empty — leaving it alive while paused preserves
        // the lock-screen notification + instant resume on tap. The service
        // self-destructs anyway when audio focus is lost permanently.
        val player = mediaSession?.player
        if (player == null || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        queueSaveChannel.close()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    private fun buildSessionActivityIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * Snapshot the player's current queue state and send it to the debounced
     * save channel. Called from Player.Listener callbacks (main thread);
     * the channel send is non-blocking (CONFLATED — drops older pending).
     */
    private fun enqueueSnapshot(player: Player) {
        val mediaIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        val snapshot = SavedQueue(
            mediaIds = mediaIds,
            currentIndex = player.currentMediaItemIndex.coerceAtLeast(0),
            currentPositionMs = player.currentPosition.coerceAtLeast(0L),
            shuffleMode = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            shuffleOrder = shufflePlayOrder(player.currentTimeline, mediaIds.size),
            vibe = mediaIds.indices.filter { player.getMediaItemAt(it).isVibe() },
        )
        // trySend on CONFLATED channel: never blocks, never returns false
        // (oldest pending is replaced). Safe to call from main thread.
        queueSaveChannel.trySend(snapshot)
    }

    /**
     * ExoPlayer's shuffle play order (window indices, first to last). The
     * timeline reports it even while shuffle is off, so it is kept across
     * shuffle toggles just like ExoPlayer keeps it. Empty if the timeline and
     * queue disagree in size (mid-update), which restores as "unknown".
     */
    private fun shufflePlayOrder(timeline: Timeline, itemCount: Int): List<Int> {
        if (timeline.windowCount != itemCount || itemCount == 0) return emptyList()
        val order = ArrayList<Int>(itemCount)
        var i = timeline.getFirstWindowIndex(/* shuffleModeEnabled = */ true)
        while (i != C.INDEX_UNSET && order.size < itemCount) {
            order.add(i)
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, /* shuffleModeEnabled = */ true)
        }
        return if (order.size == itemCount) order else emptyList()
    }

    // Set when the user starts a queue, until its items reach the player.
    // A resumed queue does not set it: it keeps its saved order. Main thread.
    private var newQueue = false
    private var skipShuffleJob: Job? = null

    /**
     * Push often-skipped songs back in the new queue's shuffle order. Reading
     * the play log takes a moment, so playback starts first and only songs
     * after the current one move.
     */
    private fun playSkippedLater(player: ExoPlayer) {
        skipShuffleJob?.cancel()
        skipShuffleJob = serviceScope.launch {
            val stats = runCatching {
                loadPhoneStats(
                    (application as NocturneApp).container,
                    windowMs = StatsAggregator.QUICK_SKIP_WINDOW_MS,
                )
            }.getOrNull() ?: return@launch
            withContext(Dispatchers.Main) {
                val order = shufflePlayOrder(player.currentTimeline, player.mediaItemCount)
                val later = SkipShuffle.reorder(order, player.currentMediaItemIndex, Random.Default) { i ->
                    val item = player.getMediaItemAt(i)
                    // Songs queued by hand play where they were put.
                    if (item.queuedBy() != null) 0 else SkipShuffle.delay(
                        plays = stats.perTrackPlays[item.mediaId] ?: 0,
                        quickSkips = stats.perTrackQuickSkips[item.mediaId] ?: 0,
                    )
                } ?: return@withContext
                player.setShuffleOrder(QueueShuffleOrder(later.toIntArray(), System.currentTimeMillis()))
            }
        }
    }

    private var lastItemCount = 0

    /**
     * "Play next" onto the end of the list looks like "add to queue" to
     * [QueueShuffleOrder], which sees only indices, so with shuffle on the song
     * went last. The items say which it was; move them behind the current one.
     */
    private fun keepPlayNextNext(player: ExoPlayer) {
        val count = player.mediaItemCount
        val grew = count > lastItemCount
        lastItemCount = count
        if (!grew) return
        val order = shufflePlayOrder(player.currentTimeline, count)
        val fixed = QueueOps.playNextTailOrder(order, player.currentMediaItemIndex) { i ->
            player.getMediaItemAt(i).queuedBy() == QueueOps.QUEUED_NEXT
        } ?: return
        player.setShuffleOrder(QueueShuffleOrder(fixed.toIntArray(), System.currentTimeMillis()))
    }

    /**
     * One-shot: the first playlist change after a resumption either is the
     * resumed queue (re-apply shuffle order + modes) or something else the
     * user started (drop the stale restore). Called on the main thread from
     * onTimelineChanged.
     */
    private fun applyPendingRestore(player: ExoPlayer) {
        val pending = pendingRestore ?: return
        if (player.mediaItemCount == 0) return
        pendingRestore = null
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (ids != pending.mediaIds) return
        pending.shuffleOrder
            ?.takeIf { it.size == player.mediaItemCount }
            ?.let { player.setShuffleOrder(QueueShuffleOrder(it, System.currentTimeMillis())) }
        player.repeatMode = pending.repeatMode
        player.shuffleModeEnabled = pending.shuffleMode
    }

    /**
     * MediaSession callback that reads QueueRepository on playback resumption
     * (e.g. reboot + media-button / BT reconnect).
     */
    private inner class ResumptionCallback(
        private val queueRepository: QueueRepository,
        private val trackDao: io.nocturne.phone.data.db.dao.TrackDao,
        private val syncPrefs: io.nocturne.phone.data.prefs.SyncPrefs,
    ) : MediaSession.Callback {

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            newQueue = true
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // Media3 calls this on the main thread; hand off to the service
            // scope so DataStore and Room reads don't block it.
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                try {
                    val saved = queueRepository.loadQueue()
                    val musicUri = syncPrefs.musicTreeUri.first()?.toUri()
                    val restored = PlaybackResumption.restore(saved, trackDao, musicUri)
                    // Stage modes + shuffle order before Media3 sees the items,
                    // so the timeline listener is armed when setMediaItems lands.
                    withContext(Dispatchers.Main) {
                        pendingRestore = restored.takeIf { it.mediaIds.isNotEmpty() }
                    }
                    future.set(restored.items)
                } catch (_: Exception) {
                    // Never propagate exceptions to Media3's callback — return empty queue.
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(
                            emptyList<MediaItem>(),
                            0,
                            0L,
                        ),
                    )
                }
            }
            return future
        }
    }
}
