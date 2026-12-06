package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val DarkColorScheme = darkColorScheme(
  primary = DarkCobaltPrimary,
  onPrimary = DarkCobaltOnPrimary,
  primaryContainer = DarkCobaltContainer,
  onPrimaryContainer = DarkCobaltOnContainer,
  secondary = DarkCyanSecondary,
  onSecondary = DarkCyanOnSecondary,
  secondaryContainer = DarkCyanContainer,
  onSecondaryContainer = DarkCyanOnContainer,
  tertiary = DarkEmeraldTertiary,
  onTertiary = DarkEmeraldOnTertiary,
  tertiaryContainer = DarkEmeraldContainer,
  onTertiaryContainer = DarkEmeraldOnContainer,
  background = DarkBackground,
  onBackground = DarkOnSurface,
  surface = DarkSurface,
  onSurface = DarkOnSurface,
  surfaceVariant = DarkSurfaceVariant,
  onSurfaceVariant = DarkOnSurfaceVariant,
  outline = DarkOutline,
)

private val LightColorScheme = lightColorScheme(
  primary = CobaltPrimary,
  onPrimary = CobaltOnPrimary,
  primaryContainer = CobaltContainer,
  onPrimaryContainer = CobaltOnContainer,
  secondary = CyanSecondary,
  onSecondary = CyanOnSecondary,
  secondaryContainer = CyanContainer,
  onSecondaryContainer = CyanOnContainer,
  tertiary = EmeraldTertiary,
  onTertiary = EmeraldOnTertiary,
  tertiaryContainer = EmeraldContainer,
  onTertiaryContainer = EmeraldOnContainer,
  background = LightBackground,
  onBackground = LightOnSurface,
  surface = LightSurface,
  onSurface = LightOnSurface,
  surfaceVariant = LightSurfaceVariant,
  onSurfaceVariant = LightOnSurfaceVariant,
  outline = LightOutline,
)

private val AppShapes = Shapes(
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(16.dp),
  large = RoundedCornerShape(24.dp),
)

@Composable
fun SmsBridgeTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  dynamicColor: Boolean = true,
  content: @Composable () -> Unit,
) {
  val colorScheme =
    when {
      dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
      }
      darkTheme -> DarkColorScheme
      else -> LightColorScheme
    }

  MaterialTheme(
    colorScheme = colorScheme,
    typography = Typography,
    shapes = AppShapes,
    content = content,
  )
}
