package io.nocturne.phone.ui.browser.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nocturne.phone.ui.browser.TrackSortMode

/** Mono-font helper, a copy of `RotationScreen.monoStyle`. */
@Composable
private fun mono(sizeSp: Int): TextStyle = TextStyle(
    fontFamily = MaterialTheme.typography.bodySmall.fontFamily,
    fontSize = sizeSp.sp,
)

/** The Tracks tab's sort modes: `[a-z]  most  recent  added`. */
@Composable
fun TrackSortToggle(
    current: TrackSortMode,
    onSelect: (TrackSortMode) -> Unit,
    modifier: Modifier = Modifier,
) = BracketToggle(TrackSortMode.entries, current, { it.label }, onSelect, modifier)

/**
 * One row of choices. The active one is bracketed in primary color, the others
 * are muted. Mirrors the StatsScreen window-toggle. Scrolls sideways where the
 * labels do not fit.
 */
@Composable
fun <T> BracketToggle(
    options: List<T>,
    current: T?,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        modifier = modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        options.forEach { option ->
            val active = option == current
            Text(
                text = if (active) "[${label(option)}]" else " ${label(option)} ",
                style = mono(12),
                color = if (active) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .padding(vertical = 4.dp)
                    .then(if (active) Modifier else Modifier.clickable { onSelect(option) }),
            )
        }
    }
}
