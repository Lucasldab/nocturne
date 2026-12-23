package io.nocturne.phone.data

import io.nocturne.phone.data.db.dao.PinDao
import io.nocturne.phone.data.db.entity.PinEntity
import kotlinx.coroutines.flow.first

/**
 * What the user wants done with a track or album: pin, unpin, unsync,
 * didn't-like. The only place the phone writes pins or long-press actions.
 *
 * Every verb runs the same steps in the same order:
 *  1. the local pin row, so the chip updates without a daemon round trip;
 *  2. a pins drain, so the pin line is in pins-phone-<id>.jsonl for the next
 *     Syncthing pass instead of waiting for PlaybackService to start;
 *  3. the action line in actions-phone-<id>.jsonl, when the intent has one.
 *
 * Meaning on the daemon side:
 *  - [pin]: keep it on the phone; a re-pin also clears an unsync override.
 *  - [unpin]: drop the pin. For a track it also unsyncs, so recent/top/loved
 *    buckets cannot keep it resident ("pin off" = get it off my phone).
 *    An album unpin only drops the album pin.
 *  - [unsync]: unpin and take it off the phone; reversible by pinning.
 *  - [didntLike]: delete it everywhere and blacklist it. Destructive; the pin
 *    row is left for the next catalog reconcile to drop.
 *
 * A failed JSONL append leaves the pin row unsynced for the next drain. A
 * failed action line has no such row, so [onActionLost] tells the user.
 */
class TrackIntents(
    private val pinDao: PinDao,
    private val drainPins: suspend () -> Unit,
    private val emitAction: suspend (unit: String, id: String, action: String) -> Boolean,
    private val albumTracks: suspend (albumId: String) -> List<String>,
    private val onActionLost: suspend () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun pin(id: String, unit: String = TRACK) {
        pinDao.upsert(PinEntity(id = id, unit = unit, pinnedAt = now(), synced = false, pinned = true))
        drainPins()
    }

    suspend fun unpin(id: String, unit: String = TRACK) {
        pinDao.setPinned(id = id, pinned = false, ts = now())
        drainPins()
        if (unit == TRACK) emitAll(listOf(id), UNSYNC)
    }

    /** Pin when not pinned, unpin when pinned. @return the new pinned state. */
    suspend fun togglePin(id: String, unit: String = TRACK): Boolean {
        val existing = pinDao.flowAllPinned().first().firstOrNull { it.id == id && it.unit == unit }
        val pinned = existing?.pinned != true
        if (pinned) pin(id, unit) else unpin(id, unit)
        return pinned
    }

    suspend fun unsync(id: String, unit: String = TRACK) {
        val tracks = tracksOf(id, unit)
        (tracks + id).distinct().forEach { pinDao.setPinned(id = it, pinned = false, ts = now()) }
        drainPins()
        emitAll(tracks, UNSYNC)
    }

    suspend fun didntLike(id: String, unit: String = TRACK) {
        emitAll(tracksOf(id, unit), DELETE)
    }

    // The daemon cannot look up albums (its tracks have no album id), so an
    // album goes out as one action per song.
    private suspend fun tracksOf(id: String, unit: String): List<String> =
        if (unit == ALBUM) albumTracks(id) else listOf(id)

    private suspend fun emitAll(ids: List<String>, action: String) {
        val lost = ids.count { !emitAction(TRACK, it, action) }
        if (lost > 0) onActionLost()
    }

    companion object {
        const val TRACK = "track"
        const val ALBUM = "album"
        private const val UNSYNC = "unsync"
        private const val DELETE = "delete"
    }
}
