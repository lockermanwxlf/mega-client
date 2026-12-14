package dev.megaclient

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavHostController
import dev.megaclient.ui.update.UpdateDialog
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.megaclient.session.SessionState
import dev.megaclient.ui.drive.DriveScreen
import dev.megaclient.ui.drive.DriveViewModel
import dev.megaclient.ui.image.ImageScreen
import dev.megaclient.ui.login.LoginScreen
import dev.megaclient.ui.player.PlayerScreen
import dev.megaclient.ui.player.PlayerViewModel
import dev.megaclient.ui.settings.SettingsScreen
import dev.megaclient.ui.transfers.TransfersScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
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
                AppNavigation(graph)
                UpdateDialog(graph.updater)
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

private object Routes {
    const val LOGIN = "login"
    const val DRIVE = "drive/{handle}"
    const val TRANSFERS = "transfers"
    const val PLAYER = "player/{handle}/{parent}"
    const val IMAGE = "image/{handle}"
    const val SETTINGS = "settings"

    fun drive(handle: Long) = "drive/$handle"
    fun player(handle: Long, parent: Long) = "player/$handle/$parent"
    fun image(handle: Long) = "image/$handle"
}

@Composable
private fun AppNavigation(graph: AppGraph) {
    val nav = rememberNavController()
    val scope = rememberCoroutineScope()
    // A saved session opens straight into the drive, drawn from the snapshot cache while the
    // session resumes in the background. No blocking splash.
    val start = if (graph.session.hasSession) Routes.drive(DriveViewModel.ROOT) else Routes.LOGIN

    LaunchedEffect(Unit) {
        graph.session.state.collect { state ->
            if (state == SessionState.SignedOut && nav.currentDestination?.route != Routes.LOGIN) {
                nav.navigate(Routes.LOGIN) { popUpTo(0) }
            }
        }
    }

    NavHost(navController = nav, startDestination = start) {
        composable(Routes.LOGIN) {
            LoginScreen(graph.session, onSignedIn = { nav.openRoot() })
        }
        composable(Routes.DRIVE, arguments = listOf(navArgument("handle") { type = NavType.LongType })) { entry ->
            val handle = entry.arguments!!.getLong("handle")
            val vm: DriveViewModel = viewModel(factory = viewModelFactory { initializer { DriveViewModel(graph, handle) } })
            DriveScreen(
                graph = graph,
                viewModel = vm,
                onBack = if (handle == DriveViewModel.ROOT) null else ({ nav.popBackStack() }),
                onOpenFolder = { nav.navigate(Routes.drive(it)) },
                onOpenVideo = { h, parent -> nav.navigate(Routes.player(h, parent)) },
                onOpenImage = { nav.navigate(Routes.image(it)) },
                onOpenTransfers = { nav.navigate(Routes.TRANSFERS) },
                onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                onSignOut = { scope.launch { graph.signOut() } },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(graph.settings, onBack = { nav.popBackStack() })
        }
        composable(Routes.TRANSFERS) {
            TransfersScreen(graph.transfers, onBack = { nav.popBackStack() })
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
            PlayerScreen(vm, onBack = { nav.popBackStack() })
        }
        composable(Routes.IMAGE, arguments = listOf(navArgument("handle") { type = NavType.LongType })) { entry ->
            ImageScreen(graph, entry.arguments!!.getLong("handle"), onBack = { nav.popBackStack() })
        }
    }
}

private fun NavHostController.openRoot() {
    navigate(Routes.drive(DriveViewModel.ROOT)) { popUpTo(0) }
}
