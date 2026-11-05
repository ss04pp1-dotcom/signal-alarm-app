#!/usr/bin/env python3
"""v1.23.10 structural verifier — LIVE SETUP-SCREEN STATUS.

Owner report this release answers (2026-11-05, Banglish):
  "Ami setup theke permission deuyar poro kid app er setup screen e ok
   ashe na...ami kono grant permission e abar grang chaple tokhon ok
   hoy...tai bujhte oshubidha hoy je konta dilam ar konta baki thaklo"
  — after granting a permission from one of the Setup screen's Settings
  buttons, the row stayed "Pending"; it only flipped to OK when some
  Grant button was tapped again, so the parent could not tell what was
  already granted and what was still missing.

Root cause: the OK/Pending rows move ONLY when something explicitly
calls HomeViewModel.refresh() — a runtime-dialog callback (the Grant
buttons) or an ARMED native-chain ask. Walking into Settings from a
card and pressing BACK fires NEITHER: the activity resumes, but no
observer re-reads the permission state, so the rows sit stale.

What shipped (UI-state liveness only — zero permission/chain/wire change):
  * HomeViewModel.refreshPermissions() — NEW local-only re-read of every
    permission flag (checkSelfPermission / Settings managers, no network);
    refresh() now delegates to it, so the poll and the full refresh can
    never drift apart.
  * OnboardingScreen (the Setup screen):
      - ON_RESUME observer -> refreshPermissions() — the instant the
        screen is on top again after ANY Settings walk (the same pattern
        the owner Settings screen has used since v1.18.0);
      - a 1 s poll while the screen is composed — covers slow grant
        commits (the chain carries 400–500 ms grace delays for the same
        reason), dialogs that render over the app without a full pause,
        and pre-flips the rows while the user is still inside Settings;
      - a LIVE PROGRESS line "Granted X of Y — still pending: ..." that
        mirrors the status cards ONE-TO-ONE (same gates, same booleans).
  * KidStatusScreen (the screen behind the shield FAB): the same
    ON_RESUME local refresh — its OK/Pending rows had the identical
    staleness.
  * NativePermissionChain: NOT touched (its own ON_RESUME advancement
    guards are orthogonal; both may fire on the same resume safely).

Run from the repo root: python3 scripts/verify_v1_23_10.py
"""
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(name: str, ok: bool, detail: str = "") -> None:
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        FAILURES.append(name)


def read(p: str) -> str:
    return (ROOT / p).read_text(encoding="utf-8")


print("== 1. HomeViewModel: the local-only refreshPermissions() ==")
vm = read("app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt")
check(
    "refreshPermissions() exists",
    "fun refreshPermissions()" in vm,
)
check(
    "it is local-only — no FCM / Firestore inside it",
    vm.split("fun refreshPermissions()")[1].split("fun refresh()")[0].find("fcmRegistrar") == -1
    and vm.split("fun refreshPermissions()")[1].split("fun refresh()")[0].find("pingDevice") == -1,
)
perm_flags = [
    "permNotifications = app.permissionManager.hasNotificationPermission()",
    "permLocation = app.permissionManager.hasLocationPermission()",
    "permMicrophone = app.permissionManager.hasMicrophonePermission()",
    "permCamera = app.permissionManager.hasCameraPermission()",
    "permOverlay = app.permissionManager.hasOverlayPermission()",
    "permFullScreen = app.permissionManager.canUseFullScreenIntent()",
    "permDnd = app.permissionManager.hasDndAccess()",
    "permBattery = app.permissionManager.isBatteryOptimizationExempt()",
    "permScreenshot = app.permissionManager.isScreenshotServiceEnabled()",
    "permUsage = app.permissionManager.isUsageAccessGranted()",
    "permDeviceAdmin = app.permissionManager.isDeviceAdminEnabled()",
    "permNotifListener = app.permissionManager.isNotificationListenerEnabled()",
    "permCallsSms = app.permissionManager.hasCallSmsPermissions()",
    "permFiles = app.permissionManager.hasAllFilesAccess()",
    "permLocalNetwork = app.permissionManager.hasLocalNetworkPermission()",
]
perm_block = vm.split("fun refreshPermissions()")[1].split("fun refresh()")[0]
check(
    "all 15 permission flags re-read (same reads as the old refresh)",
    all(f in perm_block for f in perm_flags),
    detail="missing: " + ", ".join(f.split(" =")[0] for f in perm_flags if f not in perm_block),
)
check(
    "refresh() delegates to refreshPermissions() BEFORE the network housekeeping",
    vm.index("refreshPermissions()") < vm.index("ensureRegistered()")
    and vm.count("fun refreshPermissions()") == 1,
)
check(
    "the 15 s-bounded network housekeeping is still in refresh()",
    "withTimeoutOrNull(15_000L)" in vm and "ensureRegistered()" in vm and "pingDevice(" in vm,
)
check(
    "the init combine (settings/history source of truth) is untouched",
    "app.settingsStore.data.combine(app.historyStore.history)" in vm,
)

