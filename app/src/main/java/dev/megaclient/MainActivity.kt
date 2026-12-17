package dev.megaclient

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material.icons.automirrored.outlined.StickyNote2
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.navigation
import dev.megaclient.ui.common.AppNavigationScaffold
import dev.megaclient.ui.common.NavDestination
import dev.megaclient.ui.common.NavLayout
import dev.megaclient.ui.home.HomeScreen
import dev.megaclient.ui.notes.NotesScreen
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavHostController
import dev.megaclient.ui.update.UpdateDialog
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.megaclient.session.SessionState
import dev.megaclient.ui.drive.DriveScreen
import dev.megaclient.ui.drive.DriveViewModel
import dev.megaclient.ui.file.FileScreen
import dev.megaclient.ui.viewer.ViewerScreen
import dev.megaclient.ui.viewer.ViewerViewModel
import dev.megaclient.ui.login.LoginScreen
import dev.megaclient.ui.lock.LockScreen
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.megaclient.ui.player.PlayerScreen
import dev.megaclient.ui.player.PlayerViewModel
import dev.megaclient.ui.settings.SettingsScreen
import dev.megaclient.ui.transfers.TransfersScreen
import kotlinx.coroutines.launch

// A FragmentActivity because the system unlock prompt is shown through a fragment.
class MainActivity : FragmentActivity() {
    private val graph get() = (application as MegaClientApp).graph

    override fun onStart() {
        super.onStart()
        graph.lock.onReturn()
    }

    /**
     * Unlocking after coming back to the app could leave the lock screen showing until the
     * screen was touched: the frame drawn as the system unlock prompt closes was skipped as
     * unchanged, and nothing asked for another. Redrawing when the window has focus again (the
     * prompt has gone) shows what's really there.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) redrawAll(window.decorView)
    }

    private fun redrawAll(view: android.view.View) {
        view.invalidate()
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) redrawAll(view.getChildAt(i))
    }
    override fun onResume() {
        super.onResume()
        hideFromRecentsIfLocked()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) graph.lock.onLeave()
    }

    /** With the app lock on, the recent apps screen shows a blank card instead of your files. */
    fun hideFromRecentsIfLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(!graph.session.vault.lockEnabled)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val graph = (application as MegaClientApp).graph

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            AppTheme {
                val locked by graph.lock.locked.collectAsStateWithLifecycle()
                // Nothing of the account (not even cached lists) is drawn before the first unlock.
                var opened by rememberSaveable { mutableStateOf(!locked) }
                LaunchedEffect(locked) { if (!locked) opened = true }
                if (opened) {
                    Box(if (locked) Modifier.clearAndSetSemantics { } else Modifier) {
                        AppNavigation(graph)
                    }
                }
                if (locked) {
                    LockScreen(graph.lock, graph.session.vault)
                } else {
                    UpdateDialog(graph.updater)
                }
            }
        }
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}

/** The app's sections, each with its own back stack. */
private enum class Tab(val route: String, val start: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    HOME("tab/home", "home", "Home", Icons.Outlined.Home, Icons.Filled.Home),

    /** Shown only while downloads go to private storage. */
    PRIVATE("tab/private", "private-home", "Private", Icons.Outlined.Lock, Icons.Filled.Lock),
    DRIVE("tab/drive", "drive", "Drive", Icons.Outlined.Cloud, Icons.Filled.Cloud),
    NOTES("tab/notes", "notes", "Notes", Icons.AutoMirrored.Outlined.StickyNote2, Icons.AutoMirrored.Filled.StickyNote2),
    TRANSFERS("tab/transfers", "transfers", "Transfers", Icons.Outlined.SwapVert, Icons.Filled.SwapVert),
}

private object Routes {
    const val LOGIN = "login"

    /** A folder opened from any tab; it stays in that tab's back stack. */
    const val FOLDER = "folder/{handle}"
    const val PLAYER = "player/{handle}/{parent}"
    /** Photos and videos, swiping through the folder. */
    const val MEDIA = "media/{handle}?video={video}&list={list}"
    const val SETTINGS = "settings"

    /** A file that isn't media: its text, or an icon for its type. */
    const val FILE = "file/{handle}"
    fun file(handle: Long) = "file/$handle"

