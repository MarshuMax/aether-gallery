package com.midrive.gallery.ui.navigation

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PhotoAlbum
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.components.FrostedGlassBottomBar
import com.midrive.gallery.ui.components.GlassNavTab
import com.midrive.gallery.ui.components.UpdateHost
import com.midrive.gallery.ui.components.backdropSource
import com.midrive.gallery.ui.components.rememberBackdropState
import com.midrive.gallery.ui.screens.AboutScreen
import com.midrive.gallery.ui.screens.AlbumsScreen
import com.midrive.gallery.ui.screens.LoginScreen
import com.midrive.gallery.ui.screens.SettingsScreen
import com.midrive.gallery.ui.screens.TimelineScreen
import com.midrive.gallery.ui.screens.TrashScreen
import com.midrive.gallery.ui.screens.ViewerScreen

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    TIMELINE("timeline", "照片", Icons.Rounded.PhotoLibrary, Icons.Outlined.PhotoLibrary),
    ALBUMS("albums", "相册", Icons.Rounded.PhotoAlbum, Icons.Outlined.PhotoAlbum),
    TRASH("trash", "回收站", Icons.Rounded.Delete, Icons.Outlined.DeleteOutline),
    SETTINGS("settings", "设置", Icons.Rounded.Settings, Icons.Outlined.Settings),
}

object AppRoutes {
    const val TIMELINE = "timeline"
    const val ALBUMS = "albums"
    const val TRASH = "trash"
    const val SETTINGS = "settings"
    const val LOGIN = "login"
    const val ABOUT = "about"
    const val ALBUM_PATTERN = "album/{bucketName}?filter={filter}"
    const val VIEWER_PATTERN = "viewer/{unifiedId}?filter={filter}&bucket={bucket}"

    fun album(bucketName: String, filter: DisplayFilter = DisplayFilter.ALL): String =
        "album/${Uri.encode(bucketName)}?filter=${filter.name}"

    fun viewer(
        unifiedId: String,
        filter: DisplayFilter = DisplayFilter.ALL,
        bucketName: String? = null,
    ): String {
        val encodedId = Uri.encode(unifiedId)
        val encodedBucket = bucketName?.let { Uri.encode(it) } ?: ""
        return "viewer/$encodedId?filter=${filter.name}&bucket=$encodedBucket"
    }
}