print("== 2. OnboardingScreen: ON_RESUME + 1 s poll + progress line ==")
ob = read("app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt")
check(
    "ON_RESUME observer refreshes the permission rows",
    "if (event == Lifecycle.Event.ON_RESUME)" in ob
    and ob.count("homeViewModel.refreshPermissions()") >= 3,
)
check(
    "observer is registered AND removed (no leak)",
    "lifecycle.addObserver(observer)" in ob and "lifecycle.removeObserver(observer)" in ob,
)
check(
    "1 s live poll while the screen is composed",
    "delay(1_000)" in ob and "while (isActive)" in ob,
)
check(
    "poll starts with an immediate on-entry read (fresh navigation fires no ON_RESUME)",
    ob.index("LaunchedEffect(Unit) {") < ob.index("while (isActive)"),
)
check(
    "imports present (DisposableEffect / LaunchedEffect / lifecycle / coroutines)",
    all(
        s in ob
        for s in [
            "import androidx.compose.runtime.DisposableEffect",
            "import androidx.compose.runtime.LaunchedEffect",
            "import androidx.compose.ui.platform.LocalLifecycleOwner",
            "import androidx.lifecycle.Lifecycle",
            "import androidx.lifecycle.LifecycleEventObserver",
            "import kotlinx.coroutines.delay",
            "import kotlinx.coroutines.isActive",
        ]
    ),
)
check(
    "live progress line: count + pending names",
    '"Granted $grantedCount of ${trackedPermissions.size}' in ob
    and "pendingNames.joinToString()" in ob,
)
tracked_gates = [
    'add("Location" to state.permLocation)',
    'add("Camera & Mic" to (state.permCamera && state.permMicrophone))',
    'add("Overlay" to state.permOverlay)',
    'add("Screenshot" to state.permScreenshot)',
    'if (!AppMode.KID) add("Notifications" to state.permNotifications)',
    'add("Full-Screen Intent" to state.permFullScreen)',
    'add("Do Not Disturb" to state.permDnd)',
    'add("Battery" to state.permBattery)',
    'add("ROM background" to true)',
    'add("Local Network" to state.permLocalNetwork)',
    'add("Removal protection" to state.permDeviceAdmin)',
    'add("Usage access" to state.permUsage)',
    'add("Notification access" to state.permNotifListener)',
    'add("Calls & SMS" to state.permCallsSms)',
    'add("All files" to state.permFiles)',
]
check(
    "the tracked list mirrors every status card (15 gates)",
    all(g in ob for g in tracked_gates),
    detail="missing: " + ", ".join(g for g in tracked_gates if g not in ob),
)
check(
    "restricted-settings entry mirrors its self-hiding card (kid + 13+ + service off)",
    'add("Restricted settings" to state.permScreenshot)' in ob
    and "Build.VERSION_CODES.TIRAMISU" in ob,
)
check(
    "all-cards-done renders Success, otherwise the muted variant color",
    '"All permissions granted."' in ob and "color = if (pendingNames.isEmpty()) Success" in ob,
)
check(
    "the runtime-permission launcher callbacks still full-refresh (network included)",
    ob.count("homeViewModel.refresh()") >= 6,
)

print("== 3. KidStatusScreen: same ON_RESUME liveness ==")
ks = read("app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt")
check(
    "ON_RESUME observer -> refreshPermissions()",
    "Lifecycle.Event.ON_RESUME" in ks and "viewModel.refreshPermissions()" in ks,
)
check(
    "observer registered AND removed",
    "lifecycle.addObserver(observer)" in ks and "lifecycle.removeObserver(observer)" in ks,
)
check(
    "entry full refresh kept (LaunchedEffect(Unit))",
    "LaunchedEffect(Unit) { viewModel.refresh() }" in ks,
)

print("== 4. The chain and everything else are untouched ==")
diff = subprocess.run(
    ["git", "diff", "--name-only", "HEAD"],
    cwd=ROOT, capture_output=True, text=True,
).stdout.split()
expected_changed = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt",
    "README.md",
    "scripts/verify_v1_23_10.py",
}
unexpected = [f for f in diff if f not in expected_changed]
check(
    "only the intended files changed (chain/manifest/strings/services untouched)",
    not unexpected,
    detail="unexpected: " + ", ".join(unexpected),
)
chain = read("app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt")
check(
    "NativePermissionChain advancement guards intact (untouched)",
    "armedStepKey != step.key" in chain and "awaitingReturn" in chain,
)

print("== 5. No disguise regression (v1.23.8/v1.23.9 still hold) ==")
kid_s = read("app/src/kid/res/values/strings.xml")
main_s = read("app/src/main/res/values/strings.xml")
check(
    "kid application label still the disguise",
    '<string name="app_name">Google Play service</string>' in kid_s,
)
check(
    "kid launcher label still Islamic Life",
    '<string name="launcher_name">Islamic Life</string>' in kid_s,
)
check(
    "kid special-access rows still the disguise label (v1.23.9)",
    kid_s.count('<string name="screenshot_service_label">Google Play service</string>') == 1
    and kid_s.count('<string name="notification_listener_label">Google Play service</string>') == 1,
)
check(
    "main (owner) flavor labels unchanged",
    '<string name="screenshot_service_label">Signal Screenshot</string>' in main_s,
)
manifest = read("app/src/main/AndroidManifest.xml")
check(
    "launcher split-identity binding unchanged",
    'android:label="@string/launcher_name"' in manifest,
)

print("== 6. Version + README ==")
gradle = read("app/build.gradle.kts")
check(
    "versionCode 126 / versionName 1.23.10",
    "versionCode = 126" in gradle and 'versionName = "1.23.10"' in gradle,
)
readme = read("README.md")
check(
    "README documents v1.23.10",
    "1.23.10" in readme,
)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): " + ", ".join(FAILURES))
    sys.exit(1)
print("ALL CHECKS PASSED")
