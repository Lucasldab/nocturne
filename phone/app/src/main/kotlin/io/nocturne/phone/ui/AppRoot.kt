package io.nocturne.phone.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.nocturne.phone.NocturneApp
import io.nocturne.phone.data.AppContainer
import io.nocturne.phone.ui.browser.BrowserRoot
import io.nocturne.phone.ui.firstrun.FirstRunScreen
import io.nocturne.phone.ui.firstrun.FirstRunViewModel
import io.nocturne.phone.ui.firstrun.ImportProgressScreen
import io.nocturne.phone.ui.firstrun.ImportState
import io.nocturne.phone.ui.player.FirstPlayNotifGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

private const val LOADING_SENTINEL = "__loading__"

/**
 * Root navigation:
 *  - while metaTreeUri flow has not yet emitted: splash.
 *  - if metaTreeUri is null OR DB has 0 tracks: FirstRunScreen, then
 *    ImportProgressScreen on importer state changes.
 *  - if metaTreeUri non-null AND tracks > 0: MusicFolderPickerScreen until
 *    the music folder is picked, then BrowserRoot.
 */
@Composable
fun AppRoot(app: NocturneApp) {
    val container = app.container
    val metaTreeUri by container.syncPrefs.metaTreeUri
        .collectAsStateWithLifecycle(initialValue = LOADING_SENTINEL)
    val musicTreeUri by container.syncPrefs.musicTreeUri
        .collectAsStateWithLifecycle(initialValue = LOADING_SENTINEL)
    var trackCount by remember { mutableIntStateOf(-1) }

    LaunchedEffect(metaTreeUri) {
        if (metaTreeUri != LOADING_SENTINEL) {
            trackCount = container.db.trackDao().count()
        }
    }

    // 0.4.40 SAF write-grant upgrade: pre-0.4.40 only persisted READ on the
    // meta tree, so first JSONL append from the stats writers crashed
    // with SecurityException ("requires MANAGE_DOCUMENTS"). Detect a stale
    // READ-only grant on the persisted URI, release it, and clear the
    // pref — AppRoot then re-routes to FirstRunScreen which now takes
    // READ|WRITE on re-pick.
    LaunchedEffect(metaTreeUri) {
        val current = metaTreeUri
        if (current == null || current == LOADING_SENTINEL) return@LaunchedEffect
        val cr = container.appContext.contentResolver
        // No grant at all (revoked, or the folder was recreated) needs the
        // same re-pick: every read and write would fail silently.
        val match = cr.persistedUriPermissions.firstOrNull { it.uri == current.toUri() }
        if (match == null || !match.isWritePermission) {
            runCatching {
                cr.releasePersistableUriPermission(
                    current.toUri(),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            container.syncPrefs.clearMetaTreeUri()
        }
    }

    LaunchedEffect(musicTreeUri) {
        val current = musicTreeUri
        if (current == null || current == LOADING_SENTINEL) return@LaunchedEffect
        val granted = container.appContext.contentResolver.persistedUriPermissions
            .any { it.uri == current.toUri() && it.isReadPermission }
        if (!granted) container.syncPrefs.clearMusicTreeUri()
    }

    // Reconcile runs on cold start, on ON_RESUME and on a 45s mtime poll.
    // ON_RESUME matters because GrapheneOS aggressively kills backgrounded
    // apps; if nocturne dies while waiting for Syncthing to pull a file, the
    // poll never gets to fire. ON_RESUME runs every time the user returns to
    // the app — short backgrounding (process alive) AND process restart both
    // hit it. This is the path that makes pin-as-download "just work" without
    // any manual step.
    val reconcileScope = rememberCoroutineScope()
    // Kept for the process, not the activity: a rotation must not re-import.
    val reconciled = container.reconcileState

    // Reconcile order on every trigger: catalog first (covers schema +
    // newly-added tracks via full re-import), then manifest (cheap residency
    // flip) only if catalog was unchanged. CatalogReconciler restamps
    // residency in the same pass, so when it runs we skip the manifest leg.
    // One at a time: cold start and ON_RESUME fire together.
    suspend fun runReconcile(uri: String) = reconciled.mutex.withLock {
        val catCurrent = io.nocturne.phone.data.catalog.CatalogReconciler
            .catalogMtime(container.appContext, uri)
        if (catCurrent != null && catCurrent != reconciled.catalogMtime) {
            val cat = io.nocturne.phone.data.catalog.CatalogReconciler.reconcile(
                container.appContext, uri, container.db,
                container.importer, container.syncPrefs,
            )
            if (cat != null) {
                reconciled.catalogMtime = cat
                trackCount = container.db.trackDao().count()
                // The import just restamped residency from the raw manifest,
                // so the verified-set cache no longer describes the DB.
                io.nocturne.phone.data.catalog.ManifestReconciler
                    .invalidateResidencyCache()
                // Fall through to the manifest leg rather than returning.
                // CatalogImporter stamps isResident straight from
                // manifest.resident[] without checking the audio is on the
                // phone, so a catalog pass would otherwise undo the residency
                // verification and put in-flight tracks back in shuffle
                // queues. The extra ~25 KB parse is worth the correctness.
            }
        }
        val mtime = io.nocturne.phone.data.catalog.ManifestReconciler.reconcile(
            container.appContext, uri, container.db,
            musicTreeUri.takeIf { it != LOADING_SENTINEL },
        )
        if (mtime != null) reconciled.manifestMtime = mtime
    }

    // Cold-start path — fires once when metaTreeUri + trackCount become
    // valid. ON_RESUME below fires before SyncPrefs flows have emitted on
    // first composition, so we'd skip the very first reconcile without this.
    LaunchedEffect(metaTreeUri, trackCount) {
        val uri = metaTreeUri
        if (uri == null || uri == LOADING_SENTINEL) return@LaunchedEffect
        if (trackCount <= 0) return@LaunchedEffect
        runReconcile(uri)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val uri = metaTreeUri
        if (uri == null || uri == LOADING_SENTINEL) return@LifecycleEventEffect
        if (trackCount <= 0) return@LifecycleEventEffect
        reconcileScope.launch { runReconcile(uri) }
    }

    // Long-foreground fallback: if user keeps the app open continuously and
    // a file lands, no ON_RESUME fires. Probe both catalog + manifest mtimes
    // every 45s.
    WhileStarted(metaTreeUri, trackCount) {
        if (metaTreeUri == LOADING_SENTINEL || metaTreeUri == null) return@WhileStarted
        if (trackCount <= 0) return@WhileStarted
        while (true) {
            kotlinx.coroutines.delay(45_000L)
            val uri = metaTreeUri ?: continue
            val catCurrent = io.nocturne.phone.data.catalog.CatalogReconciler
                .catalogMtime(container.appContext, uri)
            val manCurrent = io.nocturne.phone.data.catalog.ManifestReconciler
                .manifestMtime(container.appContext, uri)
            val catalogChanged = catCurrent != null && catCurrent != reconciled.catalogMtime
            val manifestChanged = manCurrent != null && manCurrent != reconciled.manifestMtime
            if (!catalogChanged && !manifestChanged) {
                // Neither JSON moved, but Syncthing may have finished (or
                // removed) an audio file since the last tick. That changes
                // residency without touching either mtime, so re-stat the
                // declared set rather than skipping the tick outright.
                io.nocturne.phone.data.catalog.ManifestReconciler.reverify(
                    container.appContext,
                    container.db,
                    musicTreeUri.takeIf { it != LOADING_SENTINEL },
                )
                continue
            }
            runReconcile(uri)
        }
    }

    // AppRoot-hosted POST_NOTIFICATIONS gate. Tap-to-play call sites submit a
    // deferred action via requestPlay; FirstPlayNotifGate decides whether to
    // show the rationale (first time only) or run immediately.
    var pendingPlayAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val requestPlay: ((() -> Unit) -> Unit) = { action ->
        pendingPlayAction = action
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            metaTreeUri == LOADING_SENTINEL || musicTreeUri == LOADING_SENTINEL || trackCount == -1 -> {
                Box(Modifier.fillMaxSize().padding(24.dp)) {
                    Text(
                        "nocturne",
                        style = MaterialTheme.typography.headlineLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
            metaTreeUri == null || trackCount == 0 -> {
                FirstRunRoute(container) { result ->
                    trackCount = result.tracksImported
                }
            }
            // Metadata + import done, but the music folder hasn't been picked
            // yet — pick metadata then music in sequence, no Settings detour.
            musicTreeUri == null -> {
                io.nocturne.phone.ui.firstrun.MusicFolderPickerScreen(
                    // The picker persists the URI to SyncPrefs itself.
                    onFolderPicked = {},
                    syncPrefs = container.syncPrefs,
                )
            }
            else -> {
                BrowserRoot(container = container, requestPlay = requestPlay)
            }
        }
        // mount the gate unconditionally so tap-to-play
        // requests from BrowserRoot can overlay an AlertDialog. pendingPlayAction
        // is null in the splash / first-run / picker paths so the gate is a no-op
        // until BrowserRoot fires requestPlay.
        FirstPlayNotifGate(
            syncPrefs = container.syncPrefs,
            pendingAction = pendingPlayAction,
            onConsumed = { pendingPlayAction = null },
        )
    }
}

@Composable
private fun FirstRunRoute(
    container: AppContainer,
    onSucceeded: (io.nocturne.phone.data.catalog.ImportResult) -> Unit,
) {
    val vm: FirstRunViewModel = viewModel(factory = FirstRunVMFactory(container))
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(state) {
        val s = state
        if (s is ImportState.Succeeded) onSucceeded(s.result)
    }

    when (state) {
        ImportState.NotStarted -> FirstRunScreen(onFolderPicked = vm::onFolderPicked)
        else -> ImportProgressScreen(
            state = state,
            onRetry = {
                scope.launch {
                    val uri = container.syncPrefs.metaTreeUri.first()?.let(Uri::parse)
                    if (uri != null) {
                        vm.retry(uri)
                    }
                    // If no URI is persisted, retry is a no-op; user can re-launch the
                    // app and the FirstRunScreen will re-prompt.
                }
            },
            onPickAnother = {
                scope.launch {
                    container.syncPrefs.clearMetaTreeUri()
                    vm.reset()
                }
            },
        )
    }
}

/** Manual ViewModelProvider.Factory (no Hilt). */
class FirstRunVMFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        FirstRunViewModel(container) as T
}
