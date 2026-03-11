package dev.pocketlinux.ui.navigation

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.pocketlinux.data.model.InstallMode
import dev.pocketlinux.data.repository.DistroRepository
import dev.pocketlinux.ui.screens.home.HomeScreen
import dev.pocketlinux.ui.screens.distro.DistroDetailScreen
import dev.pocketlinux.ui.screens.distro.DistroInstallScreen
import dev.pocketlinux.ui.screens.distro.DistroListScreen
import dev.pocketlinux.ui.screens.settings.SettingsScreen
import dev.pocketlinux.ui.screens.scene.SceneTaskCenterScreen
import dev.pocketlinux.ui.screens.session.SessionScreen
import dev.pocketlinux.ui.screens.launch.DesktopLaunchScreen
import dev.pocketlinux.ui.screens.setup.SetupScreen
import dev.pocketlinux.ui.screens.setup.DesktopSetupScreen
import dev.pocketlinux.ui.screens.system.SystemManagerScreen
import dev.pocketlinux.ui.screens.system.SystemConfigScreen

/**
 * Navigation routes
 */
sealed class Screen(val route: String) {
    data object Setup : Screen("setup")
    data object Home : Screen("home")
    data object DistroList : Screen("distro-list")
    data object DistroDetail : Screen("distro/{distroId}") {
        fun createRoute(distroId: String) = "distro/$distroId"
    }
    data object DistroInstall : Screen("distro/{distroId}/install?desktop={desktop}&installMode={installMode}") {
        fun createRoute(distroId: String, desktop: String = "", installMode: InstallMode = InstallMode.MINIMAL) = 
            "distro/$distroId/install?desktop=$desktop&installMode=${installMode.name}"
    }
    data object SystemManager : Screen("system-manager")
    data object SceneTaskCenter : Screen("scene-task-center")
    data object SystemConfig : Screen("system/{systemId}/config") {
        fun createRoute(systemId: String) = "system/$systemId/config"
    }
    data object Session : Screen("session/{distroId}?systemId={systemId}") {
        fun createRoute(distroId: String, systemId: String? = null) = 
            "session/$distroId" + (systemId?.let { "?systemId=$it" } ?: "")
    }
    data object DesktopSetup : Screen("desktop-setup/{distroId}?systemId={systemId}") {
        fun createRoute(distroId: String, systemId: String? = null) = 
            "desktop-setup/$distroId" + (systemId?.let { "?systemId=$it" } ?: "")
    }
    data object DesktopLaunch : Screen("desktop-launch/{distroId}?systemId={systemId}") {
        fun createRoute(distroId: String, systemId: String? = null) =
            "desktop-launch/$distroId" + (systemId?.let { "?systemId=$it" } ?: "")
    }
    data object Settings : Screen("settings")
}

