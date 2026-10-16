package com.signal.receiver.ui.nav

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.signal.receiver.R
import com.signal.receiver.ui.history.HistoryScreen
import com.signal.receiver.ui.home.HomeScreen
import com.signal.receiver.ui.kid.KidHomeScreen
import com.signal.receiver.ui.onboarding.OnboardingScreen
import com.signal.receiver.ui.sender.SenderScreen
import com.signal.receiver.ui.settings.SettingsScreen
import com.signal.receiver.util.AppMode

object Routes {
    const val HOME = "home"
    const val SENDER = "sender"
    const val SETTINGS = "settings"
    const val HISTORY = "history"
    const val ONBOARDING = "onboarding"
}

private data class BottomItem(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

@Composable
fun AppNavHost() {
    val navController: NavHostController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    // KID (sold-device) build has NO tabs at all — the holder only ever sees
    // the passive status screen and (re)runs setup from there.
    val items = if (AppMode.KID) emptyList() else listOf(
        BottomItem(Routes.HOME, "Home", Icons.Filled.SignalCellularAlt),
        BottomItem(Routes.SENDER, "Sender", Icons.Filled.Send),
        BottomItem(Routes.HISTORY, "History", Icons.Filled.History),
        BottomItem(Routes.SETTINGS, "Settings", Icons.Filled.Settings),
    )

    val showBottomBar = currentRoute in items.map { it.route }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                navigationIcon = {
                    if (currentRoute != Routes.HOME) {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    items.forEach { item ->
                        NavigationBarItem(
                            selected = currentRoute == item.route,
                            onClick = {
                                if (currentRoute != item.route) {
                                    navController.navigate(item.route) {
                                        launchSingleTop = true
                                        restoreState = true
                                        popUpTo(Routes.HOME) { saveState = true }
                                    }
                                }
                            },
                            icon = { Icon(item.icon, contentDescription = item.label) },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding: PaddingValues ->
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.HOME) {
                if (AppMode.KID) {
                    KidHomeScreen(navController = navController)
                } else {
                    HomeScreen(navController = navController)
                }
            }
            // Sender / History / Settings exist ONLY in the full (owner) build.
            if (!AppMode.KID) {
                composable(Routes.SENDER) { SenderScreen() }
                composable(Routes.HISTORY) { HistoryScreen() }
                composable(Routes.SETTINGS) { SettingsScreen() }
            }
            composable(Routes.ONBOARDING) { 
                OnboardingScreen(onCompleted = { 
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.HOME) { inclusive = true }
                    }
                }) 
            }
        }
    }
}
