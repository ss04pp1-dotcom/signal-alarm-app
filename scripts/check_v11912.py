#!/usr/bin/env python3
"""v1.19.12 pre-push verification.

Changes in this release ("which entry is which phone?" closeout):
  1. FirestoreRepository.getDevices() now parses createdAt (0L = unknown).
  2. Constants: DEVICE_NEW_MS (72 h "New" badge window) + IDENTIFY_RING_MS
     (6 s ring before the auto-stop).
  3. SenderViewModel: ownDeviceId in UiState (this phone's id, set in init)
     + identifyDevice() — plain alarm -> 6 s -> stop, two stop attempts.
  4. SenderScreen: "📱 This phone" badge (picker row, Manage row, Info
     dialog), "Added X ago" line (Manage row + Info dialog; 🆕 New badge in
     the picker for <72 h entries), 🔔 Ring button in the Info dialog.
  5. build.gradle.kts versionCode 59 / versionName 1.19.12.

This script checks (a) brace/paren/quote balance on the edited files,
(b) that every new symbol is present exactly where expected, (c) negative
checks (no grace-window code resurrected, no raw-id in the picker).
"""

import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
FILES = [
    ROOT / "app/src/main/java/com/signal/receiver/util/Constants.kt",
    ROOT / "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    ROOT / "app/src/main/java/com/signal/receiver/model/DeviceInfo.kt",
    ROOT / "app/build.gradle.kts",
]

failures = []


def check(name: str, ok: bool, detail: str = ""):
    status = "PASS" if ok else "FAIL"
    print(f"[{status}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path: Path) -> bool:
    """Brace/paren/bracket balance ignoring strings + comments (line-level
    approximation — same approach as the previous check_v11xx scripts)."""
    text = path.read_text(encoding="utf-8")
    depth = {"{": 0, "(": 0, "[": 0}
    pairs = {"}": "{", ")": "(", "]": "["}
    in_block_comment = False
    for line in text.splitlines():
        i = 0
        in_string = None
        while i < len(line):
            c = line[i]
            if in_block_comment:
                if line.startswith("*/", i):
                    in_block_comment = False
                    i += 2
                    continue
                i += 1
                continue
            if in_string:
                if c == "\\":
                    i += 2
                    continue
                if c == in_string:
                    in_string = None
                i += 1
                continue
            if line.startswith("/*", i):
                in_block_comment = True
                i += 2
                continue
            if line.startswith("//", i):
                break
            if c in ('"', "'"):
                in_string = c
                i += 1
                continue
            if c in depth:
                depth[c] += 1
            elif c in pairs:
                depth[pairs[c]] -= 1
                if depth[pairs[c]] < 0:
                    return False
            i += 1
    return all(v == 0 for v in depth.values())


def src(path: Path) -> str:
    return path.read_text(encoding="utf-8")


print("== v1.19.12 verification ==")
print()

print("-- file balance --")
for f in FILES:
    if f.exists():
        check(f"balance {f.name}", balanced(f))
    else:
        check(f"exists {f.name}", False, "file missing")

print()
print("-- new symbols present --")
vm = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
ss = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt")
fr = src(ROOT / "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
cs = src(ROOT / "app/src/main/java/com/signal/receiver/util/Constants.kt")
bg = src(ROOT / "app/build.gradle.kts")

check("Constants.IDENTIFY_RING_MS defined (6_000L)",
      "IDENTIFY_RING_MS = 6_000L" in cs)
check("Constants.DEVICE_NEW_MS defined (72h)",
      "DEVICE_NEW_MS = 72 * 60 * 60 * 1000L" in cs)
check("getDevices parses createdAt with 0L fallback",
      '(doc.get("createdAt") as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L' in fr)

check("UiState.ownDeviceId field", "val ownDeviceId: String = \"\"" in vm)
check("UiState.identifyBusyFor field", "val identifyBusyFor: String? = null" in vm)
check("init sets ownDeviceId from settings", "ownDeviceId = s.deviceId" in vm)
check("identifyDevice() exists", "fun identifyDevice(deviceId: String)" in vm)
check("identify sends SignalType.alarm",
      "fun identifyDevice" in vm and "type = SignalType.alarm" in vm.split("fun identifyDevice")[1].split("fun ackRebind")[0])
check("identify auto-stops after IDENTIFY_RING_MS",
      "kotlinx.coroutines.delay(Constants.IDENTIFY_RING_MS)" in vm)
check("identify stop uses SignalType.stop",
      "type = SignalType.stop" in vm.split("fun identifyDevice")[1].split("fun ackRebind")[0])
check("identify targets the PASSED deviceId (not the picker target)",
      "targetDeviceId = deviceId," in vm.split("fun identifyDevice")[1].split("fun ackRebind")[0])
check("identifyBusyFor cleared at every exit (fail + finish)",
      vm.split("fun identifyDevice")[1].split("fun ackRebind")[0].count("identifyBusyFor = null") >= 2)

check("picker passes ownDeviceId to DeviceOptionLabel",
      "DeviceOptionLabel(device, state.deviceLabels, state.ownDeviceId)" in ss)
check("picker badge text present",
      "📱 This phone — the one in your hand" in ss)
check("picker New badge (🆕 added line)",
      "🆕 New — added ${Extensions.relativeTime(device.createdAt)} ago" in ss)
check("New badge guarded by DEVICE_NEW_MS",
      "Constants.DEVICE_NEW_MS" in ss)
check("Manage row Added line",
      "Added ${Extensions.relativeTime(device.createdAt)} ago" in ss)
check("Info dialog 'Which phone is this?' line",
      "Which phone is this?" in ss)
check("Info dialog Added line",
      '"${Extensions.relativeTime(device.createdAt)} ago"' in ss and "unknown (old entry)" in ss)
check("Info dialog Ring button",
      'viewModel.identifyDevice(device.deviceId)' in ss)
check("Ring button disabled while busy",
      "enabled = state.identifyBusyFor == null" in ss)
check("Ring button busy label", '"Ringing…"' in ss)

print()
print("-- negative checks (must stay gone) --")
check("no grace window constant anywhere",
      "AUTH_GRACE_UNTIL_MS" not in (cs + vm + ss + fr))
check("picker still readOnly (no typed ids)",
      'readOnly = true' in ss and 'value = pickerText' in ss)

print()
print("-- build config --")
check("versionCode 59", "versionCode = 59" in bg)
check("versionName 1.19.12", 'versionName = "1.19.12"' in bg)

print()
if failures:
    print(f"RESULT: {len(failures)} FAILURE(S): {failures}")
    sys.exit(1)
print("RESULT: ALL CHECKS PASSED")
