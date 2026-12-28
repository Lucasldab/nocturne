package io.nocturne.phone.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nocturne.phone.data.db.entity.TrackEntity
import io.nocturne.phone.ui.browser.components.TrackRow
import io.nocturne.phone.ui.theme.JetBrainsMono

/** The songs of one genre or family, those on the phone first. */
@Composable
fun GenreDetailScreen(
    page: GenrePage,
    vm: BrowserViewModel,
    onBack: () -> Unit,
    onTrackTap: (TrackEntity, List<TrackEntity>) -> Unit,
    onShuffle: (List<TrackEntity>) -> Unit,
    onPlayNext: (TrackEntity) -> Unit,
    onAddToQueue: (TrackEntity) -> Unit,
) {
    val all by vm.tracksAlphabetical.collectAsStateWithLifecycle()
    val tracks = remember(all, page) {
        all.filter { page.has(it.mainGenre) }.sortedByDescending { it.isResident }
    }
    val onPhone = tracks.count { it.isResident }
    val pinnedIds by vm.pinnedIdSet.collectAsStateWithLifecycle()
    val pullProgress by vm.pinnedDownloadProgress.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "<",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.clickable(onClick = onBack).padding(end = 16.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = page.name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "$onPhone of ${tracks.size} on phone",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onPhone > 0) {
                Text(
                    text = "$ shuffle",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMono),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(role = Role.Button) { onShuffle(tracks) }
                        .padding(8.dp),
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
        LazyColumn(Modifier.fillMaxSize()) {
            items(items = tracks, key = { it.id }, contentType = { "track" }) { t ->
                TrackRow(
                    track = t,
                    isPinned = pinnedIds.contains(t.id),
                    pullProgress = pullProgress.perTrack[t.id],
                    onTap = { onTrackTap(t, tracks) },
                    onPinClick = { vm.togglePinTrack(t.id) },
                    onPlayNext = { onPlayNext(t) },
                    onAddToQueue = { onAddToQueue(t) },
                    onUnsync = { vm.unsyncTrack(t.id) },
                    onDelete = { vm.deleteTrack(t.id) },
                )
            }
        }
    }
}
