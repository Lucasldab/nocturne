package io.nocturne.phone.ui.settings

import android.content.Intent
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nocturne.phone.data.AppContainer
import kotlinx.coroutines.launch

/**
 * Settings screen.
 *
 * "STATS SYNC" shows the relative time of the last successful JSONL append
 * (proxy for "ready to sync" — the phone has no direct visibility into
 * desktop ingestion). "MUSIC FOLDER" picks the SAF tree playback reads from.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(container: AppContainer) {
    val lastSync by container.syncPrefs.lastStatsSyncAt
        .collectAsStateWithLifecycle(initialValue = null)
    val musicTreeUri by container.syncPrefs.musicTreeUri
        .collectAsStateWithLifecycle(initialValue = null)

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val musicPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            // Persist read permission across reboots.
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            scope.launch { container.syncPrefs.setMusicTreeUri(uri.toString()) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text("Settings", style = MaterialTheme.typography.titleMedium)
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = "STATS SYNC",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
            )
            val ts = lastSync
            Text(
                text = if (ts == null) {
                    "No events logged yet"
                } else {
                    "Last event logged: ${RelativeTimeFormatter.formatRelativeTime(ts)}"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Sync delivery depends on WiFi and Syncthing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            // GrapheneOS + targetSdk 35 blocks raw file:// reads outside the app
            // private dir. The audio files live in the user's Syncthing-Fork
            // sync-files folder; the player needs a SAF tree URI for that
            // folder to build content:// URIs ExoPlayer can open.
            Text(
                text = "MUSIC FOLDER",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
            )
            Text(
                text = musicTreeUri.let { uri ->
                    if (uri == null) {
                        "Not selected — playback will fail until you pick the Syncthing music-files folder."
                    } else {
                        "Selected: ${uri.toUri().lastPathSegment ?: uri}"
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Button(
                onClick = { musicPicker.launch(null) },
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Text(if (musicTreeUri == null) "Pick music folder" else "Change music folder")
            }
        }
    }
}