@Composable
fun AppNavGraph(
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val updateManager = container.updateManager
    val updateState by updateManager.uiState.collectAsStateWithLifecycle()

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val topLevelRoutes = remember { TopLevelTab.entries.map { it.route }.toSet() }
    var timelineSelectionActive by remember { mutableStateOf(false) }
    val showFloatingNav = currentDestination?.route in topLevelRoutes &&
        !(currentDestination?.route == AppRoutes.TIMELINE && timelineSelectionActive)

    val backdropState = rememberBackdropState()
    val navVisibilityState = remember { MutableTransitionState(showFloatingNav) }
    navVisibilityState.targetState = showFloatingNav
    val captureBackdrop = showFloatingNav || navVisibilityState.currentState || !navVisibilityState.isIdle

    var lastTopLevelTabIndex by remember { mutableIntStateOf(0) }
    val matchedTabIndex = remember(currentDestination) {
        TopLevelTab.entries.indexOfFirst { tab ->
            currentDestination?.hierarchy?.any { it.route == tab.route } == true
        }
    }
    if (matchedTabIndex >= 0 && matchedTabIndex != lastTopLevelTabIndex) {
        lastTopLevelTabIndex = matchedTabIndex
    }
    val selectedTabIndex = if (matchedTabIndex >= 0) matchedTabIndex else lastTopLevelTabIndex
    val navTabs = remember(updateState.hasAvailableUpdate) {
        TopLevelTab.entries.map { tab ->
            GlassNavTab(
                route = tab.route,
                label = tab.label,
                selectedIcon = tab.selectedIcon,
                unselectedIcon = tab.unselectedIcon,
                showBadge = tab == TopLevelTab.SETTINGS && updateState.hasAvailableUpdate,
            )
        }
    }

    fun switchToTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        NavHost(
            navController = navController,
            startDestination = AppRoutes.TIMELINE,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {}
                .backdropSource(backdropState, enabled = captureBackdrop),
        ) {
            composable(AppRoutes.TIMELINE) {
                TimelineScreen(
                    bucketName = null,
                    onNavigateBack = null,
                    onOpenViewer = { unifiedId, filter, bucket ->
                        navController.navigate(AppRoutes.viewer(unifiedId, filter, bucket))
                    },
                    onOpenLogin = {
                        navController.navigate(AppRoutes.LOGIN)
                    },
                    onSelectionModeChanged = { active ->
                        timelineSelectionActive = active
                    },
                )
            }

            composable(AppRoutes.ALBUMS) {
                AlbumsScreen(
                    onOpenAlbum = { bucketName, filter ->
                        navController.navigate(AppRoutes.album(bucketName, filter))
                    },
                )
            }

            composable(AppRoutes.TRASH) {
                TrashScreen(
                    onOpenLogin = {
                        navController.navigate(AppRoutes.LOGIN)
                    },
                )
            }

            composable(AppRoutes.SETTINGS) {
                SettingsScreen(
                    onOpenLogin = {
                        navController.navigate(AppRoutes.LOGIN)
                    },
                    onNavigateToAlbums = {
                        switchToTab(AppRoutes.ALBUMS)
                    },
                    onOpenAbout = {
                        navController.navigate(AppRoutes.ABOUT)
                    },
                )
            }

            composable(
                route = AppRoutes.ALBUM_PATTERN,
                arguments = listOf(
                    navArgument("bucketName") { type = NavType.StringType },
                    navArgument("filter") {
                        type = NavType.StringType
                        defaultValue = DisplayFilter.ALL.name
                    },
                ),
            ) { entry ->
                val bucketName = entry.arguments?.getString("bucketName").orEmpty()
                val filterName = entry.arguments?.getString("filter")
                val initialFilter = DisplayFilter.entries.firstOrNull { it.name == filterName } ?: DisplayFilter.ALL
                TimelineScreen(
                    bucketName = bucketName,
                    initialFilter = initialFilter,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenViewer = { unifiedId, filter, bucket ->
                        navController.navigate(AppRoutes.viewer(unifiedId, filter, bucket))
                    },
                    onOpenLogin = {
                        navController.navigate(AppRoutes.LOGIN)
                    },
                )
            }

            composable(
                route = AppRoutes.VIEWER_PATTERN,
                arguments = listOf(
                    navArgument("unifiedId") { type = NavType.StringType },
                    navArgument("filter") {
                        type = NavType.StringType
                        defaultValue = DisplayFilter.ALL.name
                    },
                    navArgument("bucket") {
                        type = NavType.StringType
                        defaultValue = ""
                        nullable = true
                    },
                ),
            ) { entry ->
                val unifiedId = entry.arguments?.getString("unifiedId").orEmpty()
                val filterName = entry.arguments?.getString("filter")
                val filter = DisplayFilter.entries.firstOrNull { it.name == filterName } ?: DisplayFilter.ALL
                val bucket = entry.arguments?.getString("bucket")?.takeIf { it.isNotBlank() }

                ViewerScreen(
                    initialUnifiedId = unifiedId,
                    initialFilter = filter,
                    bucketName = bucket,
                    onNavigateBack = { navController.popBackStack() },
                )
            }

            composable(AppRoutes.LOGIN) {
                LoginScreen(
                    onNavigateBack = { navController.popBackStack() },
                    onLoginSuccess = {
                        navController.popBackStack()
                    },
                )
            }

            composable(AppRoutes.ABOUT) {
                AboutScreen(
                    onNavigateBack = { navController.popBackStack() },
                    updateState = updateState,
                    onCheckForUpdate = { updateManager.checkForUpdateManually() },
                    onOpenUpdateDialog = { updateManager.openDialogIfAvailable() },
                )
            }
        }

        // CoolApk-style Liquid / Frosted Glass Floating Bottom Navigation Bar
        AnimatedVisibility(
            visibleState = navVisibilityState,
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
        ) {
            FrostedGlassBottomBar(
                tabs = navTabs,
                selectedIndex = selectedTabIndex,
                backdropState = backdropState,
                onSelectTab = ::switchToTab,
            )
        }

        // Global non-intrusive update check host + download/install dialog
        UpdateHost(updateManager = updateManager)
    }
}
