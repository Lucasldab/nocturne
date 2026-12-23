package io.nocturne.phone.ui.system

import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.nocturne.phone.data.AppContainer
import io.nocturne.phone.data.catalog.ManifestJson
import io.nocturne.phone.data.catalog.TrackHistory
import io.nocturne.phone.data.db.entity.TrackEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * single ViewModel for the four System sub-screens.
 *
 * Exposes three StateFlows:
 *  - [rotation]: bucket roll-up + cap/used totals from manifest.json
 *  - [stats]: 7d window aggregate over phone-<deviceid>.jsonl
 *  - [topPlayedTracks]: TrackEntity lookup map for the top-played list (so
 *    the Stats screen can render real titles instead of sha256 prefixes)
 *
 * No direct network calls — all I/O goes through the user-granted SAF tree
 * URI and Room.
 *
 * `refreshRotation()` and `refreshStats()` are idempotent; the screens call
 * them in a `LaunchedEffect(Unit)` so re-entry rebuilds the view.
 */
class SystemViewModel(private val container: AppContainer) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }

    private val _rotation = MutableStateFlow(RotationView.empty)
    val rotation: StateFlow<RotationView> = _rotation.asStateFlow()

    private val _stats = MutableStateFlow(StatsView.empty())
    val stats: StateFlow<StatsView> = _stats.asStateFlow()

    private val _topPlayedTracks = MutableStateFlow<Map<String, TrackEntity>>(emptyMap())
    val topPlayedTracks: StateFlow<Map<String, TrackEntity>> = _topPlayedTracks.asStateFlow()

    private val _history = MutableStateFlow(TrackHistory.EMPTY)
    val history: StateFlow<TrackHistory> = _history.asStateFlow()

    private val _topArtists = MutableStateFlow<List<TopGroupRow>>(emptyList())
    val topArtists: StateFlow<List<TopGroupRow>> = _topArtists.asStateFlow()

    private val _topGenres = MutableStateFlow<List<TopGroupRow>>(emptyList())
    val topGenres: StateFlow<List<TopGroupRow>> = _topGenres.asStateFlow()

    private val _statsWindow = MutableStateFlow(StatsWindow.Week)
    val statsWindow: StateFlow<StatsWindow> = _statsWindow.asStateFlow()

    fun refreshRotation() {
        viewModelScope.launch {
            val manifest = withContext(Dispatchers.IO) { loadManifest() }
            val tracksById: Map<String, TrackEntity> = withContext(Dispatchers.IO) {
                if (manifest == null) {
                    emptyMap()
                } else {
                    val ids = manifest.resident.map { it.id }.toSet()
                    val dao = container.db.trackDao()
                    buildMap {
                        ids.forEach { id -> dao.byId(id)?.let { put(id, it) } }
                    }
                }
            }
            _rotation.value = RotationAggregator.aggregate(manifest, tracksById)
        }
    }

    fun setStatsWindow(window: StatsWindow) {
        if (_statsWindow.value == window) return
        _statsWindow.value = window
        refreshStats()
    }

    fun refreshStats() {
        val window = _statsWindow.value
        viewModelScope.launch {
            val deviceId = container.syncPrefs.deviceId()
            val lines = withContext(Dispatchers.IO) { readStatsLines(deviceId) }
            val history = withContext(Dispatchers.IO) {
                container.syncPrefs.metaTreeUri.first()
                    ?.let { TrackHistory.load(container.appContext, it) }
                    ?: TrackHistory.EMPTY
            }
            val view = withContext(Dispatchers.Default) {
                StatsAggregator.aggregate(
                    lines.iterator(),
                    System.currentTimeMillis(),
                    windowMs = window.ms,
                    currentIds = history.currentIds,
                )
            }
            _stats.value = view
            _history.value = history
            // Resolve track titles for the top-played rows so the Stats screen
            // can render real titles. Bounded by topPlayed.take(10) upstream.
            val topPlayedTracks = withContext(Dispatchers.IO) {
                val dao = container.db.trackDao()
                buildMap {
                    view.topPlayed.forEach { row -> dao.byId(row.trackId)?.let { put(row.trackId, it) } }
                }
            }
            _topPlayedTracks.value = topPlayedTracks

            // Resolve every heard track in batches, then group by main artist and
            // genre. Tracks that left the catalog are named from the history.
            val (artists, genres) = withContext(Dispatchers.IO) {
                val dao = container.db.trackDao()
                val resolved = view.perTrackListenedMs.keys.chunked(500)
                    .flatMap { dao.byIds(it) }
                    .associateBy { it.id }
                val artistRows = topGroups(view.perTrackPlays, view.perTrackListenedMs) { id ->
                    (resolved[id]?.artist ?: history.byId[id]?.artist)?.firstOrNull()?.let(::mainArtist)
                }
                val genreRows = topGroups(view.perTrackPlays, view.perTrackListenedMs) { id ->
                    (resolved[id]?.genre ?: history.byId[id]?.genre)?.firstOrNull()
                }
                artistRows to genreRows
            }
            _topArtists.value = artists
            _topGenres.value = genres
        }
    }

    private suspend fun loadManifest(): ManifestJson? {
        val uriStr = container.syncPrefs.metaTreeUri.first() ?: return null
        val tree = DocumentFile.fromTreeUri(container.appContext, uriStr.toUri()) ?: return null
        val f = tree.findFile("manifest.json") ?: return null
        return container.appContext.contentResolver.openInputStream(f.uri)?.use { ins ->
            BufferedReader(InputStreamReader(ins, Charsets.UTF_8)).use { r ->
                val text = r.readText()
                runCatching { json.decodeFromString(ManifestJson.serializer(), text) }
                    .getOrNull()
            }
        }
    }

    private suspend fun readStatsLines(deviceId: String): List<String> {
        val uriStr = container.syncPrefs.metaTreeUri.first() ?: return emptyList()
        val tree = DocumentFile.fromTreeUri(container.appContext, uriStr.toUri()) ?: return emptyList()
        val statsDir = tree.findFile("stats") ?: return emptyList()
        val f = statsDir.findFile("phone-$deviceId.jsonl") ?: return emptyList()
        return container.appContext.contentResolver.openInputStream(f.uri)?.use { ins ->
            BufferedReader(InputStreamReader(ins, Charsets.UTF_8)).use { it.readLines() }
        } ?: emptyList()
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SystemViewModel(container) as T
    }
}

/** Window selector for the Stats screen. */
enum class StatsWindow(val label: String, val ms: Long) {
    Week("7d", StatsAggregator.WEEK_MS),
    Month("30d", StatsAggregator.MONTH_MS),
    Year("1y", StatsAggregator.YEAR_MS),
}
