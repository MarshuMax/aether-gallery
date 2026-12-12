package com.midrive.gallery.ui.navigation

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PhotoAlbum
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.ui.screens.AlbumsScreen
import com.midrive.gallery.ui.screens.LoginScreen
import com.midrive.gallery.ui.screens.SettingsScreen
import com.midrive.gallery.ui.screens.TimelineScreen
import com.midrive.gallery.ui.screens.TrashScreen
import com.midrive.gallery.ui.screens.ViewerScreen
import com.midrive.gallery.ui.theme.LocalGallerySemantics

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
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val topLevelRoutes = TopLevelTab.entries.map { it.route }.toSet()
    var timelineSelectionActive by remember { mutableStateOf(false) }
    val showFloatingNav = currentDestination?.route in topLevelRoutes &&
        !(currentDestination?.route == AppRoutes.TIMELINE && timelineSelectionActive)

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
            modifier = Modifier.fillMaxSize(),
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
        }

        // HyperOS 4 Floating Frosted Glass Capsule Bottom Tab Bar
        AnimatedVisibility(
            visible = showFloatingNav,
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp),
        ) {
            HyperOsFloatingNavCapsule(
                currentDestination = currentDestination,
                onSelectTab = ::switchToTab,
            )
        }
    }
}

@Composable
private fun HyperOsFloatingNavCapsule(
    currentDestination: androidx.navigation.NavDestination?,
    onSelectTab: (String) -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Surface(
        shape = RoundedCornerShape(32.dp),
        color = semantics.glassSurface,
        border = BorderStroke(0.75.dp, semantics.glassBorder),
        shadowElevation = 10.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TopLevelTab.entries.forEach { tab ->
                val selected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                val pillColor = if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.13f)
                } else {
                    Color.Transparent
                }
                val contentColor = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    semantics.glassOnSurfaceMuted
                }
                Column(
                    modifier = Modifier
                        .widthIn(min = 66.dp)
                        .clip(CircleShape)
                        .background(pillColor)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onSelectTab(tab.route) },
                        )
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = tab.label,
                        tint = contentColor,
                        modifier = Modifier.size(21.dp),
                    )
                    Text(
                        text = tab.label,
                        color = contentColor,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        lineHeight = 12.sp,
                    )
                }
            }
        }
    }
}
