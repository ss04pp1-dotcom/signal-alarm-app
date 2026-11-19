#!/usr/bin/env python3
"""v1.23.76 (the reconstruction round) structural verification.

Checks, per fix, that the shipped source really carries the change (and
that nothing adjacent regressed). Run from the repo root:

    python3 scripts/verify_v1_23_76.py
"""
import subprocess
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


fsr = read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
svm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
src = read("app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt")
rep = read("app/src/main/java/com/signal/receiver/ui/sender/SenderReportsController.kt")
fm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderFileManager.kt")
fserv = read("app/src/main/java/com/signal/receiver/files/FileService.kt")
rb = read("app/src/main/java/com/signal/receiver/calls/rec/RecBridge.kt")
w = read("cloudflare-backend/src/worker.js")
sendjs = read("vercel-backend/api/send.js")
healthjs = read("vercel-backend/api/health.js")
wf = read(".github/workflows/deploy-backends.yml")
ml = read("cloudflare-backend/test/media-lane.mjs")

# ------------------------------------------------------- FR-12 (reconstructed)
check("FR-12: updateSignalFileList is bounded (20 s)",
      "boundedSignalWrite(20_000L) {\n            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)\n                .update(\n                    \"fileList\"" in fsr)
check("FR-12: the bridge twin exists",
      "suspend fun updateSignalFileListViaBridge(signalId: String, listJson: String): Result<Unit>" in fsr and
      'mapOf("fileList" to payload, "status" to "delivered")' in fsr)
check("FR-12: the resilient wrapper exists (direct-then-bridge)",
      "suspend fun updateSignalFileListResilient(signalId: String, listJson: String): Result<Unit>" in fsr and
      "updateSignalFileListViaBridge(signalId, listJson)" in fsr)
check("FR-12: FileService browses through the resilient wrapper",
      "updateSignalFileListResilient(signalId, listing.json)" in fserv and
      "updateSignalFileList(signalId, listing.json)" not in fserv)
check("FR-12: RecBridge.mergeStateResilient bounds the direct leg",
      "val direct = withTimeoutOrNull(DIRECT_RPC_BOUND_MS) {\n            app.firestoreRepository.mergeCallRecState(deviceId, pending, muted)\n        }" in rb)
check("FR-12: markSignalDelivered gate is a transaction",
      "fs.runTransaction { txn ->" in fsr and
      "txn.get(docRef).getString(Constants.FS_FIELD_STATUS)?.lowercase()" in fsr and
      'txn.update(\n                            docRef,' in fsr)
check("FR-12: transaction returns a non-null sentinel both ways",
      '""\n                    }\n                }.await()' in fsr and
      "res.isEmpty() -> wrote = true" in fsr)
check("FR-12: the eight clear*Field wipes are bounded (F-3)",
      fsr.count('withTimeout(SIGNAL_RPC_BOUND_MS) {\n            fs.collection(Constants.FS_COLLECTION_SIGNALS).document(signalId)\n                .update(') >= 8)
check("FR-12: setDeviceOwnerLabel bounded",
      "withTimeout(SIGNAL_RPC_BOUND_MS) {\n            if (trimmed.isEmpty())" in fsr)
check("FR-12: deleteDevice bounded",
      "withTimeout(SIGNAL_RPC_BOUND_MS) {\n            fs.collection(Constants.FS_COLLECTION_DEVICES).document(deviceId)\n                .delete()" in fsr)
check("FR-12: pingFirestore bounded",
      "withTimeout(SIGNAL_RPC_BOUND_MS) {\n            if (did.isBlank())" in fsr)
check("FR-12: dead unbounded trio deleted",
      "suspend fun updateSignalImages(" not in fsr and
      "suspend fun updateSignalPhoto(" not in fsr and
      "suspend fun updateSignalScreenshot(signalId: String, screenshotBase64: String) = runCatching" not in fsr)
check("FR-12: the bounded photo write survives its dead twin's deletion",
      "suspend fun updateSignalPhotoBounded(" in fsr and
      "suspend fun updateSignalScreenshotBounded(" in fsr)

# ------------------------------------------------------- UI-02 (reconstructed)
check("UI-02: capture controller has handleTargetSwitch",
      "fun handleTargetSwitch() {" in src and
      "snapshotGate?.cancel()" in src and "screenshotGate?.cancel()" in src and "audioGate?.cancel()" in src)
check("UI-02: reports controller has handleTargetSwitch + stored gates",
      "fun handleTargetSwitch() {" in rep and
      "private var usageGate: Job? = null" in rep and
      "private var callsGate: Job? = null" in rep and
      "private var notifGate: Job? = null" in rep)
check("UI-02: file manager has handleTargetSwitch",
      "fun handleTargetSwitch() {" in fm and
      "filesJob?.cancel()" in fm and "fileDownloadJob?.cancel()" in fm and "filePeekJob?.cancel()" in fm)
check("UI-02: the switch handler wires all four controllers",
      "tracking.handleTargetSwitch(v)" in svm and
      "capture.handleTargetSwitch()" in svm and
      "reports.handleTargetSwitch()" in svm and
      "fileManager.handleTargetSwitch()" in svm)
