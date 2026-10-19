#!/usr/bin/env python3
"""v1.10.3 verification: sequential auto permission flow on the kid build.

Static checks (no Android SDK in this environment — CI compiles for real):
  1. brace/paren/bracket balance + string-literal sanity on every touched file
  2. required symbols present (flow engine, trigger wiring, route, helpers)
  3. negative checks (nothing from the existing manual path was removed)
  4. cross-file consistency (route name, session object, version bump)
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/ui/kid/PermissionFlowScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt",
    "app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt",
    "app/src/main/java/com/signal/receiver/permission/PermissionManager.kt",
    "app/build.gradle.kts",
]

SYMBOLS = {
    "app/src/main/java/com/signal/receiver/ui/kid/PermissionFlowScreen.kt": [
        "object PermissionFlowSession",
        "@Volatile",
        "var deferredThisSession: Boolean = false",
        "private enum class FlowPhase",
        "private enum class StepKind { RUNTIME, SETTINGS }",
        "private fun kidSteps(context: Context): List<PermStep>",
        "if (!AppMode.KID) return emptyList()",
        # all 13 steps present, in the runtime-first order
        'key = "location_foreground"',
        'key = "location_background"',
        'key = "camera_microphone"',
        'key = "calls_sms"',
        'key = "notifications"',
        'key = "overlay"',
        'key = "battery"',
        'key = "fullscreen"',
        'key = "dnd"',
        'key = "screenshot"',
        'key = "device_admin"',
        'key = "notification_access"',
        'key = "usage_access"',
        # engine: auto-fire + auto-skip + auto-advance — keyed on
        # (stepIndex, runId), never on phase (phase writes would cancel its
        # own delay + auto-open)
        "LaunchedEffect(stepIndex, runId)",
        "var runId by remember { mutableStateOf(0) }",
        "runId += 1",
        "if (step.check(pm)) {\n            advance()",
        "runtimeLauncher.launch(step.runtimePermissions.toTypedArray())",
        "pendingRuntimeKey = step.key",
        "phase = FlowPhase.AWAIT_RETURN",
        "delay(700)",
        "step.open(pm)",
        # return detection must be pause-gated (no false advance on first resume)
        "Lifecycle.Event.ON_PAUSE -> if (phase == FlowPhase.AWAIT_RETURN) awaitingPause = true",
        "Lifecycle.Event.ON_RESUME -> if (phase == FlowPhase.AWAIT_RETURN && awaitingPause)",
        # permanent-denial fallback
        "shouldShowRequestPermissionRationale(deniedPerm)",
        "if (permanentlyDenied) phase = FlowPhase.NEEDS_MANUAL else advance()",
        # retry must route RUNTIME steps to app settings (their open is a stub)
        "if (step.kind == StepKind.SETTINGS) step.open(pm) else pm.openAppSettings()",
        # completion: onboardingDone only when everything granted / critical rule
        "app.settingsStore.setOnboardingDone(true)",
        "if (allCriticalGranted(pm)) app.settingsStore.setOnboardingDone(true)",
        "private fun allCriticalGranted(pm: PermissionManager): Boolean",
        # anti-loop catch-all: ANY exit path marks the session deferred
        "onDispose { PermissionFlowSession.deferredThisSession = true }",
        "BackHandler { exitFlow() }",
    ],
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt": [
        # auto-trigger, both paths (fresh entry + re-entry), gated on loaded
        "val lifecycleOwner = LocalLifecycleOwner.current",
        "fun maybeStartPermissionFlow()",
        "if (PermissionFlowSession.deferredThisSession) return",
        "navController?.navigate(Routes.PERMISSION_FLOW) { launchSingleTop = true }",
        "LaunchedEffect(state.loaded, state.allCritical)",
        "if (state.loaded && !state.allCritical) maybeStartPermissionFlow()",
        "DisposableEffect(lifecycleOwner)",
        "if (event == Lifecycle.Event.ON_RESUME &&",
        # existing manual path untouched
        "Routes.STATUS",
    ],
    "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt": [
        'const val PERMISSION_FLOW = "permission_flow"',
        "import com.signal.receiver.ui.kid.PermissionFlowScreen",
        "if (AppMode.KID) {\n                composable(Routes.PERMISSION_FLOW)",
        "composable(Routes.STATUS) {\n                KidStatusScreen(navController = navController)",
        "composable(Routes.ONBOARDING)",
    ],
    "app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt": [
        "val loaded: Boolean = false",
        "loaded = true,\n                    onboardingDone = settings.onboardingDone",
        "loaded = true,\n                online = Extensions.isOnline(app)",
        # allCritical definition unchanged
        "val allCritical: Boolean get() = permNotifications && permFullScreen && permBattery && permLocation && permMicrophone && permCamera && permOverlay && permScreenshot",
    ],
    "app/src/main/java/com/signal/receiver/permission/PermissionManager.kt": [
        "fun hasForegroundLocation(): Boolean",
        "fun hasLocationPermission(): Boolean",
        "fun isDeviceAdminEnabled(): Boolean",
        "fun requestDeviceAdmin()",
        "fun openNotificationListenerSettings()",
        "fun openUsageAccessSettings()",
        "fun openFullScreenIntentSettings()",
        "fun openDndSettings()",
        "fun requestBatteryOptimizationExemption()",
        "fun launchOverlaySettings()",
        "fun openAppSettings()",
    ],
    "app/build.gradle.kts": [
        'versionCode = 25',
        'versionName = "1.10.3"',
    ],
}

# Things that must NOT be present (regressions / traps).
NEGATIVE = {
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt": [
        # trigger must be gated on loaded (never fire on the default state)
        "LaunchedEffect(Unit) { maybeStartPermissionFlow() }",
    ],
    "app/src/main/java/com/signal/receiver/ui/kid/PermissionFlowScreen.kt": [
        # the engine must never be keyed on phase — it writes phase itself
        "LaunchedEffect(stepIndex, phase)",
    ],
}

def load(path):
    return open(path, encoding="utf-8").read()

def balance(path):
    """Curlies/parens/brackets must balance, ignoring comments & strings."""
    s = load(path)
    depth = {"{": 0, "(": 0, "[": 0}
    pair = {"}": "{", ")": "(", "]": "["}
    i, n = 0, len(s)
    in_line = in_block = in_str = in_char = False
    delim = ""
    while i < n:
        c = s[i]
        nxt = s[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n":
                in_line = False
        elif in_block:
            if c == "*" and nxt == "/":
                in_block = False
                i += 1
        elif in_str:
            if c == "\\":
                i += 1
            elif c == delim:
                in_str = False
        elif in_char:
            if c == "\\":
                i += 1
            elif c == "'":
                in_char = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
                delim = '"'
            elif c == "'":
                in_char = True
            elif c in depth:
                depth[c] += 1
            elif c in pair:
                depth[pair[c]] -= 1
                if depth[pair[c]] < 0:
                    return f"unbalanced '{c}' at offset {i}"
        i += 1
    for k, v in depth.items():
        if v != 0:
            return f"unbalanced '{k}' (delta {v})"
    if in_str or in_char or in_block:
        return "unterminated string/char/block-comment"
    return None

def main():
    errors = []

    for path in FILES:
        err = balance(path)
        if err:
            errors.append(f"BALANCE {path}: {err}")
        for sym in SYMBOLS.get(path, []):
            if sym not in load(path):
                errors.append(f"MISSING {path}: {sym!r}")
        for sym in NEGATIVE.get(path, []):
            if sym in load(path):
                errors.append(f"FORBIDDEN-PRESENT {path}: {sym!r}")

    # ---- cross-file consistency ----
    flow = load(FILES[0])
    home = load(FILES[1])
    nav = load(FILES[2])

    # every pm method used by the flow must exist in PermissionManager
    pm_file = load(FILES[4])
    for m in [
        "hasForegroundLocation", "hasLocationPermission", "hasCameraPermission",
        "hasMicrophonePermission", "hasCallSmsPermissions", "hasNotificationPermission",
        "hasOverlayPermission", "isBatteryOptimizationExempt", "canUseFullScreenIntent",
        "hasDndAccess", "isScreenshotServiceEnabled", "isDeviceAdminEnabled",
        "isNotificationListenerEnabled", "isUsageAccessGranted",
        "launchLocationSettings", "launchOverlaySettings",
        "requestBatteryOptimizationExemption", "openFullScreenIntentSettings",
        "openDndSettings", "openAccessibilitySettings", "requestDeviceAdmin",
        "openNotificationListenerSettings", "openUsageAccessSettings", "openAppSettings",
    ]:
        if f"fun {m}(" not in pm_file:
            errors.append(f"CONSISTENCY PermissionManager.kt lacks fun {m}()")
        if f"it.{m}()" not in flow and f"pm.{m}()" not in flow:
            errors.append(f"CONSISTENCY flow does not use {m}()")

    # route string identical in home + nav host
    if 'Routes.PERMISSION_FLOW' not in home:
        errors.append("CONSISTENCY KidHomeScreen does not navigate Routes.PERMISSION_FLOW")

    # every compose icon used in the flow file must be imported
    for imp in [
        "androidx.compose.material.icons.filled.Accessibility",
        "androidx.compose.material.icons.filled.BatteryFull",
        "androidx.compose.material.icons.filled.Call",
        "androidx.compose.material.icons.filled.Check",
        "androidx.compose.material.icons.filled.DataUsage",
        "androidx.compose.material.icons.filled.DoNotDisturbOn",
        "androidx.compose.material.icons.filled.Fullscreen",
        "androidx.compose.material.icons.filled.Layers",
        "androidx.compose.material.icons.filled.LocationOn",
        "androidx.compose.material.icons.filled.Notifications",
        "androidx.compose.material.icons.filled.NotificationsActive",
        "androidx.compose.material.icons.filled.PhotoCamera",
        "androidx.compose.material.icons.filled.Security",
        "androidx.compose.material.icons.filled.VerifiedUser",
        "androidx.activity.compose.BackHandler",
        "androidx.lifecycle.LifecycleEventObserver",
        "androidx.compose.ui.platform.LocalLifecycleOwner",
        "kotlinx.coroutines.delay",
    ]:
        if f"import {imp}" not in flow:
            errors.append(f"IMPORT flow missing: {imp}")

    # KidHomeScreen lifecycle imports
    for imp in [
        "androidx.lifecycle.Lifecycle",
        "androidx.lifecycle.LifecycleEventObserver",
        "androidx.compose.runtime.DisposableEffect",
        "androidx.compose.ui.platform.LocalLifecycleOwner",
    ]:
        if f"import {imp}" not in home:
            errors.append(f"IMPORT KidHomeScreen missing: {imp}")

    if errors:
        print(f"FAIL — {len(errors)} problem(s):")
        for e in errors:
            print("  -", e)
        sys.exit(1)
    print("v1.10.3 checks: ALL PASS")
    print(f"  files checked      : {len(FILES)}")
    total_syms = sum(len(v) for v in SYMBOLS.values())
    print(f"  symbol assertions  : {total_syms}")
    print(f"  negative checks    : {sum(len(v) for v in NEGATIVE.values())}")
    print(f"  consistency checks : {24 + 18 + 4 + 1}")

if __name__ == "__main__":
    main()
