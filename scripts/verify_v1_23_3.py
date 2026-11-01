#!/usr/bin/env python3
"""v1.23.3 structural verifier.

Owner request this release answers (2026-11-01, Banglish):
  "assa permission dile shathey shathey ok hoy na pending thake...
   Pore ok hoy grant chap dile... dekho to kno"
  — after tapping Allow in a permission popup, the Setup screen's
  OK/Pending row did NOT flip immediately; it stayed Pending and only a
  LATER Grant press made it show OK.

Root cause: HomeViewModel.refresh() ran its network housekeeping FIRST
(ensureRegistered() — up to a 10 s FCM token fetch; pingDevice() — a
Firestore write that takes seconds online and hangs UNBOUNDED offline;
runCatching catches throws, never a suspension that never resumes) and
only wrote the fresh permission state to the UI AFTER both completed.
So the row lagged the actual grant by seconds, or forever on a flaky
network — and whichever later refresh completed after the network got
the credit ("press Grant again and it registers").

Fix verified here: the permission-state write goes FIRST (all local,
fast checks), the network housekeeping follows AFTER, bounded by a
15 s withTimeoutOrNull. NOTHING else changes — no chain step, ask
order, dialog or walk is touched.

Run from the repo root: python3 scripts/verify_v1_23_3.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(name: str, ok: bool, detail: str = "") -> None:
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        FAILURES.append(name)


def read(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


print("== A. HomeViewModel.refresh() — state FIRST, network AFTER, bounded ==")
vm = read("app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt")
check("A1 refresh() exists exactly once", vm.count("fun refresh()") == 1)
refresh_body = vm[vm.find("fun refresh()"):]

state_write = refresh_body.find("_ui.value = _ui.value.copy(")
# The actual CALL sites carry the receiver prefix (app.…); the explanatory
# comment inside refresh() mentions the bare names, so search for the calls.
fcm_call = refresh_body.find("app.fcmRegistrar.ensureRegistered()")
ping_call = refresh_body.find("app.firestoreRepository.pingDevice(")
check("A2 permission-state write comes FIRST (before ensureRegistered/pingDevice)",
      state_write != -1 and fcm_call != -1 and ping_call != -1 and
      state_write < fcm_call and state_write < ping_call,
      f"state_write={state_write}, fcm={fcm_call}, ping={ping_call}")

check("A3 network housekeeping bounded by withTimeoutOrNull(15_000L)",
      "withTimeoutOrNull(15_000L)" in refresh_body and
      refresh_body.find("withTimeoutOrNull(15_000L)") < fcm_call)

check("A4 withTimeoutOrNull imported",
      "import kotlinx.coroutines.withTimeoutOrNull" in vm)

# Every permission field still written by the copy (nothing dropped in
# the reorder).
fields = [
    "permNotifications", "permLocation", "permMicrophone", "permCamera",
    "permOverlay", "permFullScreen", "permDnd", "permBattery",
    "permScreenshot", "permUsage", "permDeviceAdmin", "permNotifListener",
    "permCallsSms", "permFiles", "permLocalNetwork", "loaded", "online",
]
copy_block = refresh_body[refresh_body.find("_ui.value = _ui.value.copy("):
                          refresh_body.find(")", refresh_body.find("online ="))]
missing = [f for f in fields if f"{f} = " not in copy_block]
check("A5 all 17 state fields still written in the copy", not missing,
      f"missing: {missing}")

check("A6 FCM re-register still happens (housekeeping preserved)",
      "app.fcmRegistrar.ensureRegistered()" in refresh_body)
check("A7 Firestore presence ping still happens (housekeeping preserved)",
      "app.firestoreRepository.pingDevice(" in refresh_body)
check("A8 init combine collector unchanged (settings+history -> fresh reads)",
      "app.settingsStore.data.combine(app.historyStore.history)" in vm)
check("A9 no second refresh-like writer of stale state was introduced",
      vm.count("_ui.value = _ui.value.copy(") == 1)

print("== B. Every status surface still refreshes through refresh() ==")
home = read("app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt")
check("B1 KidHomeScreen still refreshes on entry (LaunchedEffect)",
      "LaunchedEffect(Unit) { viewModel.refresh() }" in home)
check("B2 KidHomeScreen still mounts the popup-only chain",
      re.search(r"NativePermissionChain\(\s*loaded = state\.loaded,\s*"
                r"allCritical = state\.allCritical,\s*viewModel = viewModel,\s*"
                r"popupsOnly = true,", home) is not None)

onb = read("app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt")
check("B3 OnboardingScreen card launchers still call homeViewModel.refresh()",
      onb.count(") { homeViewModel.refresh() }") >= 5)
check("B4 OnboardingScreen still mounts the FULL chain (popupsOnly = false)",
      re.search(r"NativePermissionChain\(\s*loaded = state\.loaded,\s*"
                r"allCritical = state\.allCritical,\s*viewModel = homeViewModel,\s*"
                r"popupsOnly = false,", onb) is not None)
check("B5 OnboardingCard still renders OK/Pending from the state",
      'if (status) "OK" else "Pending"' in onb)

sts = read("app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt")
check("B6 KidStatusScreen rows + entry refresh unchanged",
      'if (ok) "OK" else "Pending"' in sts and
      "LaunchedEffect(Unit) { viewModel.refresh() }" in sts)

chain = read("app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt")
check("B7 chain runtime callback still refreshes on every grant",
      re.search(r"\) \{ _ ->\s*viewModel\.refresh\(\)", chain) is not None)
check("B8 chain advancePast still refreshes",
      re.search(r"fun advancePast\(step: NativePermStep\) \{\s*"
                r"armedStepKey = null\s*viewModel\.refresh\(\)", chain) is not None)
check("B9 chain ON_RESUME observer still refreshes on return",
      "awaitingReturn = false\n                    viewModel.refresh()" in chain)

print("== C. Version + docs ==")
gradle = read("app/build.gradle.kts")
check("C1 versionCode 119", "versionCode = 119" in gradle)
check("C2 versionName 1.23.3", 'versionName = "1.23.3"' in gradle)
sp = read("docs/SILENT_PERMISSIONS.md")
check("C3 SILENT_PERMISSIONS documents the v1.23.3 instant flip",
      "v1.23.3 — the OK/Pending rows flip the instant a grant lands" in sp)
lim = read("docs/LIMITATIONS.md")
check("C4 LIMITATIONS documents the v1.23.3 reaction-time fix",
      "Status-row reaction time (v1.23.3)" in lim)

print("== D. Call recorder + manifest — untouched (isolation contract) ==")
svc = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
worker = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecUploadWorker.kt")
manifest = read("app/src/main/AndroidManifest.xml")
check("D1 AMR-WB light codec unchanged", "AMR_WB" in svc)
check("D2 typed microphone FGS unchanged",
      "FOREGROUND_SERVICE_TYPE_MICROPHONE" in svc)
check("D3 upload worker network-constrained", "NetworkType.CONNECTED" in worker)
check("D4 CallRecService still declared", "calls.rec.CallRecService" in manifest)
check("D5 READ_PHONE_STATE still declared",
      "android.permission.READ_PHONE_STATE" in manifest)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.3 CHECKS PASSED")
