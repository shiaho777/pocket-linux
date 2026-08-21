package dev.pocketlinux

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.collectAsState
import dev.pocketlinux.ui.DesktopScreen
import dev.pocketlinux.ui.HomeScreen
import dev.pocketlinux.ui.InstallScreen
import dev.pocketlinux.ui.SettingsScreen
import dev.pocketlinux.ui.theme.PocketLinuxTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PocketLinuxTheme {
                AppRoot()
            }
        }
    }
}

sealed interface Route {
    data object Home : Route
    data object Install : Route
    data class Desktop(val systemId: String) : Route
    data object Settings : Route
}

@Composable
fun AppRoot() {
    var route by remember { mutableStateOf<Route>(Route.Home) }

    AnimatedContent(
        targetState = route,
        transitionSpec = {
            (fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 16 }) togetherWith
                (fadeOut(tween(150)) + slideOutVertically(tween(150)) { it / 16 })
        },
        label = "navigation"
    ) { target ->
        when (target) {
            Route.Home -> HomeScreen(
                onInstall = { route = Route.Install },
                onLaunch = { id -> route = Route.Desktop(id) },
                onSettings = { route = Route.Settings }
            )
            Route.Install -> InstallScreen(
                onClose = { route = Route.Home }
            )
            is Route.Desktop -> DesktopScreen(
                systemId = target.systemId,
                onExit = { route = Route.Home }
            )
            Route.Settings -> SettingsScreen(
                onClose = { route = Route.Home }
            )
        }
    }
}
