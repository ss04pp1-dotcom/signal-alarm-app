package com.signal.receiver.ui.nav

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.ScreenShare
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.google.firebase.auth.FirebaseAuth
import com.signal.receiver.SignalApp
import com.signal.receiver.ui.account.AccountScreen
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.signal.receiver.R
import com.signal.receiver.ui.control.ScreenControlScreen
import com.signal.receiver.ui.control.UnlockReplayScreen
import com.signal.receiver.ui.history.HistoryScreen
import com.signal.receiver.ui.home.HomeScreen
import com.signal.receiver.ui.kid.KidHomeScreen
import com.signal.receiver.ui.kid.KidStatusScreen
import com.signal.receiver.ui.onboarding.OnboardingScreen
import com.signal.receiver.ui.power.PowerConsoleScreen
import com.signal.receiver.ui.power.PowerFeatureScreen
import com.signal.receiver.ui.sender.SenderScreen
import com.signal.receiver.ui.settings.SettingsScreen
import com.signal.receiver.util.AppMode

object Routes {
    const val HOME = "home"
    const val SENDER = "sender"
    const val SETTINGS = "settings"
    const val HISTORY = "history"
    const val ONBOARDING = "onboarding"
    const val STATUS = "status"
    /** v1.22.0 SCREEN CONTROL — its own standalone bottom-bar tab, exactly
     *  as the user asked: fully separate from the Sender, its own screen,
     *  its own session driver. */
    const val CONTROL = "control"
    /** v1.23.21 POWER CONSOLE — its own standalone bottom-bar tab (the
     *  user's "akdom alada screen e alada feature" ask): the hub lists
     *  every power with its live state; each entry opens the feature's
     *  OWN dedicated screen. */
    const val POWER = "power"
    /** Route pattern for one feature's dedicated screen. */
    const val POWER_FEATURE = "power_feature/{key}"
    /** v1.23.22 UNLOCK REPLAY — the saved-unlock-recordings screen: its
     *  own dedicated page (the user's same "each feature on its own
     *  screen" rule), entered from the Control tab. A replay is pure
     *  owner-side automation of the existing control protocol — no wire,
     *  no kid-side, no manifest change. */
    const val UNLOCK_REPLAY = "unlock_replay"
}

