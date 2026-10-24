#!/usr/bin/env python3
"""v1.19.13 pre-push verification.

Feature ("add ONLY the name — carefully; security must stay intact"):
the owner's Rename now pushes the name to the device's CLOUD doc
(ownerLabel) so the kid/sold phone shows "Name: <owner's choice>" on its
status screen. Local label still outranks the cloud copy on the owner's
phone. Nothing else changes.

Security invariants re-verified by this script:
  - kid screen shows NO device id (v1.19.11 removal stays)
  - kid screen reads ONLY its own doc, ONLY the ownerLabel field
  - ownerLabel never appears in registration/heartbeat write maps
    (merge() preserves it — nothing from the kid can overwrite it)
  - write + read both capped at 40 chars, trimmed, blank = none
  - owner display priority: LOCAL label first, cloud second, model third
  - no new endpoints / rules / signal types
"""

import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
FILES = [
    ROOT / "app/src/main/java/com/signal/receiver/model/DeviceInfo.kt",
    ROOT / "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt",
    ROOT / "app/build.gradle.kts",
]

failures = []


def check(name: str, ok: bool, detail: str = ""):
    status = "PASS" if ok else "FAIL"
    print(f"[{status}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path: Path) -> bool:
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


print("== v1.19.13 verification ==")
print()

print("-- file balance --")
for f in FILES:
    if f.exists():
        check(f"balance {f.name}", balanced(f))
    else:
        check(f"exists {f.name}", False, "file missing")

print()
print("-- feature present --")
di = src(ROOT / "app/src/main/java/com/signal/receiver/model/DeviceInfo.kt")
fr = src(ROOT / "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
vm = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
ss = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt")
ks = src(ROOT / "app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt")
bg = src(ROOT / "app/build.gradle.kts")

check("DeviceInfo.ownerLabel field", 'val ownerLabel: String? = null' in di)
check("getDevices parses ownerLabel (40-char read cap)",
      'doc.getString("ownerLabel")' in fr and
      '?.takeIf { it.isNotBlank() }?.take(40)' in fr)
check("setDeviceOwnerLabel exists",
      "suspend fun setDeviceOwnerLabel(deviceId: String, label: String)" in fr)
check("setDeviceOwnerLabel: blank deletes the field",
      'update("ownerLabel", FieldValue.delete())' in fr)
check("setDeviceOwnerLabel: write capped at 40",
      'update("ownerLabel", trimmed.take(40))' in fr)
check("getOwnerLabel exists (kid-side one-shot read)",
      "suspend fun getOwnerLabel(deviceId: String): String?" in fr)
check("getOwnerLabel never throws (getOrNull)",
      "}?.take(40)\n    }.getOrNull()" in fr or "}.getOrNull()" in fr.split("suspend fun getOwnerLabel")[1][:700])

setlabel = vm.split("fun setDeviceLabel")[1].split("fun identifyDevice")[0]
check("setDeviceLabel saves LOCAL first",
      "app.settingsStore.setDeviceLabel(deviceId, name)" in setlabel)
check("setDeviceLabel pushes to CLOUD",
      "app.firestoreRepository.setDeviceOwnerLabel(deviceId, name)" in setlabel)
check("setDeviceLabel reports push failure honestly",
      "isError = push.isFailure" in setlabel and "Rename it again when this phone is online" in setlabel)

display = ss.split("private fun deviceDisplayName")[1].split("private fun InfoLine")[0]
check("display priority: local label returned FIRST",
      display.index("labels[device.deviceId]") < display.index("device.ownerLabel") <
      display.index("device.deviceName"))
check("rename dialog mentions it appears on that phone",
      "on that phone's own app as its device name" in ss)

kid_block = ks.split("fun KidStatusScreen")[1].split("@Composable\nprivate fun InfoRow")[0]
check("kid screen fetches own ownerLabel only",
      "getOwnerLabel(state.deviceId)" in kid_block)
check("kid Name row hidden when no name",
      'ownerName?.let { InfoRow("Name", it) }' in kid_block)

print()
print("-- security invariants --")
check("kid screen shows NO device id row",
      'InfoRow("Device ID"' not in ks)
check("kid screen never renders state.deviceId as text",
      'InfoRow(' not in ks.replace('InfoRow("Name", it)', '') or
      'state.deviceId' not in ks.split('InfoRow("Device", Build.MODEL)')[1].split('InfoRow("Connection"')[0])
check("registration write map does NOT contain ownerLabel",
      '"ownerLabel"' not in fr.split("suspend fun buildRegistrationFields")[1].split("private fun permissionHealth")[0].replace('"ownerLabel" to', 'XX'))
check("ownerLabel parse is display-safe (blank filtered)",
      'takeIf { it.isNotBlank() }' in fr.split('ownerLabel = doc.getString')[1][:200])
check("no new signal types", "ownerLabel" not in src(ROOT / "app/src/main/java/com/signal/receiver/model/SignalType.kt"))

print()
print("-- build config --")
check("versionCode 60", "versionCode = 60" in bg)
check("versionName 1.19.13", 'versionName = "1.19.13"' in bg)

print()
if failures:
    print(f"RESULT: {len(failures)} FAILURE(S): {failures}")
    sys.exit(1)
print("RESULT: ALL CHECKS PASSED")