    /** Private storage: a folder of it, and its files in the app's viewers. */
    const val PRIVATE = "private?path={path}&album={album}"
    const val PRIVATE_MEDIA = "private-media/{id}"
    const val PRIVATE_PLAYER = "private-player/{id}"
    const val PRIVATE_FILE = "private-file/{id}"
    fun private(path: String, album: Boolean = false) = "private?path=${android.net.Uri.encode(path)}&album=$album"
    fun privateMedia(id: String) = "private-media/$id"
    fun privatePlayer(id: String) = "private-player/$id"
    fun privateFile(id: String) = "private-file/$id"

    fun folder(handle: Long) = "folder/$handle"
    fun player(handle: Long, parent: Long) = "player/$handle/$parent"
    fun media(handle: Long, video: Boolean, list: String?) = "media/$handle?video=$video" + (list?.let { "&list=$it" } ?: "")

    /** Screens drawn full-screen, without the navigation bar or rail. */
    val fullScreen = setOf(LOGIN, PLAYER, MEDIA, SETTINGS, PRIVATE_MEDIA, PRIVATE_PLAYER)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppNavigation(graph: AppGraph) {
    val nav = rememberNavController()
    val scope = rememberCoroutineScope()
    // A saved session opens straight into Home, drawn from cached data while the session
    // resumes in the background. No blocking splash.
    val start = if (graph.session.hasSession) Tab.HOME.route else Routes.LOGIN

    LaunchedEffect(Unit) {
        graph.session.state.collect { state ->
            if (state == SessionState.SignedOut && nav.currentDestination?.route != Routes.LOGIN) {
                nav.navigate(Routes.LOGIN) { popUpTo(0) }
            }
        }
    }

    val backStack by nav.currentBackStack.collectAsState()
    val current = backStack.lastOrNull()?.destination
    // The tab whose stack is showing: the nearest tab graph below the top of the back stack.
    val selectedTab = backStack.asReversed().firstNotNullOfOrNull { entry ->
        Tab.entries.firstOrNull { tab -> entry.destination.route == tab.route }
    } ?: Tab.HOME
    // Hidden while typing, so the keyboard sits right under what's being typed into.
    val showNavigation = current != null && current.route !in Routes.fullScreen && !WindowInsets.isImeVisible
    val transfers by graph.transfers.snapshot.collectAsStateWithLifecycle()
    val privateTab by graph.settings.downloadToPrivate.collectAsStateWithLifecycle()
    // Turning private downloads off while on that tab goes back Home.
    LaunchedEffect(privateTab) {
        if (!privateTab && selectedTab == Tab.PRIVATE) nav.openTab(Tab.HOME, reselected = false)
    }

    val adaptive = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
    val layout = when {
        !showNavigation -> NavLayout.NONE
        adaptive == NavigationSuiteType.NavigationBar -> NavLayout.BAR
        else -> NavLayout.RAIL
    }
    val destinations = Tab.entries.filter { it != Tab.PRIVATE || privateTab }.map { tab ->
        val selected = tab == selectedTab
        NavDestination(
            label = tab.label,
            icon = tab.icon,
            selectedIcon = tab.selectedIcon,
            selected = selected,
            badge = if (tab == Tab.TRANSFERS) transfers.activeBatches else 0,
            onClick = { nav.openTab(tab, reselected = selected) },
        )
    }
    AppNavigationScaffold(layout, destinations) {
        AppNavHost(graph, nav, start, onSignOut = { scope.launch { graph.signOut() } })
    }
}

@Composable
private fun AppNavHost(graph: AppGraph, nav: NavHostController, start: String, onSignOut: () -> Unit) {
    val openFolder: (Long) -> Unit = { nav.navigate(Routes.folder(it)) }
    // How anything in the drive opens, wherever it's tapped.
    val openNode = dev.megaclient.ui.common.NodeOpener { handle, kind, parent, shown ->
        nav.navigate(
            when (kind) {
                dev.megaclient.sdk.FileKind.FOLDER -> Routes.folder(handle)
                dev.megaclient.sdk.FileKind.AUDIO -> Routes.player(handle, parent)
                dev.megaclient.sdk.FileKind.IMAGE, dev.megaclient.sdk.FileKind.VIDEO ->
                    Routes.media(handle, video = kind == dev.megaclient.sdk.FileKind.VIDEO, list = shown?.let(graph.viewerLists::put))
                else -> Routes.file(handle)
            },
        )
    }
    val openSettings = { nav.navigate(Routes.SETTINGS) }

    // From a photo or video: close it, switch to the Drive tab, and open the folder there.
    val showInDrive: (Long) -> Unit = { folder ->
        nav.popBackStack()
        nav.navigate(Tab.DRIVE.route) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
        if (folder == graph.session.rootHandle.value) nav.popBackStack(Tab.DRIVE.start, inclusive = false)
        else nav.navigate(Routes.folder(folder))
    }

    @Composable
    fun Drive(handle: Long, onBack: (() -> Unit)?) {
        val vm: DriveViewModel = viewModel(factory = viewModelFactory { initializer { DriveViewModel(graph, handle) } })
        DriveScreen(
            graph = graph,
            viewModel = vm,
            onBack = onBack,
            onOpenFolder = openFolder,
            onOpenSettings = openSettings,
            onSignOut = onSignOut,
        )
    }

    val openPrivate: (dev.megaclient.privatefiles.PrivateEntry) -> Unit = { entry ->
        val route = when (dev.megaclient.sdk.FileKind.of(entry.name)) {
            dev.megaclient.sdk.FileKind.IMAGE, dev.megaclient.sdk.FileKind.VIDEO -> Routes.privateMedia(entry.id)
            dev.megaclient.sdk.FileKind.AUDIO -> Routes.privatePlayer(entry.id)
            else -> Routes.privateFile(entry.id)
        }
        nav.navigate(route)
    }

    // No transitions: a tap or back gesture changes the screen at once. (A fade also left a
    // playing video on top for its duration: the video surface doesn't fade with the screen.)
    androidx.compose.runtime.CompositionLocalProvider(
        dev.megaclient.ui.common.LocalOpenPrivateFiles provides { nav.navigate(Routes.private("")) },
        dev.megaclient.ui.common.LocalOpenNode provides openNode,
    ) {
    NavHost(
        navController = nav,
        startDestination = start,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
    ) {
        composable(Routes.LOGIN) {
            LoginScreen(graph.session, onSignedIn = { nav.navigate(Tab.HOME.route) { popUpTo(0) } })
        }
        navigation(route = Tab.HOME.route, startDestination = Tab.HOME.start) {
            composable(Tab.HOME.start) {
                HomeScreen(graph, openFolder, openSettings, onSignOut)
            }
        }
        navigation(route = Tab.PRIVATE.route, startDestination = Tab.PRIVATE.start) {
            composable(Tab.PRIVATE.start) {
                dev.megaclient.ui.privatefiles.PrivateFilesScreen(
                    graph,
                    path = "",
                    onBack = null,
                    onOpenFolder = { nav.navigate(Routes.private(it)) },
                    onOpen = openPrivate,
                    onOpenAlbum = { nav.navigate(Routes.private(it, album = true)) },
                )
            }
        }
        navigation(route = Tab.DRIVE.route, startDestination = Tab.DRIVE.start) {
            composable(Tab.DRIVE.start) { Drive(DriveViewModel.ROOT, onBack = null) }
        }
        navigation(route = Tab.NOTES.route, startDestination = Tab.NOTES.start) {
            composable(Tab.NOTES.start) {
                NotesScreen(graph, openFolder, openSettings, onSignOut)
            }
        }
        navigation(route = Tab.TRANSFERS.route, startDestination = Tab.TRANSFERS.start) {
            composable(Tab.TRANSFERS.start) { TransfersScreen(graph.transfers, onBack = null) }
        }
        composable(Routes.FOLDER, arguments = listOf(navArgument("handle") { type = NavType.LongType })) { entry ->
            Drive(entry.arguments!!.getLong("handle"), onBack = { nav.popBackStack() })
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(graph, onBack = { nav.popBackStack() })
        }
        composable(
            Routes.PLAYER,
            arguments = listOf(
                navArgument("handle") { type = NavType.LongType },
                navArgument("parent") { type = NavType.LongType },
            ),
        ) { entry ->
            val handle = entry.arguments!!.getLong("handle")
            val parent = entry.arguments!!.getLong("parent")
            val app = (LocalContext.current.applicationContext as MegaClientApp)
            val vm: PlayerViewModel = viewModel(factory = viewModelFactory {
                initializer { PlayerViewModel(app, graph, handle, parent) }
            })
            PlayerScreen(graph, vm, onBack = { nav.popBackStack() }, onOpenFolder = showInDrive)
        }
        composable(Routes.FILE, arguments = listOf(navArgument("handle") { type = NavType.LongType })) { entry ->
            FileScreen(graph, entry.arguments!!.getLong("handle"), onBack = { nav.popBackStack() }, onOpenFolder = showInDrive)
        }
        composable(
            Routes.MEDIA,
            arguments = listOf(
                navArgument("handle") { type = NavType.LongType },
                navArgument("video") { type = NavType.BoolType; defaultValue = false },
                navArgument("list") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { entry ->
            val handle = entry.arguments!!.getLong("handle")
            val kind = if (entry.arguments!!.getBoolean("video")) dev.megaclient.sdk.FileKind.VIDEO else dev.megaclient.sdk.FileKind.IMAGE
            val app = (LocalContext.current.applicationContext as MegaClientApp)
            val vm: ViewerViewModel = viewModel(factory = viewModelFactory {
                initializer { ViewerViewModel(app, graph, handle, kind, privateId = null, listId = entry.arguments?.getString("list")) }
            })
            ViewerScreen(graph, vm, onBack = { nav.popBackStack() }, onOpenFolder = showInDrive)
        }
        composable(
            Routes.PRIVATE,
            arguments = listOf(
                navArgument("path") { type = NavType.StringType; defaultValue = "" },
                navArgument("album") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            dev.megaclient.ui.privatefiles.PrivateFilesScreen(
                graph,
                path = entry.arguments?.getString("path").orEmpty(),
                onBack = { nav.popBackStack() },
                onOpenFolder = { nav.navigate(Routes.private(it)) },
                onOpen = openPrivate,
                album = entry.arguments?.getBoolean("album") ?: false,
                onOpenAlbum = { nav.navigate(Routes.private(it, album = true)) },
            )
        }
        composable(Routes.PRIVATE_MEDIA, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            val id = entry.arguments!!.getString("id")!!
            val stored = graph.privateFiles.byId(id)
            val app = (LocalContext.current.applicationContext as MegaClientApp)
            val vm: ViewerViewModel = viewModel(factory = viewModelFactory {
                initializer {
                    ViewerViewModel(app, graph, stored?.handle ?: 0L, dev.megaclient.sdk.FileKind.of(stored?.name ?: ""), privateId = id, listId = null)
                }
            })
            ViewerScreen(graph, vm, onBack = { nav.popBackStack() }, onOpenFolder = showInDrive)
        }
        composable(Routes.PRIVATE_FILE, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            val id = entry.arguments!!.getString("id")!!
            val handle = graph.privateFiles.byId(id)?.handle ?: 0L
            FileScreen(graph, handle, onBack = { nav.popBackStack() }, onOpenFolder = showInDrive, privateId = id)
        }
        composable(Routes.PRIVATE_PLAYER, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            val id = entry.arguments!!.getString("id")!!
            val handle = graph.privateFiles.byId(id)?.handle ?: 0L
            val app = (LocalContext.current.applicationContext as MegaClientApp)
            val vm: PlayerViewModel = viewModel(factory = viewModelFactory {
                initializer { PlayerViewModel(app, graph, handle, 0L, privateId = id) }
            })
            PlayerScreen(graph, vm, onBack = { nav.popBackStack() }, onOpenFolder = showInDrive)
        }
    }
    }
}

/**
 * Switches to [tab], restoring where the user was in it. Tapping the current tab again goes
 * back to its first screen.
 */
private fun NavHostController.openTab(tab: Tab, reselected: Boolean) {
    if (reselected) {
        popBackStack(tab.start, inclusive = false)
        return
    }
    navigate(tab.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
