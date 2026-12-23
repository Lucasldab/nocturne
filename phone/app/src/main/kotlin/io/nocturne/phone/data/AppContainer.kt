package io.nocturne.phone.data

import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import android.content.Context
import androidx.room.Room
import io.nocturne.phone.data.catalog.AlbumArtRepository
import io.nocturne.phone.data.catalog.CatalogImporter
import io.nocturne.phone.data.db.MIGRATION_2_3
import io.nocturne.phone.data.db.MIGRATION_3_4
import io.nocturne.phone.data.db.MIGRATION_4_5
import io.nocturne.phone.data.db.NocturneDatabase
import io.nocturne.phone.data.prefs.SyncPrefs
import io.nocturne.phone.data.stats.ActionsWriter
import io.nocturne.phone.data.stats.DownloadsWriter
import io.nocturne.phone.data.stats.GapsWriter
import io.nocturne.phone.data.stats.JsonlFileWriter
import io.nocturne.phone.data.stats.LikesWriter
import io.nocturne.phone.data.stats.PinsWriter
import io.nocturne.phone.data.stats.StatsWriter
import io.nocturne.phone.data.sync.DownloadStatusReader
import io.nocturne.phone.data.sync.SyncProgressRepository
import io.nocturne.phone.player.QueueRepository

/**
 * Manual DI container — single instance held by NocturneApp.
 *
 * The dependency graph is small, acyclic and shallow, so a Hilt/Dagger
 * framework is unnecessary overhead.
 *
 * The optional `dbOverride` parameter is a test seam: Robolectric tests pass
 * a `Room.inMemoryDatabaseBuilder(...).build()` instance so they don't touch
 * the real `nocturne.db` file.
 */
class AppContainer(
    applicationContext: Context,
    private val dbOverride: NocturneDatabase? = null,
) {
    val appContext: Context = applicationContext

    val db: NocturneDatabase by lazy {
        dbOverride ?: Room.databaseBuilder(
            applicationContext,
            NocturneDatabase::class.java,
            "nocturne.db",
        )
            // Pins and likes are user-generated state. Use explicit Migration objects;
            // destructive migration would silently wipe them on a schema bump.
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .build()
    }

    val syncPrefs: SyncPrefs by lazy { SyncPrefs(applicationContext) }
    val importer: CatalogImporter by lazy { CatalogImporter(db) }

    // Queue persistence across process death + reboot.
    val queueRepository: QueueRepository by lazy { QueueRepository(applicationContext) }

    // Shared SAF append + fsync writer used by the JSONL writers below.
    val jsonlFileWriter: JsonlFileWriter by lazy {
        JsonlFileWriter(applicationContext, syncPrefs)
    }

    // Play/skip JSONL emitter (`stats/phone-<deviceid>.jsonl`).
    val statsWriter: StatsWriter by lazy { StatsWriter(syncPrefs, jsonlFileWriter) }

    // Pin + like JSONL drains. PinsWriter walks the pins table, LikesWriter walks the likes table; both
    // emit one JSONL line per unsynced row to top-level metaDir paths
    // (pins-phone-<deviceid>.jsonl / likes-phone-<deviceid>.jsonl). Triggered
    // from PlaybackService.onCreate and (for likes) directly from UI toggles.
    val pinsWriter: PinsWriter by lazy {
        PinsWriter(db.pinDao(), syncPrefs, jsonlFileWriter)
    }
    val likesWriter: LikesWriter by lazy {
        LikesWriter(db.likeDao(), syncPrefs, jsonlFileWriter)
    }

    // Long-press unsync/delete fire-and-forget writer. Phone UI calls
    // emit*; daemon ingests on next cycle.
    val actionsWriter: ActionsWriter by lazy {
        ActionsWriter(syncPrefs, jsonlFileWriter)
    }

    // Pin / unpin / unsync / didn't-like: the pin row, the pins drain and the
    // action line, always together. View models go through this, never the
    // writers above.
    val trackIntents: TrackIntents by lazy {
        TrackIntents(
            pinDao = db.pinDao(),
            drainPins = { pinsWriter.drain() },
            emitAction = { unit, id, action -> actionsWriter.emit(unit, id, action) },
            albumTracks = { albumId -> db.trackDao().listByAlbum(albumId).map { it.id } },
            onActionLost = {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        applicationContext,
                        "Could not send that to hearth, try again.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            },
        )
    }

    /** What the last catalog / manifest import saw. Lives as long as the process. */
    class ReconcileState {
        val mutex = Mutex()
        var catalogMtime = 0L
        var manifestMtime = 0L
    }
    val reconcileState = ReconcileState()

    /** False until the browser has shown once in this process (see BrowserRoot). */
    var browserShown = false

    // Process-lifetime scope for writes that must outlive the screen that
    // asked for them (e.g. a staged unpin committed while its ViewModel is
    // being cleared).
    val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    // Friction log: one line per gap the user types. Never ingested by the
    // daemon — read by the PM review agent (docs/gaps-triage.md).
    val gapsWriter: GapsWriter by lazy { GapsWriter(syncPrefs, jsonlFileWriter) }

    // Set by MainActivity when launched from the "Log a gap" shortcut;
    // BrowserRoot opens the sheet and clears it.
    val gapRequests = kotlinx.coroutines.flow.MutableStateFlow(false)

    // Phone-initiated download request drain. Writes pending Room rows
    // (`state = "pending"`) to `downloads-phone-<deviceid>.jsonl`; the
    // desktop daemon's `download` subcommand consumes the JSONL and shells
    // out to flacget. Status echoes back via downloadStatusReader.
    val downloadsWriter: DownloadsWriter by lazy {
        DownloadsWriter(db.downloadDao(), syncPrefs, jsonlFileWriter)
    }
    val downloadStatusReader: DownloadStatusReader by lazy {
        DownloadStatusReader(applicationContext, db.downloadDao(), syncPrefs)
    }

    // Embedded album-art reader (cached). AlbumRow uses this to render real
    // covers from the audio file's APIC / METADATA_BLOCK_PICTURE bytes via
    // MediaMetadataRetriever — no Coil dependency.
    val albumArt: AlbumArtRepository by lazy {
        AlbumArtRepository(applicationContext, db, syncPrefs)
    }

    // SAF-based pinned-track download progress probe. Stat-only, no network:
    // reads the size of `.syncthing.<basename>.tmp`
    // staging files via SAF and divides by catalog sizeBytes for a 0..1
    // fraction. Powers the per-row PIN chip percentage and the SyncScreen
    // dashboard.
    val syncProgress: SyncProgressRepository by lazy {
        SyncProgressRepository(applicationContext, db, syncPrefs)
    }
}
