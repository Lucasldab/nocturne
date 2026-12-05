package io.nocturne.phone.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val NocturneColorScheme = darkColorScheme(
    background       = NocturneBackground,
    surface          = NocturneSurface,
    surfaceVariant   = NocturneSurfaceVariant,
    onBackground     = NocturneOnBackground,
    onSurface        = NocturneOnSurface,
    onSurfaceVariant = NocturneOnSurfaceMuted,
    primary          = NocturnePrimary,
    onPrimary        = NocturneOnPrimary,
    secondaryContainer = NocturneSecondaryContainer,  // NavigationBarItem selected indicator
    onSecondaryContainer = NocturneOnBackground,
    error            = NocturneError,
)

@Composable
fun NocturneTheme(content: @Composable () -> Unit) {
    // No dynamicDarkColorScheme: the palette is fixed, never Material You.
    MaterialTheme(
        colorScheme = NocturneColorScheme,
        typography  = NocturneTypography,
        content     = content,
    )
}
