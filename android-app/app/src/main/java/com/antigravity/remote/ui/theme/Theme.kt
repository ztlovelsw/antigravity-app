package com.antigravity.remote.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val AntigravityLightColorScheme = lightColorScheme(
    primary = GoogleBluePrimary,
    onPrimary = GoogleOnPrimary,
    primaryContainer = GooglePrimaryContainer,
    onPrimaryContainer = GoogleOnPrimaryContainer,
    secondary = GoogleSecondary,
    onSecondary = GoogleOnSecondary,
    secondaryContainer = GoogleSecondaryContainer,
    onSecondaryContainer = GoogleOnSecondaryContainer,
    tertiary = GoogleTertiary,
    onTertiary = GoogleOnTertiary,
    tertiaryContainer = GoogleTertiaryContainer,
    onTertiaryContainer = GoogleOnTertiaryContainer,
    error = GoogleError,
    onError = GoogleOnError,
    errorContainer = GoogleErrorContainer,
    onErrorContainer = GoogleOnErrorContainer,
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceContainer,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLowest = LightSurfaceLowest,
    surfaceContainerLow = LightSurfaceLow,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceHigh,
    surfaceContainerHighest = LightSurfaceHighest,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
)

private val AntigravityDarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    tertiaryContainer = DarkTertiaryContainer,
    onTertiaryContainer = DarkOnTertiaryContainer,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer,
    background = DarkBackground,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceHigh,
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerLowest = DarkSurfaceLowest,
    surfaceContainerLow = DarkSurfaceLow,
    surfaceContainer = DarkSurfaceContainer,
    surfaceContainerHigh = DarkSurfaceHigh,
    surfaceContainerHighest = DarkSurfaceHighest,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
)

enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Composable
fun AntigravityTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> AntigravityDarkColorScheme
        else -> AntigravityLightColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AntigravityTypography,
        content = content,
    )
}

/**
 * Semantic tonal surface hierarchy for borderless, divider-free Material 3 Expressive UI.
 * Works consistently for both the custom Antigravity palette and Material You dynamic colors.
 */
object AppSurfaces {
    @Composable
    fun isDark(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

    /** Canvas background for card-heavy screens (Control, Sessions, Workspace, Connect). */
    @Composable
    fun pageBackground(): Color = if (isDark()) {
        MaterialTheme.colorScheme.background
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    /** Elevated primary card surface on [pageBackground]. */
    @Composable
    fun cardContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }

    /** Secondary nested card/sub-section container inside a primary card. */
    @Composable
    fun nestedContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    /** Interactive pill / track surface inside cards or on page canvas. */
    @Composable
    fun pillContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainerHighest
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }

    /** Card surface inside ModalBottomSheet or ModalDrawerSheet. */
    @Composable
    fun sheetCardContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }

    /** Card surface on the clean Chat reading canvas ([MaterialTheme.colorScheme.background]). */
    @Composable
    fun chatCardContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    /** Nested surface inside a Chat card (e.g., tool item inside tool group). */
    @Composable
    fun chatNestedContainer(): Color = if (isDark()) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }
}
