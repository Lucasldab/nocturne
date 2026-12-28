package io.nocturne.phone.player

import android.content.ComponentName
import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import io.nocturne.phone.data.AppContainer
import io.nocturne.phone.data.catalog.EnergyScores
import io.nocturne.phone.data.db.entity.TrackEntity
import io.nocturne.phone.ui.browser.mainGenre
import io.nocturne.phone.ui.system.StatsAggregator
import io.nocturne.phone.ui.system.loadPhoneStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Owns the MediaController <-> PlaybackService binder.
 *
 * Lifecycle:
 *   - connect(): build the controller via MediaController.Builder(...).buildAsync().
 *     Result is a ListenableFuture<MediaController>; we add a directExecutor
 *     listener that publishes the controller into _controller (StateFlow).
 *   - disconnect(): call MediaController.releaseFuture so the binder is
 *     released even if the future never completed.
 *   - onCleared(): always disconnect (second safety net after DisposableEffect).
 *
 * The UI observes `controller` (nullable until bind completes) and disables
 * playback affordances while it's null.
 *
 * DisposableEffect in BrowserRoot pairs connect/disconnect; onCleared() is the
 * second safety net to prevent binder leaks.
 */
@OptIn(UnstableApi::class)
class PlayerViewModel(
    private val container: AppContainer,
) : ViewModel() {

    // Always the Application context (AppContainer.appContext = applicationContext);
    // never an Activity. Lint can't infer this through the container indirection.
    @android.annotation.SuppressLint("StaticFieldLeak")
    private val context: Context = container.appContext
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val _controller = MutableStateFlow<MediaController?>(null)
    val controller: StateFlow<MediaController?> = _controller.asStateFlow()

    fun connect() {
        if (controllerFuture != null) return  // idempotent
        val token = SessionToken(
            context,
            ComponentName(context, PlaybackService::class.java),
        )
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                // get() is non-blocking here because the listener fires once
                // the future is done.
                _controller.value = future.get()
            },
            MoreExecutors.directExecutor(),
        )
    }

    fun disconnect() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        _controller.value = null
    }

    /** DB lookup for the current MediaController item — used by NowPlaying
     *  to pull format / bitrate / size into the file-info card. */
    suspend fun getTrack(id: String): TrackEntity? =
        container.db.trackDao().byId(id)

    /** Long-press unsync from the mini-player / queue. */
    fun unsyncTrack(trackId: String) {
        viewModelScope.launch { container.trackIntents.unsync(trackId) }
    }

    /** Long-press "didn't like it" from the mini-player / queue. */
    fun deleteTrack(trackId: String) {
        viewModelScope.launch { container.trackIntents.didntLike(trackId) }
    }

    /** Play a single track without queueing siblings. */
    fun playSingleTrack(track: TrackEntity) {
        val c = _controller.value ?: return  // not yet connected
        if (!track.isResident) {
            toastNotDownloaded()
            return
        }
        viewModelScope.launch {
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            if (musicUri == null) {
                toastPickMusicFolder()
                return@launch
            }
            val item = track.toMediaItem(musicTreeUri = musicUri)
            c.setMediaItems(listOf(item), 0, /* startPositionMs = */ 0L)
            c.prepare()
            c.play()
        }
    }

    /**
     * Start a vibe mix from [trackId]: that song, then others on the phone that
     * are close to it in genre and energy ([VibeShuffle]). If it is already
     * playing it plays on, and only the rest of the queue is replaced.
     */
    fun playVibe(trackId: String) {
        val c = _controller.value ?: return
        viewModelScope.launch {
            val tracks = container.db.trackDao().listAll().filter { it.isResident }
            val byId = tracks.associateBy { it.id }
            val seed = byId[trackId]
            if (seed == null) {
                toastNotDownloaded()
                return@launch
            }
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            if (musicUri == null) {
                toastPickMusicFolder()
                return@launch
            }
            val stats = loadPhoneStats(container, windowMs = StatsAggregator.QUICK_SKIP_WINDOW_MS)
            val order = withContext(Dispatchers.IO) {
                val scores = container.syncPrefs.metaTreeUri.first()
                    ?.let { EnergyScores.load(context, it) } ?: EnergyScores.EMPTY
                VibeShuffle.build(seed.toSong(), tracks.map { it.toSong() }, scores, Random.Default) { id ->
                    SkipShuffle.delay(stats.perTrackPlays[id] ?: 0, stats.perTrackQuickSkips[id] ?: 0)
                }
            }
            val items = order.map { byId.getValue(it).toMediaItem(musicTreeUri = musicUri).markVibe() }
            val playing = c.playbackState == Player.STATE_READY || c.playbackState == Player.STATE_BUFFERING
            if (playing && c.currentMediaItem?.mediaId == trackId) {
                c.removeMediaItems(c.currentMediaItemIndex + 1, c.mediaItemCount)
                c.removeMediaItems(0, c.currentMediaItemIndex)
                c.addMediaItems(items.drop(1))
            } else {
                c.setMediaItems(items, 0, /* startPositionMs = */ 0L)
                c.prepare()
            }
            c.play()
        }
    }

    private fun TrackEntity.toSong() = VibeShuffle.Song(
        id = id,
        genre = mainGenre,
        artist = artist.firstOrNull().orEmpty(),
    )

    private fun toastNotDownloaded() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(
                context,
                "Track not downloaded yet — wait for sync to complete.",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun toastPickMusicFolder() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(
                context,
                "Pick the music folder first: ◇ > sync.",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Play [startTrack] in the context of [allTracks], preserving list order
     * (no album-cohesion reorder). Anything after the start track plays next,
     * making the Tracks tab behave like one continuous playlist when tapped.
     */
    fun playFromList(allTracks: List<TrackEntity>, startTrack: TrackEntity) {
        val c = _controller.value ?: return
        if (!startTrack.isResident) {
            toastNotDownloaded()
            return
        }
        viewModelScope.launch {
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            if (musicUri == null) {
                toastPickMusicFolder()
                return@launch
            }
            // Resident-only queue. Non-resident tracks never reach ExoPlayer;
            // "next track" is the next downloaded track in list order.
            val resident = allTracks.filter { it.isResident }
            if (resident.isEmpty()) {
                toastNotDownloaded()
                return@launch
            }
            val startIdx = resident.indexOfFirst { it.id == startTrack.id }
                .takeIf { it >= 0 } ?: 0
            val items = resident.map { it.toMediaItem(musicTreeUri = musicUri) }
            c.setMediaItems(items, startIdx, /* startPositionMs = */ 0L)
            c.prepare()
            c.play()
        }
    }

    /**
     * Shuffle [tracks], starting anywhere. Turns shuffle on, so the service
     * moves often-skipped songs back like in any other shuffled queue.
     */
    fun playShuffled(tracks: List<TrackEntity>) {
        val start = tracks.filter { it.isResident }.randomOrNull()
        if (start == null) {
            toastNotDownloaded()
            return
        }
        _controller.value?.shuffleModeEnabled = true
        playFromList(tracks, start)
    }

    /**
     * "Add to queue": append [tracks] (resident ones, in order) to the end of
     * the queue without disturbing playback. Empty queue → they just play.
     */
    fun addToQueue(tracks: List<TrackEntity>) = queueTracks(tracks, QueueOps.QUEUED_END)

    /**
     * "Play next": insert [tracks] right after the current item — after any
     * earlier play-next items, so repeated play-next taps play in tap order.
     * With shuffle on, [QueueShuffleOrder] keeps them next in play order too.
     */
    fun playNext(tracks: List<TrackEntity>) = queueTracks(tracks, QueueOps.QUEUED_NEXT)

    fun enqueueTrack(track: TrackEntity) = addToQueue(listOf(track))

    fun playNextTrack(track: TrackEntity) = playNext(listOf(track))

    private fun queueTracks(tracks: List<TrackEntity>, queuedBy: String) {
        val c = _controller.value ?: return
        val resident = tracks.filter { it.isResident }
        if (resident.isEmpty()) {
            toastNotDownloaded()
            return
        }
        viewModelScope.launch {
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            if (musicUri == null) {
                toastPickMusicFolder()
                return@launch
            }
            val items = resident.map { it.toMediaItem(musicTreeUri = musicUri).markQueued(queuedBy) }
            if (c.mediaItemCount == 0) {
                c.setMediaItems(items, 0, /* startPositionMs = */ 0L)
                c.prepare()
                c.play()
                return@launch
            }
            if (queuedBy == QueueOps.QUEUED_NEXT) {
                val at = QueueOps.playNextInsertIndex(c.currentMediaItemIndex, c.mediaItemCount) { i ->
                    c.getMediaItemAt(i).queuedBy() == QueueOps.QUEUED_NEXT
                }
                c.addMediaItems(at, items)
            } else {
                c.addMediaItems(items)
            }
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        }
    }

    // -------------------------------------------------------------------------
    // Mini-player hold-to-unpin. The long-press stages the unpin and the UI
    // shows an undo snackbar; the write happens on commit (snackbar gone or
    // screen left) through TrackIntents.unsync like every other unsync.
    // Undo writes nothing, so the pin is left exactly as it was.
    // -------------------------------------------------------------------------

    private val pendingUnpins = PendingUnpins { id ->
        container.appScope.launch { container.trackIntents.unsync(id) }
    }

    fun stageUnpin(trackId: String): Long = pendingUnpins.stage(trackId)

    fun undoUnpin(token: Long): Boolean = pendingUnpins.undo(token)

    fun commitUnpin(token: Long) = pendingUnpins.commit(token)

    /** Tap a track within an album → queue the album from that track forward. */
    fun playAlbumFromTrack(tracks: List<TrackEntity>, startTrack: TrackEntity) {
        val c = _controller.value ?: return  // not yet connected
        if (!startTrack.isResident) {
            toastNotDownloaded()
            return
        }
        viewModelScope.launch {
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            if (musicUri == null) {
                toastPickMusicFolder()
                return@launch
            }
            // Resident-only album queue. Non-resident tracks never reach
            // ExoPlayer, so playback flows through downloaded tracks only.
            val resident = tracks.filter { it.isResident }
            if (resident.isEmpty()) {
                toastNotDownloaded()
                return@launch
            }
            val (items, startIndex) = AlbumQueueBuilder.buildFromTrack(resident, startTrack, musicUri)
            android.util.Log.d(
                "nocturne",
                "playAlbumFromTrack: tracks=${tracks.size} resident=${resident.size} startIdx=$startIndex first.uri=${items.firstOrNull()?.localConfiguration?.uri} musicTree=$musicUri trackPath=${startTrack.path}",
            )
            c.setMediaItems(items, startIndex, /* startPositionMs = */ 0L)
            c.prepare()
            c.play()
        }
    }

    /**
     * Enable album-unit shuffle.
     *
     * Builds the flat MediaItem list in album-cohesive shuffled order (albums
     * shuffled as units; tracks within each album stay in track-number order)
     * and queues it via setMediaItems. Setting shuffleModeEnabled = true makes
     * the UI shuffle indicator reflect state, while the queue itself already
     * encodes the album-unit permutation (avoiding ExoPlayer's per-track
     * random shuffle).
     *
     * Note: MediaController (IPC proxy) does not expose setShuffleOrder
     * (an ExoPlayer-only API). The album-unit order is therefore embedded
     * directly in the MediaItem sequence — same observable effect.
     *
     * Caller responsibility: pass `albumGroups` already ordered by track-
     * number within each group. The browser screens already do this via
     * pagedByAlbum / listByAlbum.
     *
     * Seed defaults to `System.currentTimeMillis()` so each invocation
     * produces a fresh shuffle. Pass an explicit seed in tests for
     * determinism.
     */
    fun enableAlbumShuffle(
        albumGroups: List<List<TrackEntity>>,
        seed: Long = System.currentTimeMillis(),
    ) {
        val c = _controller.value ?: return
        // Drop non-resident tracks; drop now-empty groups so shuffle doesn't
        // pick a phantom album.
        val residentGroups = albumGroups
            .map { g -> g.filter { it.isResident } }
            .filter { it.isNotEmpty() }
        val flat = residentGroups.flatten()
        if (flat.isEmpty()) return

        // Build album-unit shuffled index permutation, then reorder the flat
        // list according to that permutation.
        val indices = AlbumUnitShuffle.buildShuffledIndices(residentGroups, seed)
        viewModelScope.launch {
            val musicUri = container.syncPrefs.musicTreeUri.first()?.toUri()
            val shuffledItems = indices.map { flat[it].toMediaItem(musicTreeUri = musicUri) }
            c.setMediaItems(shuffledItems, /* startIndex = */ 0, /* startPositionMs = */ 0L)
            c.shuffleModeEnabled = true
            c.prepare()
            c.play()
        }
    }

    /** Disable shuffle (returns to the natural queue order). */
    fun disableShuffle() {
        _controller.value?.shuffleModeEnabled = false
    }

    /**
     * Cycle repeat mode OFF -> ALL -> ONE -> OFF.
     */
    fun cycleRepeat() {
        val c = _controller.value ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else /* REPEAT_MODE_ONE */ -> Player.REPEAT_MODE_OFF
        }
    }

    override fun onCleared() {
        pendingUnpins.commitAll()
        disconnect()
    }
}

class PlayerVMFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        PlayerViewModel(container) as T
}
