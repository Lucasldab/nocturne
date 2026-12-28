package io.nocturne.phone.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nocturne.phone.ui.browser.components.BracketToggle

/** Albums, artists and genres behind one tab; remembers which was last shown. */
@Composable
fun LibraryScreen(
    vm: BrowserViewModel,
    albums: @Composable () -> Unit,
    artists: @Composable () -> Unit,
    genres: @Composable () -> Unit,
) {
    val section by vm.librarySection.collectAsStateWithLifecycle()
    // Keeps each section's scroll position while another one is shown.
    val saved = rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        BracketToggle(
            options = LibrarySection.entries,
            current = section,
            label = { it.label },
            onSelect = vm::setLibrarySection,
        )
        // Null until the stored choice is read, so the wrong one never flashes.
        val shown = section ?: return@Column
        saved.SaveableStateProvider(shown.persistedKey) {
            when (shown) {
                LibrarySection.Albums -> albums()
                LibrarySection.Artists -> artists()
                LibrarySection.Genres -> genres()
            }
        }
    }
}
