package dev.pocketlinux.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// Linux-inspired color palette
private val LinuxOrange = Color(0xFFE95420) // Ubuntu orange
private val LinuxPurple = Color(0xFF772953) // Ubuntu aubergine
private val LinuxTeal = Color(0xFF0E8A6E) // Terminal green
private val LinuxBlue = Color(0xFF0078D4) // Modern blue

private val DarkColorScheme = darkColorScheme(
    primary = LinuxTeal,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF004D3D),
    onPrimaryContainer = Color(0xFFB8F5E3),
    
    secondary = LinuxOrange,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF5C2000),
    onSecondaryContainer = Color(0xFFFFDBCF),
    
    tertiary = LinuxPurple,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF4A1B36),
    onTertiaryContainer = Color(0xFFFFD8ED),
    
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFE6EDF3),
    
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF21262D),
    onSurfaceVariant = Color(0xFFCAD3DB),
    
    surfaceTint = LinuxTeal,
    inverseSurface = Color(0xFFE6EDF3),
    inverseOnSurface = Color(0xFF161B22),
    inversePrimary = Color(0xFF005A46),
    
    outline = Color(0xFF30363D),
    outlineVariant = Color(0xFF21262D),
    
    error = Color(0xFFFF6B6B),
    onError = Color.White
)

private val LightColorScheme = lightColorScheme(
    primary = LinuxTeal,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB8F5E3),
    onPrimaryContainer = Color(0xFF002117),
    
    secondary = LinuxOrange,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDBCF),
    onSecondaryContainer = Color(0xFF3B0900),
    
    tertiary = LinuxPurple,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFD8ED),
    onTertiaryContainer = Color(0xFF2D0A21),
    
    background = Color(0xFFF8F9FA),
    onBackground = Color(0xFF1C1B1E),
    
    surface = Color(0xFFFFFBFE),
    onSurface = Color(0xFF1C1B1E),
    surfaceVariant = Color(0xFFEEEBF2),
    onSurfaceVariant = Color(0xFF49454F),
    
    surfaceTint = LinuxTeal,
    inverseSurface = Color(0xFF313033),
    inverseOnSurface = Color(0xFFF4EFF4),
    inversePrimary = Color(0xFF7ADBC0),
    
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
    
    error = Color(0xFFBA1A1A),
    onError = Color.White
)

@Composable
fun PocketLinuxTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = colorScheme.background.toArgb()
            window.navigationBarColor = colorScheme.background.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