private data class BottomItem(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AppNavHost() {
    // v1.18.0 (audit S2): the account gate. Everything below renders only
    // when this phone is signed in with the shared owner account; otherwise
    // the one-time Account screen is shown (fresh install, an upgraded
    // pre-v1.18.0 anonymous session, or signed out). Firebase persists the
    // session, so after the one-time setup this check resolves instantly.
    //
    // v1.19.0: the gate applies to the OWNER (full) build ONLY. The kid
    // build must not show ANY account UI — no login, no email, nothing the
    // holder of a sold phone could see or tamper with. A kid phone without
    // an account session simply keeps working on its anonymous session
    // until the owner links it remotely (Sender -> Manage devices ->
    // LINK ACCOUNT), which signs it in invisibly in the background.
    val app = SignalApp.get(LocalContext.current)
    var needsAccount by remember { mutableStateOf(false) }
    var authChecked by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener {
            needsAccount = app.authGate.needsAccountUi()
        }
        FirebaseAuth.getInstance().addAuthStateListener(listener)
        onDispose { FirebaseAuth.getInstance().removeAuthStateListener(listener) }
    }
    // First evaluation (also covers a listener that never fires because the
    // user object is cached and unchanged). v1.19.2: the FULL async check —
    // a phone whose sign-in was interrupted after Firebase persisted the
    // session but before the local identity (email + media key) landed has
    // needsAccountUi()==false yet is NOT set up; re-showing the Account
    // screen once heals it (the re-typed password re-derives the media key).
    // The auth-state listener above stays on the cheap sync check so a
    // mid-sign-in snapshot can never flash the Account screen back up.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        needsAccount = app.authGate.needsSetup()
        authChecked = true
    }
    if (authChecked && needsAccount && !AppMode.KID) {
        AccountScreen(onDone = { needsAccount = false })
        return
    }
    // v1.23.70 (audit #26): no pre-check FLASH of the main UI. authChecked
    // starts false, and the old code rendered the full Scaffold for the
    // frames before LaunchedEffect finished — then swapped in the Account
    // screen — a momentary flash of the signed-out main UI (and a wasted
    // composition of every tab). While the async setup check is still in
    // flight on the FULL flavor, render NOTHING (one quiet frame beats a
    // flash); the kid flavor has no gate and never waits.
    if (!authChecked && !AppMode.KID) {
        return
    }

    val navController: NavHostController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    // KID build has custom Islamic Life bottom navigation inside KidHomeScreen
    // v1.22.0: CONTROL is its OWN independent tab in the bottom bar (user's
    // explicit request) — after History, before Settings.
    val items = if (AppMode.KID) emptyList() else listOf(
        BottomItem(Routes.HOME, "Home", Icons.Filled.SignalCellularAlt),
        BottomItem(Routes.SENDER, "Sender", Icons.Filled.Send),
        BottomItem(Routes.HISTORY, "History", Icons.Filled.History),
        BottomItem(Routes.CONTROL, "Control", Icons.Filled.ScreenShare),
        BottomItem(Routes.POWER, "Power", Icons.Filled.Bolt),
        BottomItem(Routes.SETTINGS, "Settings", Icons.Filled.Settings),
    )

    val showBottomBar = !AppMode.KID && currentRoute in items.map { it.route }
    val showTopBar = !AppMode.KID || currentRoute != Routes.HOME

    Scaffold(
        topBar = {
            if (showTopBar) {
                TopAppBar(
                    // v1.23.8: in-app chrome follows the LAUNCHER identity
                    // ("Islamic Life" on kid / "Signal Receiver" on full),
                    // never the system-facing app_name.
                    title = { Text(stringResource(R.string.launcher_name)) },
                    navigationIcon = {
                        if (currentRoute != Routes.HOME) {
                            IconButton(onClick = { navController.popBackStack() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                    },
                )
            }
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
        val padding = if (AppMode.KID && currentRoute == Routes.HOME) PaddingValues() else innerPadding
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(padding),
        ) {
            composable(Routes.HOME) {
                if (AppMode.KID) {
                    KidHomeScreen(navController = navController)
                } else {
                    HomeScreen(navController = navController)
                }
            }
            // Sender / History / Control / Power / Settings exist ONLY in
            // the full (owner) build.
            if (!AppMode.KID) {
                composable(Routes.SENDER) { SenderScreen() }
                composable(Routes.HISTORY) { HistoryScreen() }
                // v1.23.22: the Control tab now carries the door to the
                // Unlock Replay screen (the recordings live on their OWN
                // dedicated page, not a sub-card of Control).
                composable(Routes.CONTROL) {
                    ScreenControlScreen(
                        onOpenReplay = { navController.navigate(Routes.UNLOCK_REPLAY) },
                    )
                }
                composable(Routes.SETTINGS) { SettingsScreen() }
                // v1.23.21 POWER CONSOLE — the hub (its own bottom-bar tab)
                // plus one dedicated screen per power, addressed by key.
                composable(Routes.POWER) { PowerConsoleScreen(navController) }
                composable(
                    route = Routes.POWER_FEATURE,
                    arguments = listOf(navArgument("key") { type = NavType.StringType }),
                ) { entry ->
                    PowerFeatureScreen(entry.arguments?.getString("key"))
                }
                // v1.23.22 UNLOCK REPLAY — the standalone replay screen
                // (full build only, like every owner feature).
                composable(Routes.UNLOCK_REPLAY) {
                    UnlockReplayScreen(
                        onOpenControl = {
                            navController.navigate(Routes.CONTROL) {
                                launchSingleTop = true
                            }
                        },
                    )
                }
            }
            composable(Routes.ONBOARDING) { 
                OnboardingScreen(onCompleted = { 
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.HOME) { inclusive = true }
                    }
                }) 
            }
            // v1.23.47 (full-project audit F-37): the English monitoring-
            // status console (KidStatusScreen) is FULL-BUILD ONLY now. It
            // used to register in the KID NavHost too — nothing navigates
            // to the route today, but a future deep link / refactor would
            // have handed the kid holder a fully-decoyed English console
            // (a total disguise breach for zero feature value). The stale
            // "no navigator" comment above the kid branch is gone with it.
            if (!AppMode.KID) {
                composable(Routes.STATUS) {
                    KidStatusScreen(navController = navController)
                }
            }
        }
    }
}
