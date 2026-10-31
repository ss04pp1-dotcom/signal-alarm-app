#!/usr/bin/env python3
"""v1.23.2 structural verifier.

Owner requests this release answers (2026-11-01, Banglish + screenshot):
  1. "Lal gol dewa button remove kore dew" — the big amber RUN AUTOMATIC
     SETUP button on the kid Home screen is GONE.
  2. "Shobuj gol dewa button i oi rokom kaj korbe" — the red shield FAB
     (bottom-right) inherited its exact job: one press re-arms the chain
     AND opens the Setup screen; it hides once everything is granted.
  3. "Ar ekhon popup na eshe Settings e niye jachhe" — the Home screen
     never navigates into the Settings app: the chain fires POPUPS AND
     SYSTEM DIALOGS ONLY over Home (popupsOnly = true) and parks at the
     first Settings walk; the walks run on the Setup screen. The old
     seed-first step order (accessibility walk before any popup) is the
     root cause this fixes — popups now come first.

Run from the repo root: python3 scripts/verify_v1_23_2.py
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


print("== A. KidHomeScreen — amber button gone, shield does its job ==")
home = read("app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt")
check("A1 RUN AUTOMATIC SETUP button REMOVED from the Home tab",
      'Text(\n                    "RUN AUTOMATIC SETUP"' not in home and
      re.search(r"(?<![A-Za-z])Button\(", home) is None and
      "ButtonDefaults" not in home)
check("A2 button params (showSetupButton/onRunSetup) fully removed",
      "showSetupButton" not in home and "onRunSetup" not in home)
check("A3 amber color import removed (no amber UI left on Home)",
      "import com.signal.receiver.ui.theme.Amber" not in home)
check("A4 shield FAB opens the Setup screen AND re-arms the chain",
      re.search(r"SmallFloatingActionButton\(\s*onClick = \{\s*"
                r"NativeChainSession\.requestOwnerArm\(\)\s*"
                r"navController\?\.navigate\(Routes\.ONBOARDING\)", home) is not None)
check("A5 shield FAB still hides once everything is granted",
      "if (!allPermissionsGranted) {" in home and "SmallFloatingActionButton" in home)
check("A6 shield no longer routes to the old STATUS screen",
      "Routes.STATUS" not in home)
check("A7 exactly ONE navigate(ONBOARDING) on the Home screen (the shield)",
      home.count("navigate(Routes.ONBOARDING)") == 1)
check("A8 headless chain mounted in POPUP-ONLY mode",
      re.search(r"NativePermissionChain\(\s*loaded = state\.loaded,\s*"
                r"allCritical = state\.allCritical,\s*viewModel = viewModel,\s*"
                r"popupsOnly = true,", home) is not None)
check("A9 7-tap hidden re-arm still present",
      "requestOwnerArm()" in home and "titleTaps >= 7" in home)

print("== B. NativePermissionChain — popups first, walks park on Home ==")
chain = read("app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt")
check("B1 popupsOnly parameter exists on the composable",
      re.search(r"fun NativePermissionChain\(\s*loaded: Boolean,\s*"
                r"allCritical: Boolean,\s*viewModel: HomeViewModel,\s*"
                r"popupsOnly: Boolean = false,", chain) is not None)
check("B2 isSettingsWalk field exists on the step model",
      "val isSettingsWalk: Boolean = false," in chain)
check("B3 POPUPS FIRST: every runtime step precedes the first walk",
      chain.rfind("isRuntime = true,") < chain.find("key = KEY_RESTRICTED"))
check("B4 exactly 8 Settings walks marked (restricted, screenshot, fullscreen,"
      " overlay, notification, usage, autostart, dnd)",
      chain.count("isSettingsWalk = true,") == 8)
check("B5 battery + device admin are dialogs, NOT walks (fire on Home)",
      re.search(r'key = "battery",\s*isRuntime = false,\s*check', chain) is not None and
      re.search(r'key = "device_admin",\s*isRuntime = false,\s*check', chain) is not None)
check("B6 engine parks before walks in popup-only mode (never opens Settings)",
      re.search(r"if \(popupsOnly && step\.isSettingsWalk\) \{[\s\S]*?"
                r"started = false[\s\S]*?return@LaunchedEffect", chain) is not None)
check("B7 runtime fallback never walks into Settings from Home",
      "!popupsOnly && step.fallbackOpen != null -> {" in chain)
check("B8 refusal still parks the chain (halt guard intact)",
      "haltedThisSession" in chain)
check("B9 hand steps intact (restricted settings + accessibility seed)",
      "KEY_RESTRICTED" in chain and "openAccessibilitySettings" in chain and
      "manualAdvance = true," in chain)
check("B10 READ_PHONE_STATE still asked with the calls & SMS group",
      "READ_PHONE_STATE" in chain)
check("B11 onboardingDone completion write still at chain end",
      "setOnboardingDone(true)" in chain)

print("== C. OnboardingScreen — Setup screen runs the FULL chain ==")
onb = read("app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt")
check("C1 chain mounted in FULL mode (walks allowed here)",
      re.search(r"NativePermissionChain\(\s*loaded = state\.loaded,\s*"
                r"allCritical = state\.allCritical,\s*viewModel = homeViewModel,\s*"
                r"popupsOnly = false,", onb) is not None)
check("C2 Setup screen keeps its own re-arm button",
      "RUN AUTOMATIC SETUP" in onb and "requestOwnerArm" in onb)
check("C3 kid notifications card stays hidden (stealth contract)",
      re.search(r"if \(!AppMode\.KID\) \{\s*OnboardingCard\(\s*title = \"1\. Notifications\"", onb, re.S) is not None)

print("== D. Call recorder isolation — untouched, record-first-upload-after ==")
svc = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
worker = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecUploadWorker.kt")
ctrl = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecController.kt")
check("D1 AMR-WB light codec unchanged", "AMR_WB" in svc)
check("D2 typed microphone FGS unchanged",
      "FOREGROUND_SERVICE_TYPE_MICROPHONE" in svc)
check("D3 decoy silent notification unchanged",
      "Keeping things up to date" in svc and "setSound(null)" in svc)
check("D4 source rotation only BETWEEN calls (pinned at finalize)",
      "setCallRecSource" in svc and "rotate(currentSource)" in svc)
check("D5 upload worker network-constrained",
      "NetworkType.CONNECTED" in worker)
check("D6 local delete ONLY after every chunk + meta ack",
      re.search(r"metaWritten != null && metaWritten\.isSuccess\) \{\s*"
                r"// SENT[\s\S]*?CallRecStore\.remove", worker) is not None)
check("D7 meta written LAST (owner never sees a half recording)",
      worker.find("writeCallRecChunk") < worker.find("createCallRecMeta"))
check("D8 controller flag sync + upload nudge unchanged",
      "readDeviceCallRecOn" in ctrl and "CallRecUploadWorker.enqueue" in ctrl)
check("D9 2 s amplitude poll (light touch) unchanged",
      "CALLREC_AMPLITUDE_POLL_MS" in svc)

print("== E. Owner card wording + manifest + version ==")
card = read("app/src/main/java/com/signal/receiver/ui/sender/CallRecCard.kt")
check("E1 owner call-rec card points at the shield (not the removed button)",
      "the red shield button once" in card and
      "RUN AUTOMATIC SETUP once" not in card)
manifest = read("app/src/main/AndroidManifest.xml")
check("E2 CallRecService still declared", "calls.rec.CallRecService" in manifest)
check("E3 FOREGROUND_SERVICE_MICROPHONE + READ_PHONE_STATE still declared",
      "FOREGROUND_SERVICE_MICROPHONE" in manifest and
      "android.permission.READ_PHONE_STATE" in manifest)
gradle = read("app/build.gradle.kts")
check("E4 versionCode 118", "versionCode = 118" in gradle)
check("E5 versionName 1.23.2", 'versionName = "1.23.2"' in gradle)

print("== F. Docs ==")
sp = read("docs/SILENT_PERMISSIONS.md")
lim = read("docs/LIMITATIONS.md")
check("F1 SILENT_PERMISSIONS documents the v1.23.2 popups/walks split",
      "v1.23.2 — popups on Home, walks on the Setup screen" in sp and
      re.search(r"POPUPS\s+AND\s+SYSTEM\s+DIALOGS\s+ONLY", sp) is not None)
check("F2 SILENT_PERMISSIONS documents the shield as the only door",
      "red SHIELD FAB" in sp and "the shield inherited its job" in sp)
check("F3 LIMITATIONS §17 updated for v1.23.2",
      "popups-only\nsince v1.23.2" in lim and "red shield\nFAB" in lim)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.2 CHECKS PASSED")
