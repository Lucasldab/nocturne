package io.nocturne.phone.ui.browser.components

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Starts a vibe mix from a track id. Provided once by BrowserRoot, so every
 * list whose rows open [TrackActionsSheet] offers it without passing it down.
 */
val LocalVibeMix = staticCompositionLocalOf<(String) -> Unit> { {} }
