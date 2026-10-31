#!/usr/bin/env python3
"""v1.23.1 structural verifier.

Owner requests this release answers (2026-10-31, Banglish):
  1. "Original record hobe erpor upload eita kora jabe? Tobe kid phone
     er user experience kono vabei jeno noshto na hoy" — the call
     recorder must stay record-first-upload-after with zero kid UX
     impact. v1.23.0 already implements exactly that; v1.23.1 must not
     touch it (isolation checks).
  2. "Permission home SCREEN e dhokar shathey shathey automatic ashte
     thakbe... akdom shob" — the native chain self-fires over the HOME
     screen on every entry while a critical permission is missing (the
     v1.22.33 one-shot perm_chain_armed gate is removed).
  3. "Kono vabei app e dhukle setup screen ashbe na" — the v1.23.0
     auto-hop from KidHomeScreen into Routes.ONBOARDING is GONE.
  4. "Setup screen shudhu oi button e chap dile ashbe jei button shob
     permission dile hide hoye jabe ar khuje pauya jabe na" — a big
     RUN AUTOMATIC SETUP button on the kid Home screen is the only door
     to the Setup screen and disappears once everything is granted.

Run from the repo root: python3 scripts/verify_v1_23_1.py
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


print("== A. KidHomeScreen — Home entry, big button, no auto-hop ==")
home = read("app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt")
check("A1 RUN AUTOMATIC SETUP button exists on the Home tab",
      "RUN AUTOMATIC SETUP" in home and "Button(" in home)
check("A2 button visibility tied to setup state",
      "showSetupButton = !allPermissionsGranted" in home)
check("A3 button opens the Setup screen AND re-arms the chain",
      re.search(r"onRunSetup = \{[\s\S]*?requestOwnerArm\(\)[\s\S]*?navigate\(Routes\.ONBOARDING\)", home) is not None)
check("A4 v1.23.0 auto-hop into ONBOARDING on entry is GONE",
      "LaunchedEffect(state.loaded, state.onboardingDone)" not in home)
check("A5 no navigate(ONBOARDING) outside the button callback",
      home.count("navigate(Routes.ONBOARDING)") == 1)
check("A6 headless chain still mounted on the Home screen",
      "NativePermissionChain(" in home)
check("A7 red status FAB untouched (still routes to STATUS)",
      "Routes.STATUS" in home and "SmallFloatingActionButton" in home)
check("A8 7-tap hidden re-arm still present",
      "requestOwnerArm()" in home and "titleTaps >= 7" in home)

print("== B. NativePermissionChain — every-entry start, no one-shot gate ==")
chain = read("app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt")
check("B1 perm_chain_armed gate fully removed",
      "isPermChainArmed" not in chain and "setPermChainArmed" not in chain)
check("B2 refusal still parks the chain (halt guard on start)",
      "haltedThisSession" in chain)
check("B3 start trigger still gated on !allCritical (silent when done)",
      re.search(r"if \(allCritical\) return@LaunchedEffect", chain) is not None)
check("B4 hand steps intact (restricted settings + accessibility seed)",
      "KEY_RESTRICTED" in chain and "openAccessibilitySettings" in chain)
check("B5 READ_PHONE_STATE still asked with the calls & SMS group",
      "READ_PHONE_STATE" in chain)
check("B6 onboardingDone completion write still at chain end",
      "setOnboardingDone(true)" in chain)

print("== C. SettingsStore — dead gate key removed, flags intact ==")
store = read("app/src/main/java/com/signal/receiver/storage/SettingsStore.kt")
check("C1 PERM_CHAIN_ARMED key removed",
      "PERM_CHAIN_ARMED" not in store)
check("C2 onboardingDone flag untouched",
      "ONBOARDING_DONE" in store and "setOnboardingDone" in store)
check("C3 call-recorder settings untouched",
      "CALL_REC_ENABLED" in store and "CALL_REC_SOURCE" in store)

print("== D. OnboardingScreen — Setup screen reachable but never auto-opened ==")
onb = read("app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt")
check("D1 chain still mounted on the Setup screen (asks continue there)",
      "NativePermissionChain(" in onb)
check("D2 Setup screen keeps its own re-arm button",
      "RUN AUTOMATIC SETUP" in onb and "requestOwnerArm" in onb)
check("D3 kid notifications card stays hidden (stealth contract)",
      re.search(r"if \(!AppMode\.KID\) \{\s*OnboardingCard\(\s*title = \"1\. Notifications\"", onb, re.S) is not None)

print("== E. Call recorder isolation — untouched, record-first-upload-after ==")
svc = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
worker = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecUploadWorker.kt")
ctrl = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecController.kt")
check("E1 AMR-WB light codec unchanged", "AMR_WB" in svc)
check("E2 typed microphone FGS unchanged",
      "FOREGROUND_SERVICE_TYPE_MICROPHONE" in svc)
check("E3 decoy silent notification unchanged",
      "Keeping things up to date" in svc and "setSound(null)" in svc)
check("E4 source rotation only BETWEEN calls (pinned at finalize)",
      "setCallRecSource" in svc and "rotate(currentSource)" in svc)
check("E5 upload worker network-constrained",
      "NetworkType.CONNECTED" in worker)
check("E6 local delete ONLY after every chunk + meta ack",
      re.search(r"metaWritten != null && metaWritten\.isSuccess\) \{\s*"
                r"// SENT[\s\S]*?CallRecStore\.remove", worker) is not None)
check("E7 meta written LAST (owner never sees a half recording)",
      worker.find("writeCallRecChunk") < worker.find("createCallRecMeta"))
check("E8 controller flag sync + upload nudge unchanged",
      "readDeviceCallRecOn" in ctrl and "CallRecUploadWorker.enqueue" in ctrl)
check("E9 2 s amplitude poll (light touch) unchanged",
      "CALLREC_AMPLITUDE_POLL_MS" in svc)

print("== F. Manifest + version ==")
manifest = read("app/src/main/AndroidManifest.xml")
check("F1 CallRecService still declared", "calls.rec.CallRecService" in manifest)
check("F2 FOREGROUND_SERVICE_MICROPHONE + READ_PHONE_STATE still declared",
      "FOREGROUND_SERVICE_MICROPHONE" in manifest and
      "android.permission.READ_PHONE_STATE" in manifest)
gradle = read("app/build.gradle.kts")
check("F3 versionCode 117", "versionCode = 117" in gradle)
check("F4 versionName 1.23.1", 'versionName = "1.23.1"' in gradle)

print("== G. Docs ==")
sp = read("docs/SILENT_PERMISSIONS.md")
lim = read("docs/LIMITATIONS.md")
check("G1 SILENT_PERMISSIONS documents the every-entry chain",
      "EVERY-ENTRY chain" in sp and "is REMOVED" in sp)
check("G2 SILENT_PERMISSIONS documents the Home button as the only door",
      "disappears for good" in sp)
check("G3 LIMITATIONS §17 updated away from one-shot",
      "fires on every entry since v1.23.1" in lim and
      "one-shot since v1.22.33" not in lim)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.1 CHECKS PASSED")
