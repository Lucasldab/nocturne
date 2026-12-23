package io.nocturne.phone.ui.browser.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.nocturne.phone.ui.theme.JetBrainsMono
import io.nocturne.phone.ui.theme.NocturneOnSurfaceMuted
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure-JVM helper for first-letter bucketing. The bucketing rule must match
 * the DAO's server-side `UPPER(SUBSTR(s, 1, 1))` + bucket-to-'#' so the
 * composable can index its [letterIndex] map with the same key the DAO emits.
 */
object LetterIndex {
    /** '#' first (catch-all for digits, accents, punctuation, empty), then A..Z.
     *  '#'-first matches the user's mental model: titles starting with digits
     *  / symbols (e.g. "111", "4up") are listed BEFORE alphabetical entries
     *  in the data ordering, so the rail's first cell jumps to that bucket. */
    val LETTERS: List<Char> = listOf('#') + ('A'..'Z').toList()

    /** Bucket the first character of [s] to one of [LETTERS]. */
    fun letterOf(s: String): Char {
        val c0 = s.firstOrNull()?.uppercaseChar() ?: return '#'
        return if (c0 in 'A'..'Z') c0 else '#'
    }
}

/**
 * Right-edge A..Z + '#' fastscroller rail.
 *
 * Behavior:
 *  - Invisible at rest (alpha 0) so it does not clutter the terminal aesthetic.
 *  - Any list scroll bumps the rail to full alpha (1.0); after ~1.5s of idle,
 *    it fades back out over 400ms.
 *  - Tap on a populated letter snaps the [listState] (no animation — instant
 *    snap matches a fastscroller's expectation and avoids re-triggering the
 *    isScrollInProgress fade-in).
 *  - Letters absent from [letterIndex] render at alpha 0.25 with the muted
 *    palette tone and have no click handler (tap is a no-op).
 *
 * Each letter is wrapped in a full-rail-width Box so the tappable target is
 * (rail-width × row-height) rather than the glyph's intrinsic bounds. On a
 * 16dp-wide rail with 27 letters, the glyph-only hit area was ~6×10dp with
 * 1dp dead-zones that swallowed real-device taps.
 */
@Composable
fun LetterScrollRail(
    listState: LazyListState,
    letterIndex: Map<Char, Int>,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val alpha = remember { Animatable(0f) }
    val railHeightPx = remember { mutableIntStateOf(0) }
    val lastTargetIdx = remember { mutableIntStateOf(-1) }

    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(listState.isScrollInProgress, dragging) {
        if (listState.isScrollInProgress || dragging) {
            alpha.snapTo(1f)
        } else {
            delay(1500L)
            alpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 400),
            )
        }
    }

    // Resolve a finger-Y position to a letter index, then scroll the list to
    // the first row of that letter's bucket. Coalesces consecutive snaps to
    // the same letter (drag through a 200dp rail at 30 fps would otherwise
    // fire 30 redundant scrollToItem calls per second).
    fun handleY(y: Float) {
        val total = railHeightPx.intValue
        if (total <= 0) return
        val letters = LetterIndex.LETTERS
        val per = total.toFloat() / letters.size
        val raw = (y / per).toInt().coerceIn(0, letters.size - 1)
        if (raw == lastTargetIdx.intValue) return
        // Update visual feedback regardless of whether the bucket has rows —
        // user sees their finger position track even when dragging through
        // empty letters (e.g. Q, X, Z in a small library).
        lastTargetIdx.intValue = raw
        val char = letters[raw]
        val target = letterIndex[char] ?: return
        scope.launch {
            alpha.snapTo(1f)
            listState.scrollToItem(target)
        }
    }

    Column(
        modifier = modifier
            // 40dp: at 28dp the letters were hard to hit on a real device.
            .width(40.dp)
            .fillMaxHeight()
            .alpha(alpha.value)
            .onSizeChanged { railHeightPx.intValue = it.height }
            // Touch only while visible: a faded rail sits on top of the rows
            // and would take the taps meant for their PIN chips.
            .then(
                if (alpha.value == 0f) {
                    Modifier
                } else {
                    Modifier
                        .pointerInput(letterIndex) {
                            detectVerticalDragGestures(
                                onDragStart = { offset ->
                                    dragging = true
                                    handleY(offset.y)
                                },
                                onDragEnd = {
                                    dragging = false
                                    lastTargetIdx.intValue = -1
                                },
                                onDragCancel = {
                                    dragging = false
                                    lastTargetIdx.intValue = -1
                                },
                                onVerticalDrag = { change, _ ->
                                    change.consume()
                                    handleY(change.position.y)
                                },
                            )
                        }
                        .pointerInput(letterIndex) {
                            detectTapGestures(onTap = { offset -> handleY(offset.y) })
                        }
                },
            ),
        // Letters must span the FULL rail height so the y / 27 math in handleY
        // maps to the glyph under the finger; centred letters put '#' halfway
        // down while handleY targeted it at y≈0.
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for ((idx, char) in LetterIndex.LETTERS.withIndex()) {
            val populated = char in letterIndex
            val active = idx == lastTargetIdx.intValue
            val glyphColor = when {
                active -> MaterialTheme.colorScheme.primary
                populated -> MaterialTheme.colorScheme.onSurface
                else -> NocturneOnSurfaceMuted
            }
            val perGlyphAlpha = if (populated) 1f else 0.25f
            // Modifier.weight(1f) ensures every letter Box gets an equal
            // share of the rail height, regardless of glyph metrics. This
            // makes the per = total/27 math in handleY exact: the box at
            // index N occupies y in [N*per, (N+1)*per). No per-letter
            // clickable — the parent Column's pointerInput owns tap+drag.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .alpha(perGlyphAlpha),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = char.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMono,
                    ),
                    color = glyphColor,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