check("UI-02: the F-10 clear resets the requesting flags",
      "sending = false,\n                    isTakingSnapshot = false," in svm and
      "isRequestingUsage = false," in svm and "isRequestingCalls = false," in svm and
      "isRequestingNotif = false," in svm and "isRecordingAudio = false," in svm and
      "isTakingScreenshot = false," in svm)
check("UI-02: report requests freeze their target across the send window",
      rep.count("val requestTarget = readState().targetDeviceId") == 3 and
      rep.count("if (readState().targetDeviceId != requestTarget)") == 3)
check("UI-02: report observers retire their stored predecessors",
      "usageGate?.cancel() // v1.23.76" in rep and
      "callsGate?.cancel() // v1.23.76" in rep and
      "notifGate?.cancel() // v1.23.76" in rep)
check("UI-02: observeStatus bar writes arbitrated by ownsBar",
      "val ownsBar = observedSignalId == signalId" in svm and
      "if (ownsBar) {\n                    _ui.update { it.copy(\n                        resultText = newText," in svm)
check("UI-02: the 10-min give-up stays silent when superseded",
      "if (observedSignalId != signalId) {\n                    gate.cancel()\n                    return@launch\n                }" in svm)
check("UI-02: report success branches speak only while they own the bar",
      rep.count("val ownsBar = readState().isRequestingUsage") == 2 and
      rep.count("val ownsBar = readState().isRequestingCalls") == 2 and
      rep.count("val ownsBar = readState().isRequestingNotif") == 2)

# ------------------------------------------------------------- backend parity
check("Vercel: missing createdAt pushes ts=0 (Worker parity)",
      "ts: String(docCreatedAtMs(data) || 0)," in sendjs and
      "ts: String(docCreatedAtMs(data) || Date.now())," not in sendjs)
check("Worker: media/put is a conditional R2 write",
      "onlyIf: new Headers({ 'If-None-Match': '*' })," in w)
check("Worker: conditional-refusal disambiguation (409 vs loud 500)",
      "conditional write refused over an ABSENT key" in w and
      "json({ error: 'already_exists' }, 409)" in w)
check("Worker: /api/health answers a class, not OAuth text",
      "return json({ ok: false, error: 'sa_token_mint_failed' }, 500);" in w and
      "error: reason }, 500)" not in w)
check("Vercel: /api/health answers a class, not OAuth text",
      "res.status(500).json({ ok: false, error: 'sa_token_mint_failed' })" in healthjs and
      "initError || 'not initialized'" not in healthjs and
      "initErrorClass || 'not_initialized'" in healthjs)
check("Vercel: health init failure classes exist",
      "initErrorClass = 'sa_config_unparseable'" in healthjs and
      "initErrorClass = 'sa_config_missing'" in healthjs)

# -------------------------------------------------------------------- CI fixes
check("CI: push-ts-lane in the worker unit-test gate",
      "media-lane appcheck-stats push-ts-lane; do" in wf)
check("CI: KV fail-open strips ONLY the kv block (awk, not sed-to-EOF)",
      "/^\\[\\[kv_namespaces\\]\\]$/ { skip = 1; next }" in wf and
      "wrangler.toml > wrangler.toml.stripped" in wf and
      "sed -i '/^\\[\\[kv_namespaces\\]\\]$/,$d' wrangler.toml" not in wf)

# ----------------------------------------------------------------- test mocks
check("tests: media-lane mock honours conditional writes",
      "if ((inm === '*' || etagDont === '*') && objects.has(key))" in ml)
check("tests: the head-put race case exists",
      "race: key appears between head and put -> 409, winner bytes intact" in ml)
check("tests: the refused-over-absent-key case exists",
      "refused-over-absent-key -> honest 500 (never a silent capture loss)" in ml)

# ------------------------------------------------------------- version stamp
gradle = read("app/build.gradle.kts")
check("version: 1.23.76 / versionCode 194",
      'versionCode = 194' in gradle and 'versionName = "1.23.76"' in gradle and
      'versionCode = 193' not in gradle)

# --------------------------------------------------------- balance + syntax
for p in [
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderReportsController.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderFileManager.kt",
    "app/src/main/java/com/signal/receiver/files/FileService.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/RecBridge.kt",
]:
    t = read(p)
    check("balance: braces match in " + Path(p).name,
          t.count("{") == t.count("}"),
          f"{t.count('{')} vs {t.count('}')}")
    check("balance: parens match in " + Path(p).name,
          t.count("(") == t.count(")"),
          f"{t.count('(')} vs {t.count(')')}")

for p in ["cloudflare-backend/src/worker.js", "vercel-backend/api/send.js",
          "vercel-backend/api/health.js", "cloudflare-backend/test/media-lane.mjs"]:
    r = subprocess.run(["node", "--check", str(ROOT / p)], capture_output=True, text=True)
    check("node --check parses " + Path(p).name,
          r.returncode == 0, (r.stderr or "")[:200])

import yaml  # noqa: E402
yaml.safe_load(wf)
check("workflow YAML parses", True)

print()
if FAIL:
    print(f"{len(FAIL)} CHECK(S) FAILED:")
    for f in FAIL:
        print("  - " + f)
    sys.exit(1)
print("ALL v1.23.76 STRUCTURAL CHECKS PASSED")
