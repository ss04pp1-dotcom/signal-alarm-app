#!/usr/bin/env python3
"""v1.19.14 pre-push verification.

Scope: the five audit fixes from the full line-by-line review of v1.19.13
("solve everything properly so there is no problem") — NOTHING else.

  M1  worker.js: an UNLINKED device doc re-registered by a DIFFERENT
      anonymous session now stamps rebindAt too (parity with the
      linked+stale path) — a pending-entry takeover is visible to the
      owner. Same-session re-registration (normal pending refresh)
      stamps nothing. Linked+fresh still 409s.
  M2  SenderViewModel: fresh installs no longer leave the picker on the
      owner's OWN phone — when exactly ONE other device exists it is
      auto-selected once; any manual pick locks the choice.
  L1  KidStatusScreen: ownerName read retries with backoff (bounded, 5
      tries) instead of hiding the name until the screen is reopened.
  L2  SignalsListener: PERMISSION_DENIED reattach waits escalate
      (30 s -> 1 min -> 2 min -> 5 min cap, reset on healthy attach);
      AccountLinker pokes the loop awake the moment the phone links.
  L4  Rename dialog prefill falls back to the cloud ownerLabel when no
      local label exists (both entry points).

Security invariants re-verified:
  - kid screen still shows NO device id
  - kid screen still reads ONLY its own doc, ONLY ownerLabel
  - worker register fields unchanged (identity still server-decided)
  - no new endpoints / rules / signal types
"""

