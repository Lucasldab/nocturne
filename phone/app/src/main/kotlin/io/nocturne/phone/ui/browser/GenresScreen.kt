package io.nocturne.phone.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nocturne.phone.ui.browser.components.GenreRow
import io.nocturne.phone.ui.browser.components.SectionLabel

/** Genres under their families. Both open a page of songs. */
@Composable
fun GenresScreen(vm: BrowserViewModel, onOpen: (GenrePage) -> Unit, modifier: Modifier = Modifier) {
    val groups by vm.genreGroups.collectAsStateWithLifecycle()
    LazyColumn(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        item(key = "section-label", contentType = "label") {
            SectionLabel("${groups.sumOf { it.genres.size }} genres · on phone / all")
        }
        groups.forEach { group ->
            item(key = "family:${group.family}", contentType = "family") {
                GenreRow(group.family, group.onPhone, group.total, isFamily = true) {
                    onOpen(GenrePage(group.family, family = true))
                }
            }
            // A family of one genre is that genre.
            if (group.genres.size > 1) {
                group.genres.forEach { genre ->
                    item(key = "genre:${genre.name}", contentType = "genre") {
                        GenreRow(genre.name, genre.onPhone, genre.total, isFamily = false) {
                            onOpen(GenrePage(genre.name, family = false))
                        }
                    }
                }
            }
        }
    }
}