@Composable
fun PocketLinuxNavHost(
    navController: NavHostController = rememberNavController(),
    startWithSetup: Boolean = false,
    launchSystemId: String? = null
) {
    var shortcutLaunchHandled by rememberSaveable(launchSystemId) {
        mutableStateOf(launchSystemId == null)
    }

    NavHost(
        navController = navController,
        startDestination = if (startWithSetup) Screen.Setup.route else Screen.Home.route,
        enterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(350, easing = FastOutSlowInEasing)
            ) + fadeIn(animationSpec = tween(350))
        },
        exitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(350, easing = FastOutSlowInEasing)
            ) + fadeOut(animationSpec = tween(200))
        },
        popEnterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(350, easing = FastOutSlowInEasing)
            ) + fadeIn(animationSpec = tween(350))
        },
        popExitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(350, easing = FastOutSlowInEasing)
            ) + fadeOut(animationSpec = tween(200))
        }
    ) {
        // Setup screen - first time bootstrap installation
        composable(Screen.Setup.route) {
            SetupScreen(
                onSetupComplete = {
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Setup.route) { inclusive = true }
                    }
                }
            )
        }
        
        // Home screen - 功能入口式首页
        composable(Screen.Home.route) {
            val context = LocalContext.current
            val repository = remember { DistroRepository(context) }

            LaunchedEffect(launchSystemId, shortcutLaunchHandled) {
                if (shortcutLaunchHandled) return@LaunchedEffect
                val systemId = launchSystemId ?: return@LaunchedEffect
                shortcutLaunchHandled = true

                val system = repository.getInstalledSystemOnce(systemId)
                if (system != null) {
                    navController.navigate(Screen.DesktopSetup.createRoute(system.distroId, system.id))
                }
            }

            HomeScreen(
                onInstallNewClick = {
                    navController.navigate(Screen.DistroList.route)
                },
                onSystemManagerClick = {
                    navController.navigate(Screen.SystemManager.route)
                },
                onSceneTaskCenterClick = {
                    navController.navigate(Screen.SceneTaskCenter.route)
                },
                onSettingsClick = {
                    navController.navigate(Screen.Settings.route)
                },
                onSystemLaunch = { distroId, systemId ->
                    // 先进入桌面设置页面，如果已设置完成会自动跳转到会话
                    navController.navigate(Screen.DesktopSetup.createRoute(distroId, systemId))
                }
            )
        }
        
        // 发行版列表页面 - 安装新系统
        composable(Screen.DistroList.route) {
            DistroListScreen(
                onBackClick = { navController.popBackStack() },
                onDistroClick = { distroId ->
                    navController.navigate(Screen.DistroDetail.createRoute(distroId))
                }
            )
        }
        
        // Distribution detail screen
        composable(
            route = Screen.DistroDetail.route,
            arguments = listOf(
                navArgument("distroId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val distroId = backStackEntry.arguments?.getString("distroId") ?: return@composable
            DistroDetailScreen(
                distroId = distroId,
                onBackClick = { navController.popBackStack() },
                onInstallClick = { desktop, installMode ->
                    navController.navigate(Screen.DistroInstall.createRoute(distroId, desktop, installMode))
                }
            )
        }
        
        // Distribution install screen
        composable(
            route = Screen.DistroInstall.route,
            arguments = listOf(
                navArgument("distroId") { type = NavType.StringType },
                navArgument("desktop") { 
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("installMode") {
                    type = NavType.StringType
                    defaultValue = InstallMode.MINIMAL.name
                }
            )
        ) { backStackEntry ->
            val distroId = backStackEntry.arguments?.getString("distroId") ?: return@composable
            val desktop = backStackEntry.arguments?.getString("desktop") ?: ""
            val installMode = backStackEntry.arguments?.getString("installMode")
                ?.let { runCatching { InstallMode.valueOf(it) }.getOrNull() }
                ?: InstallMode.MINIMAL
            DistroInstallScreen(
                distroId = distroId,
                selectedDesktop = desktop,
                installMode = installMode,
                onBackClick = { navController.popBackStack() },
                onInstallComplete = {
                    // 返回首页
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Home.route) { inclusive = true }
                    }
                },
                onLaunchClick = { systemId ->
                    // 先进入桌面设置页面
                    navController.navigate(Screen.DesktopSetup.createRoute(distroId, systemId)) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                    }
                },
                onConfigClick = { systemId ->
                    // 进入配置
                    navController.navigate(Screen.SystemConfig.createRoute(systemId)) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                    }
                }
            )
        }
        
        // 系统管理页面
        composable(Screen.SystemManager.route) {
            SystemManagerScreen(
                onBackClick = { navController.popBackStack() },
                onSystemConfig = { systemId ->
                    navController.navigate(Screen.SystemConfig.createRoute(systemId))
                },
                onSystemLaunch = { distroId, systemId ->
                    // 先进入桌面设置页面
                    navController.navigate(Screen.DesktopSetup.createRoute(distroId, systemId))
                }
            )
        }

        // 场景任务中心页面
        composable(Screen.SceneTaskCenter.route) {
            SceneTaskCenterScreen(
                onBackClick = { navController.popBackStack() },
                onLaunchSystem = { distroId, systemId ->
                    navController.navigate(Screen.DesktopSetup.createRoute(distroId, systemId))
                }
            )
        }
        
        // 系统配置页面
        composable(
            route = Screen.SystemConfig.route,
            arguments = listOf(
                navArgument("systemId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val systemId = backStackEntry.arguments?.getString("systemId") ?: return@composable
            SystemConfigScreen(
                systemId = systemId,
                onBackClick = { navController.popBackStack() },
                onLaunch = { distroId, sysId ->
                    // 先进入桌面设置页面
                    navController.navigate(Screen.DesktopSetup.createRoute(distroId, sysId)) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                    }
                }
            )
        }
        
        // Settings screen
        composable(Screen.Settings.route) {
            SettingsScreen(
                onBackClick = { navController.popBackStack() }
            )
        }

        // Desktop setup screen - first-run desktop environment installation
        composable(
            route = Screen.DesktopSetup.route,
            arguments = listOf(
                navArgument("distroId") { type = NavType.StringType },
                navArgument("systemId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val distroId = backStackEntry.arguments?.getString("distroId") ?: return@composable
            val systemId = backStackEntry.arguments?.getString("systemId")
            DesktopSetupScreen(
                distroId = distroId,
                systemId = systemId,
                onSetupComplete = {
                    // 安装完成后进入会话
                    navController.navigate(Screen.Session.createRoute(distroId, systemId)) {
                        popUpTo(Screen.DesktopSetup.route) { inclusive = true }
                    }
                },
                onBackClick = { navController.popBackStack() }
            )
        }

        // Desktop launch screen — splash that orchestrates parallel startup
        composable(
            route = Screen.DesktopLaunch.route,
            arguments = listOf(
                navArgument("distroId") { type = NavType.StringType },
                navArgument("systemId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val distroId = backStackEntry.arguments?.getString("distroId") ?: return@composable
            val systemId = backStackEntry.arguments?.getString("systemId")
            DesktopLaunchScreen(
                distroId = distroId,
                systemId = systemId,
                onReady = {
                    navController.navigate(Screen.Session.createRoute(distroId, systemId)) {
                        popUpTo(Screen.DesktopLaunch.route) { inclusive = true }
                    }
                },
                onError = { /* stay on screen, error shown in UI */ },
                onBackClick = { navController.popBackStack() }
            )
        }

        // Terminal session screen
        composable(
            route = Screen.Session.route,
            arguments = listOf(
                navArgument("distroId") { type = NavType.StringType },
                navArgument("systemId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val distroId = backStackEntry.arguments?.getString("distroId") ?: return@composable
            val systemId = backStackEntry.arguments?.getString("systemId")
            SessionScreen(
                distroId = distroId,
                systemId = systemId,
                onBackClick = { navController.popBackStack() }
            )
        }
    }
}