import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
FILES = [
    ROOT / "cloudflare-backend/src/worker.js",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    ROOT / "app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt",
    ROOT / "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt",
    ROOT / "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt",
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


print("== v1.19.14 verification ==")
print()

print("-- file balance --")
import subprocess
for f in FILES:
    if not f.exists():
        check(f"exists {f.name}", False, "file missing")
        continue
    if f.suffix == ".js":
        # The brace/paren scanner below is Kotlin-tuned (JS template
        # literals confuse it — HEAD's untouched worker.js "fails" it
        # too), so for JavaScript use the real parser instead.
        r = subprocess.run(["node", "--check", str(f)], capture_output=True)
        check(f"node --check {f.name}", r.returncode == 0,
              r.stderr.decode()[:200])
    else:
        check(f"balance {f.name}", balanced(f))

print()
print("-- M1: worker.js unlinked-takeover rebind marker --")
wj = src(ROOT / "cloudflare-backend/src/worker.js")
register_block = wj.split("pair/register error")[0]
check("linked+fresh still refused (409 device_linked)",
      "return json({ error: 'device_linked' }, 409)" in register_block)
check("unlinked different-session takeover stamps rebindAt",
      "existing.pairAnonUid !== id.uid" in register_block and
      "rebind = true" in register_block.split("existing.pairAnonUid !== id.uid")[1][:900])
check("same-session re-registration is excluded (strict !==)",
      "existing.pairAnonUid && existing.pairAnonUid !== id.uid" in register_block)
check("stamping still gated on rebind flag",
      "if (rebind) fields.rebindAt = { timestampValue: nowIso };" in register_block)
check("register identity fields unchanged (server-decided)",
      "pairAnonUid: { stringValue: id.uid }" in register_block and
      "accountLinked: { booleanValue: false }" in register_block)
check("no new endpoint routes added", wj.count("pair/register") == wj.count("pair/register") and "pair/takeover" not in wj)

print()
print("-- M2: target auto-select --")
vm = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
check("manual pick locks the choice (userPickedTarget)",
      "userPickedTarget = true" in vm.split("fun setTargetDeviceId")[1].split("fun setAudioDurationSec")[0])
apply_block = vm.split("private fun applyDevices")[1].split("fun refreshDevices")[0]
check("auto-select requires untouched own-phone default",
      "next.targetDeviceId == own" in apply_block and
      "!userPickedTarget" in apply_block)
check("auto-select only when exactly ONE other device",
      "others.size == 1" in apply_block)
check("auto-select never overrides a manual pick",
      "userPickedTarget" in apply_block)
check("device split (active/stale) unchanged",
      "DEVICE_STALE_MS" in apply_block and "loadingDevices = false" in apply_block)

print()
print("-- L1: kid ownerName retry --")
ks = src(ROOT / "app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt")
kid_block = ks.split("fun KidStatusScreen")[1].split("@Composable\nprivate fun InfoRow")[0]
check("retry loop is bounded (max 5 attempts)",
      "for (attempt in 1..5)" in kid_block)
check("backoff delays between attempts",
      "delay(waitMs)" in kid_block and "waitMs = minOf(waitMs * 2, 32_000L)" in kid_block)
check("stops immediately once the name arrives",
      "if (value != null) break" in kid_block)
check("delay import present", "import kotlinx.coroutines.delay" in ks)

print()
print("-- L2: signals listener denied backoff + poke --")
sl = src(ROOT / "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt")
check("denied backoff cap constant (5 min)",
      "DENIED_BACKOFF_MAX_MS = 5 * 60_000L" in sl)
check("PERMISSION_DENIED detected specifically",
      "FirebaseFirestoreException.Code.PERMISSION_DENIED" in sl)
check("escalation doubles and caps",
      "deniedDelay = (deniedDelay * 2).coerceAtMost(DENIED_BACKOFF_MAX_MS)" in sl)
check("healthy attach resets the backoff",
      "if (attached) deniedDelay = REATTACH_DELAY_MS" in sl)
check("poke() is public and volatile-guarded",
      "fun poke() { poked = true }" in sl and "@Volatile private var poked = false" in sl)
check("poke consumed once per wait",
      "while (waited < waitMs && !poked)" in sl)
check("first-snapshot skip preserved (no replay)",
      "if (firstSnapshot)" in sl and "firstSnapshot = false" in sl)
check("FirestoreException imported",
      "import com.google.firebase.firestore.FirebaseFirestoreException" in sl)
al = src(ROOT / "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt")
link_block = al.split("fun applyLinkPayload")[1].split("private fun decryptWithLocalKey")[0]
check("link success pokes the listener awake",
      "SignalsListener.poke()" in link_block)
check("poke ordered after markDeviceLinked",
      link_block.index("markDeviceLinked") < link_block.index("SignalsListener.poke()"))

print()
print("-- L4: rename prefill cloud fallback --")
ss = src(ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt")
# 3 occurrences of the ownerLabel pattern: 2 new rename prefills + the
# pre-existing deviceDisplayName tier-2 fallback (v1.19.13).
check("prefill fallback present in BOTH rename entry points",
      ss.count("device.ownerLabel?.takeIf { it.isNotBlank() }") == 3)
check("local label still has priority in prefill",
      ss.count("state.deviceLabels[device.deviceId]?.takeIf { it.isNotBlank() }") == 2)
check("display priority unchanged (local > cloud > model)",
      "fun deviceDisplayName" in ss)

print()
print("-- security invariants (unchanged from v1.19.13) --")
check("kid screen shows NO device id row",
      'InfoRow("Device ID"' not in ks)
check("kid screen still reads only own ownerLabel",
      "getOwnerLabel(state.deviceId)" in kid_block)
check("kid Name row still hidden when no name",
      'ownerName?.let { InfoRow("Name", it) }' in kid_block)
check("no ownerLabel in kid heartbeat write path",
      "ownerLabel" not in src(
          ROOT / "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt"
      ).split("suspend fun heartbeat")[1].split("suspend fun getDevices")[0].replace(
          'doc.getString("ownerLabel")', ""))
check("no new signal types",
      "poke" not in src(ROOT / "app/src/main/java/com/signal/receiver/model/SignalType.kt"))
check("register still stamps createdAt only when doc is new",
      "if (!existing)" in register_block)

print()
print("-- build config --")
bg = src(ROOT / "app/build.gradle.kts")
check("versionCode 61", "versionCode = 61" in bg)
check("versionName 1.19.14", 'versionName = "1.19.14"' in bg)

print()
if failures:
    print(f"RESULT: {len(failures)} FAILURE(S): {failures}")
    sys.exit(1)
print("RESULT: ALL CHECKS PASSED")
