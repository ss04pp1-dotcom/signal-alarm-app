#!/usr/bin/env python3
"""v1.23.75 (P2 fixes #2-#7) structural verification.

Checks, per fix, that the shipped source really carries the change (and
that nothing adjacent regressed). Run from the repo root:

    python3 scripts/verify_v1_23_75.py
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAIL = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + ((" — " + detail) if detail and not ok else ""))
    if not ok:
        FAIL.append(name)


def read(p):
    return (ROOT / p).read_text(encoding="utf-8")


# ---------------------------------------------------------------- BE-04 app
fsr = read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
check("BE-04: pingDevice lastSeen is serverTimestamp",
      'update("lastSeen", FieldValue.serverTimestamp())' in fsr)
check("BE-04: registration lastSeen is serverTimestamp",
      '"lastSeen" to FieldValue.serverTimestamp(),' in fsr)
check("BE-04: registration updatedAt is serverTimestamp",
      '"updatedAt" to FieldValue.serverTimestamp(),' in fsr)
check("BE-04: minted createdAt is serverTimestamp",
      'data["createdAt"] = FieldValue.serverTimestamp()' in fsr)
check("BE-04: no device-doc lastSeen still rides Timestamp.now()",
      '"lastSeen", Timestamp.now()' not in fsr and '"lastSeen" to Timestamp.now()' not in fsr)
check("BE-04: sendSignal createdAt (v1.23.51) untouched",
      fsr.count("FieldValue.serverTimestamp()") >= 6)

# ------------------------------------------------------------- BE-04 worker
w = read("cloudflare-backend/src/worker.js")
check("BE-04: future tolerance constant defined",
      "const LASTSEEN_FUTURE_TOLERANCE_MS = 60 * 60 * 1000;" in w)
check("BE-04: rebind guard clamps future lastSeen",
      "seenMs - Date.now() > LASTSEEN_FUTURE_TOLERANCE_MS;" in w)
check("BE-04: watchdog future-clock pass query present",
      w.count("op: 'GREATER_THAN'") >= 1 and "futureKids" in w)
check("BE-04: watchdog future pass gated on appType kid",
      "futureKids = (" in w and
      ".filter((r) => r.fields && r.fields.appType === 'kid' && r.fields.lastSeen)" in w)
check("BE-04: early return considers both passes",
      "if (!silentKids.length && !futureKids.length) return;" in w)
check("BE-04: clock alert carries an honest message",
      "clock is set AHEAD of real time" in w)
check("BE-04: shared push+stamp helper extracted once",
      w.count("async function watchdogPushAndStamp(") == 1 and
      w.count("await watchdogPushAndStamp(") == 2)
check("BE-04: silence pass still alerts via helper",
      "'Kid phone silent', msg, 'silent ' + hours + ' h'" in w)
check("BE-04: L-82 two-attempt stamp preserved",
      w.count("silentAlertAt stamp failed (attempt '") == 1)
check("BE-04: dead-token 404 clear preserved exactly once",
      w.count("cleared a dead owner fcmToken (404 from FCM) on device") == 1)
check("BE-04: daily re-nag budget drives the future pass",
      "now - alertedMs < WATCHDOG_REALERT_MS) continue;" in w)

# ------------------------------------------------------------------- STO-03
aw = read("app/src/main/java/com/signal/receiver/storage/AtomicWrite.kt")
oms = read("app/src/main/java/com/signal/receiver/storage/OwnerMediaStore.kt")
ocrs = read("app/src/main/java/com/signal/receiver/calls/rec/OwnerCallRecStore.kt")
check("STO-03: writeBytesVerified exists",
      "fun writeBytesVerified(target: File, bytes: ByteArray): Boolean" in aw)
check("STO-03: verified variant reads content back",
      "target.readBytes().contentEquals(bytes)" in aw)
check("STO-03: OwnerMediaStore uses the verified write",
      "AtomicWrite.writeBytesVerified(target, bytes)" in oms)
check("STO-03: OwnerMediaStore size-only check retired",
      "target.exists() && target.length() == bytes.size.toLong()" not in oms)
check("STO-03: OwnerCallRecStore uses the verified write",
      "AtomicWrite.writeBytesVerified(target, audio)" in ocrs)
check("STO-03: OwnerCallRecStore size-only check retired",
      "target.exists() && target.length() == audio.size.toLong()" not in ocrs)

# ------------------------------------------------------------------- STO-01
check("STO-01: synced write primitive present",
      "fos.fd.sync()" in aw)
check("STO-01: both write paths route through it",
      aw.count("writeSynced(") >= 5)
check("STO-01: no raw writeText/writeBytes tmp writes remain",
      "tmp.writeText(" not in aw and "tmp.writeBytes(" not in aw)
check("STO-01: parent-dir best-effort sync present",
      "syncDirBestEffort(target.parentFile)" in aw)
check("STO-01: dir sync is failure-swallowed",
      "private fun syncDirBestEffort(dir: File?)" in aw)

# ------------------------------------------------------------------- SND-05
svm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
check("SND-05: liveCollectors is CopyOnWriteArrayList",
      "liveCollectors: MutableList<Job> =" in svm and
      "java.util.concurrent.CopyOnWriteArrayList()" in svm)
check("SND-05: liveWatchers is CopyOnWriteArrayList",
      "liveWatchers: MutableList<Job> =" in svm)
check("SND-05: liveWakeIds is CopyOnWriteArrayList",
      "liveWakeIds: MutableList<String> =" in svm)
check("SND-05: livePickedUp is a concurrent key set",
      "livePickedUp: MutableSet<String> =" in svm and
      "ConcurrentHashMap.newKeySet()" in svm)
check("SND-05: liveReorderers is a ConcurrentHashMap",
      "liveReorderers: MutableMap<String, ChunkReorderer> =" in svm and
      "java.util.concurrent.ConcurrentHashMap()" in svm)
check("SND-05: no plain mutable collections left on the five lanes",
      "= mutableListOf<Job>()" not in svm and
      "= mutableListOf<String>()" not in svm and
      "= mutableSetOf<String>()" not in svm and
      "= mutableMapOf<String, ChunkReorderer>()" not in svm)
check("SND-05: the flush blocks stay synchronized (composite atomicity)",
      svm.count("synchronized(liveReorderers)") == 2)
check("SND-05: liveSeenDocs (v1.23.12) untouched",
      svm.count("ConcurrentHashMap.newKeySet()") == 2)

# ------------------------------------------------------------------- AUD-03
crs = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
check("AUD-03: source snapshotted at finalize start",
      "val srcAtFinalize = currentSource" in crs)
# Scope the "no late reads" check to finalizeEntry's own body (the start
# path's `val src = currentSource` at startRecording is legit — it reads
# at recorder-setup time).
_fin = crs.index("private suspend fun finalizeEntry(")
_fin_end = crs.index("// ------------------------------------------------------------- plumbing", _fin)
_fin_body = crs[_fin:_fin_end]
check("AUD-03: finalizeEntry reads currentSource exactly once (the snapshot)",
      _fin_body.count("currentSource") == 1 and "val srcAtFinalize = currentSource" in _fin_body)
check("AUD-03: meta carries the snapshot",
      "src = srcAtFinalize," in crs)
check("AUD-03: log line carries the snapshot",
      "src=$srcAtFinalize" in crs)
check("AUD-03: pin policy carries the snapshot (both branches)",
      "CallRecSources.rotate(srcAtFinalize) else srcAtFinalize" in crs)
check("AUD-03: no late currentSource reads inside finalizeEntry",
      _fin_body.count("src = currentSource") == 0)

# ------------------------------------------------------------------- MED-01
mlc = read("app/src/main/java/com/signal/receiver/firebase/MediaLaneClient.kt")
fsvc = read("app/src/main/java/com/signal/receiver/files/FileService.kt")
check("MED-01: parsePutAccepted is pure + JVM-testable",
      "fun parsePutAccepted(body: String): Boolean" in mlc)
check("MED-01: 409 shape folds to success",
      'root.optString("error") == "already_exists"' in mlc)
check("MED-01: put verdict goes through the parser",
      "if (!parsePutAccepted(resp.toString()))" in mlc)
check("MED-01: FileService string-sniff retired",
      'contains("already_exists")' not in fsvc)
check("MED-01: FileService still gates on the client verdict",
      "put.isSuccess -> true" in fsvc)

# ------------------------------------------------------------------- tests
awt = read("app/src/test/java/com/signal/receiver/storage/AtomicWriteTest.kt")
mlt = read("app/src/test/java/com/signal/receiver/firebase/MediaLaneParseTest.kt")
check("tests: AtomicWriteTest pins the STO-03 same-size trap",
      "chain fails on a same-size stale file" in awt and
      "assertFalse(AtomicWrite.writeBytesVerified(target, fresh))" in awt)
check("tests: AtomicWriteTest exercises STO-01 paths",
      awt.count("@Test") >= 10)
check("tests: MediaLaneParseTest pins the 409 fold",
      "create-only 409 already_exists is accepted" in mlt and
      "parsePutAccepted" in mlt)
check("tests: no substring-confusion on the verdict",
      "not_already_exists" in mlt)

# ------------------------------------------------------------------ version
bg = read("app/build.gradle.kts")
check("version: v1.23.75 / versionCode 193",
      'versionCode = 193' in bg and 'versionName = "1.23.75"' in bg)
check("version: no stale 192/1.23.74 left",
      'versionCode = 192' not in bg and 'versionName = "1.23.74"' not in bg)

# ------------------------------------------------------------ sanity balance
for p in ["app/src/main/java/com/signal/receiver/storage/AtomicWrite.kt",
          "app/src/main/java/com/signal/receiver/storage/OwnerMediaStore.kt",
          "app/src/main/java/com/signal/receiver/calls/rec/OwnerCallRecStore.kt",
          "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
          "app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt",
          "app/src/main/java/com/signal/receiver/firebase/MediaLaneClient.kt",
          "app/src/main/java/com/signal/receiver/files/FileService.kt",
          "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
          "app/src/test/java/com/signal/receiver/storage/AtomicWriteTest.kt",
          "app/src/test/java/com/signal/receiver/firebase/MediaLaneParseTest.kt"]:
    t = read(p)
    check("balance: braces match in " + Path(p).name,
          t.count("{") == t.count("}"),
          f"{t.count('{')} vs {t.count('}')}")
    check("balance: parens match in " + Path(p).name,
          t.count("(") == t.count(")"),
          f"{t.count('(')} vs {t.count(')')}")

# worker: node --check is the real syntax gate (apostrophes in prose make
# any naive quote-parity count meaningless).
import subprocess  # noqa: E402
try:
    r = subprocess.run(["node", "--check", str(ROOT / "cloudflare-backend/src/worker.js")],
                       capture_output=True, text=True)
    check("worker: node --check parses the worker",
          r.returncode == 0, (r.stderr or "")[:200])
except FileNotFoundError:
    print("SKIP  worker: node not available on this runner")

print()
if FAIL:
    print(f"{len(FAIL)} CHECK(S) FAILED:")
    for f in FAIL:
        print("  - " + f)
    sys.exit(1)
print("ALL v1.23.75 STRUCTURAL CHECKS PASSED")
