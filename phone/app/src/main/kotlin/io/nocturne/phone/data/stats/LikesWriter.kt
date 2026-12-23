package io.nocturne.phone.data.stats

import androidx.core.net.toUri
import io.nocturne.phone.data.db.dao.LikeDao
import io.nocturne.phone.data.db.entity.LikeEntity
import io.nocturne.phone.data.prefs.SyncPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Drains the `likes` table to JSONL.
 *
 * Per docs/jsonl-spec.md §3, the file is `likes-phone-<deviceid>.jsonl` at
 * the TOP LEVEL of metaDir (NOT under stats/).
 *
 * Two entry points:
 *   - `record(id, unit, liked)`: upsert + drain — atomic from the UI's
 *     point of view; the caller does not need a separate drain step.
 *   - `drain()`: explicit drain (called from PlaybackService.onCreate to
 *     cover events created while the service was dead).
 */
class LikesWriter(
    private val likeDao: LikeDao,
    private val syncPrefs: SyncPrefs,
    private val fileWriter: JsonlFileWriter,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun record(id: String, unit: String, liked: Boolean): Boolean {
        require(unit == "track" || unit == "album") {
            "unit must be 'track' or 'album', got: $unit"
        }
        likeDao.upsert(
            LikeEntity(
                id = id,
                unit = unit,
                liked = liked,
                likedAt = nowMs(),
                synced = false,
            ),
        )
        // If metaTreeUri is null, the row stays in DB; a later drain (when the
        // user grants the SAF tree URI in first-run) will pick it up. We return
        // true in that case so the UI does not show an error — the local row
        // is durable and the JSONL emission is deferred, not lost.
        return drain() > 0 || syncPrefs.metaTreeUri.first() == null
    }

    // Drains can overlap (service start and a tap); each row goes out once.
    private val mutex = Mutex()

    suspend fun drain(): Int = mutex.withLock { drainPending() }

    private suspend fun drainPending(): Int {
        val treeUriStr = syncPrefs.metaTreeUri.first() ?: return 0
        val treeUri = treeUriStr.toUri()
        val deviceId = syncPrefs.deviceId()
        val pending: List<LikeEntity> = likeDao.unsyncedList()
        var emitted = 0
        for (like in pending) {
            val event = LikeEvent(
                v = 1,
                ts = like.likedAt,
                unit = like.unit,
                id = like.id,
                liked = like.liked,
            )
            val ok = fileWriter.appendLine(
                treeUri = treeUri,
                relativePath = "likes-phone-$deviceId.jsonl",
                event = event,
                serializer = LikeEvent.serializer(),
            )
            if (ok) {
                likeDao.markSynced(like.id, like.unit, like.likedAt)
                emitted++
            }
        }
        return emitted
    }
}
