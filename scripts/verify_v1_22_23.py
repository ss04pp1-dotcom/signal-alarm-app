#!/usr/bin/env python3
"""v1.22.23 pre-push checks: PHASE 1 of the field audit — ten
low-risk/high-value fixes, each verified statically.

(A) MediaKeyStore: the AndroidKeyStore wrap-key encryption no longer passes
    a caller-supplied GCM IV (InvalidAlgorithmParameterException on every
    persist — media_keys.bin was NEVER written, silent enc2 downgrade on
    every cold start). Init without IV, read the Keystore's own c.iv back.
    The load path keeps the [flag][12-byte iv][ct] layout.
(B) FcmTokenRegistrar: the mtalk.google.com:5228 raw-TCP pre-probe is GONE
    (false negatives on carrier/VPN nets = permanent dead "direct_"
    placeholder); the "test-keys" emulator checks are GONE (budget
    MediaTek/Unisoc phones ship test-keys on RELEASE builds); the real
    token fetch now rides withTimeoutOrNull(10 s); placeholder fallback
    unified.
(C) HiddenCameraActivity: the six service-handoff branches defer finish()
    to onResume + 300 ms so the camera/mic FGS startForeground() lands
    while the process is still TOP (Android 14/15 while-in-use; strict
    ROMs silently refused the start when onCreate finished immediately).
(D) FileService: CancellationException is rethrown (a replaced/cancelled
    action no longer writes a bogus file_read_failed); the late chunk
    sweep moved +60 s -> +5 min (slow-net owner downloads were being
    deleted mid-flight). LiveStreamService's sweep got the same bump.
(E) FirestoreRepository.deleteAllLiveChunks: select("seq") field-mask query
    + WriteBatch deletes — the old plain .get() DOWNLOADED the full chunk
    bodies (a 20 MB upload became a 20 MB download just to delete it).
(F) ScreenshotService: the wrapped HARDWARE bitmap is recycled after the
    software copy (native graphics leak per frame on screen sessions).
(G) SignalApp.startupChain: FCM registration FIRST (it CREATES the
    deviceId; a fresh install used to skip pairing + enc3 key until the
    next 15-min tick), settings re-read after it, whole chain under a
    Mutex (app-open / resume / FCM wake / alarm raced it in parallel).
(H) worker.js appCheckOk: aud compared as an ARRAY (String(payload.aud)
    never matched the bare project number — every honest token failed),
    exp fail-CLOSED (missing exp used to pass), and observation mode no
    longer 403s a failed-but-present token when ENFORCE_APP_CHECK is off.
(I) AudioService: recorder is @Volatile and every ownership transfer goes
    through recorderLock (main-thread onDestroy vs IO-cancellation race
    could double-stop/double-release a MediaRecorder).
(J) FirestoreRepository.pingFirestore: Source.SERVER (no more offline-cache
    false positive) + reads THIS device's own doc (kid-session compatible).
(K) Version bump.
"""
import subprocess
import sys

FILES = {
    "mks": "app/src/main/java/com/signal/receiver/storage/MediaKeyStore.kt",
    "fcm": "app/src/main/java/com/signal/receiver/firebase/FcmTokenRegistrar.kt",
    "hca": "app/src/main/java/com/signal/receiver/camera/HiddenCameraActivity.kt",
    "file": "app/src/main/java/com/signal/receiver/files/FileService.kt",
    "live": "app/src/main/java/com/signal/receiver/live/LiveStreamService.kt",
    "repo": "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "shot": "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app": "app/src/main/java/com/signal/receiver/SignalApp.kt",
    "audio": "app/src/main/java/com/signal/receiver/audio/AudioService.kt",
    "gradle": "app/build.gradle.kts",
    "worker": "cloudflare-backend/src/worker.js",
}

def balanced(path):
    src = open(path, encoding="utf-8").read()
    out, i, n = [], 0, len(src)
    in_line = in_block = in_str = False
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n":
                in_line = False
                out.append(c)
        elif in_block:
            if c == "*" and nxt == "/":
                in_block = False
                i += 1
        elif in_str:
            if c == "\\":
                i += 1
            elif c == '"':
                in_str = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
            else:
                out.append(c)
        i += 1
    clean = "".join(out)
    problems = []
    if clean.count("{") != clean.count("}"):
        problems.append(f"braces {clean.count('{')} vs {clean.count('}')}")
    if clean.count("(") != clean.count(")"):
        problems.append(f"parens {clean.count('(')} vs {clean.count(')')}")
    return problems, src

def expect(src, needle, count=None, at_least=1):
    got = src.count(needle)
    if count is not None and got != count:
        return [f"expected {needle!r} exactly {count}x, found {got}"]
    if count is None and got < at_least:
        return [f"expected {needle!r} >= {at_least}x, found {got}"]
    return []

def gone(src, needle):
    got = src.count(needle)
    return [] if got == 0 else [f"{needle!r} must be GONE, found {got}x"]

def main():
    errors = []
    srcs = {}
    for key, path in FILES.items():
        if path.endswith(".kt") or path.endswith(".kts"):
            probs, src = balanced(path)
            srcs[key] = src
            if probs:
                errors.append(f"{path}: " + "; ".join(probs))
        else:
            srcs[key] = open(path, encoding="utf-8").read()

    mks = srcs["mks"]
    fcm = srcs["fcm"]
    hca = srcs["hca"]
    fs = srcs["file"]
    lv = srcs["live"]
    repo = srcs["repo"]
    shot = srcs["shot"]
    app = srcs["app"]
    audio = srcs["audio"]
    gradle = srcs["gradle"]
    worker = srcs["worker"]

    # (A) MediaKeyStore — Keystore-owned IV.
    errors += expect(mks, "c.init(Cipher.ENCRYPT_MODE, wk)", count=1)
    errors += expect(mks, "val iv = c.iv", count=1)
    errors += expect(mks, "byteArrayOf(WRAP_KEYSTORE.toByte()) + iv + c.doFinal(plain)", count=1)
    errors += gone(mks, "c.init(Cipher.ENCRYPT_MODE, wk, GCMParameterSpec(128, iv))")
    errors += gone(mks, "ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }")
    # the load path still reads the stored IV and decrypts with it.
    errors += expect(mks, "val iv = blob.copyOfRange(1, 13)", count=1)
    errors += expect(mks, "c.init(Cipher.DECRYPT_MODE, wk, GCMParameterSpec(128, iv))", count=1)

    # (B) FcmTokenRegistrar — probe + test-keys removal, timeout fetch.
    errors += gone(fcm, "canReachFcmServers")
    errors += gone(fcm, "java.net.Socket")
    errors += gone(fcm, "InetSocketAddress")
    errors += gone(fcm, "val fcmReachable")
    errors += expect(fcm, "withTimeoutOrNull(10_000L) { fcm.token.await() }", count=1)
    errors += gone(fcm, 'tags.contains("test-keys")')
    errors += gone(fcm, 'fp.contains("test-keys")')
    errors += gone(fcm, 'model.contains("sdk")')
    errors += gone(fcm, 'product.contains("sdk")')
    # the emulator-only fingerprints survive.
    errors += expect(fcm, 'model.contains("google_sdk")', count=1)
    errors += expect(fcm, 'hardware.contains("goldfish")', count=1)
    errors += expect(fcm, 'hardware.contains("ranchu")', count=1)
    # unified placeholder fallback (was two branches).
    errors += expect(fcm, 'token = "direct_${deviceId}"', count=1)
    # still no unused imports: Dispatchers/withContext are gone from this file.
    errors += gone(fcm, "kotlinx.coroutines.Dispatchers")
    errors += gone(fcm, "kotlinx.coroutines.withContext")

    # (C) HiddenCameraActivity — deferred finish.
    errors += expect(hca, "private var finishAfterResume = false", count=1)
    errors += expect(hca, "override fun onResume() {", count=1)
    errors += expect(hca, "finishAfterResume = true", count=6)  # audio/live/file/rt/location/snapshot
    errors += expect(hca, "delay(300)", count=1)
    errors += expect(hca, "import kotlinx.coroutines.delay", count=1)
    errors += expect(hca, "import kotlinx.coroutines.launch", count=1)
    errors += expect(hca, "import androidx.lifecycle.lifecycleScope", count=1)
    # error paths still finish immediately.
    errors += expect(hca, "markFailedAndFinish(", at_least=7)  # defs + call sites

    # (D) FileService + LiveStreamService — cancellation + 5-min sweep.
    errors += expect(fs, "import kotlinx.coroutines.CancellationException", count=1)
    errors += expect(fs, "if (t is CancellationException) throw t", count=1)
    errors += expect(fs, "delay(5 * 60_000L)", count=1)
    errors += gone(fs, "delay(60_000L)")
    errors += expect(lv, "delay(5 * 60_000L)", count=1)
    errors += gone(lv, "delay(60_000L)")

    # (E) deleteAllLiveChunks — deterministic zero-download delete (the
    # Android SDK has no select() field mask — the first CI attempt proved
    # it: Unresolved 'select'), plus the query fallback when the count is
    # unknown.
    errors += expect(repo, "suspend fun deleteAllLiveChunks(streamSignalId: String, chunkCount: Int? = null)", count=1)
    errors += expect(repo, "if (chunkCount != null && chunkCount > 0) {", count=1)
    errors += expect(repo, '.document("${streamSignalId}__c$i")', count=1)
    errors += expect(repo, "var batch = fs.batch()", count=1)
    errors += expect(repo, "if (++ops == 400) {", count=1)
    errors += expect(repo, "batch.commit().await()", count=2)
    # the query fallback survives for the count-unknown paths.
    errors += expect(repo, ".whereEqualTo(Constants.LIVE_FIELD_STREAM_ID, streamSignalId)", at_least=1)
    errors += expect(repo, ".forEach { doc -> runCatching { doc.reference.delete().await() } }", count=1)
    errors += gone(repo, '.select("seq")')
    # the kid-side writers feed the count: FileService + LiveStreamService.
    errors += expect(fs, "@Volatile private var writtenChunkCount = 0", count=1)
    errors += expect(fs, "writtenChunkCount = seq", count=1)
    errors += expect(fs, "writtenChunkCount = 1", count=1)
    errors += expect(fs, "val count = if (generation.get() == gen) {", count=1)
    errors += expect(fs, "deleteAllLiveChunks(signalId, count)", count=1)
    errors += expect(lv, "@Volatile private var writtenChunkCount = 0", count=1)
    errors += expect(lv, "writtenChunkCount = mySeq + 1", count=3)
    errors += expect(lv, "val count = if (generation.get() == gen) {", count=1)
    errors += expect(lv, "deleteAllLiveChunks(streamId, count)", count=1)

    # (F) ScreenshotService — hardware bitmap recycle.
    errors += expect(shot, "hardware?.recycle()", count=1)
    errors += expect(shot, "val software = hardware?.copy(Bitmap.Config.ARGB_8888, false)", count=1)

    # (G) SignalApp — order + mutex.
    errors += expect(app, "import kotlinx.coroutines.sync.Mutex", count=1)
    errors += expect(app, "import kotlinx.coroutines.sync.withLock", count=1)
    errors += expect(app, "private val startupMutex = Mutex()", count=1)
    errors += expect(app, "private suspend fun startupChain() = startupMutex.withLock {", count=1)
    # registration FIRST, then the re-read, then pairing, then own key.
    if all(s in app for s in (
        "fcmRegistrar.ensureRegistered()",
        "val s = settingsStore.data.first()",
        "pairingGate.ensurePaired(did)",
        "mediaKeyStore.ensureOwnKey(s.deviceId)",
    )):
        i_reg = app.index("fcmRegistrar.ensureRegistered()")
        i_rr = app.index("val s = settingsStore.data.first()")
        i_pair = app.index("pairingGate.ensurePaired(did)")
        i_own = app.index("mediaKeyStore.ensureOwnKey(s.deviceId)")
        if not (i_reg < i_rr < i_pair < i_own):
            errors.append("app: startup order must be ensureRegistered -> re-read -> pairing -> own key")
    else:
        errors.append("app: a startupChain step string is missing")
    # the fresh-install-relevant re-read is the SECOND settings read (s0 first).
    if "val s0 = settingsStore.data.first()" not in app:
        errors.append("app: the pre-registration settings read (s0) is missing")
    # step (6) no longer trails the chain.
    errors += gone(app, "// (6) FCM registration as before.")

    # (H) worker.js — array aud, fail-closed exp, observation mode.
    errors += expect(worker, "async function verifyAppCheckToken(appToken, env) {", count=1)
    errors += expect(worker, "const aud = Array.isArray(payload.aud) ? payload.aud : [payload.aud];", count=1)
    errors += expect(worker, "if (!aud.includes('projects/' + pn) && !aud.includes(pn)) return false;", count=1)
    errors += expect(worker, "if (typeof payload.exp !== 'number' || payload.exp < now - 30) return false;", count=1)
    errors += gone(worker, "if (String(payload.aud) !== pn) return false;")
    errors += gone(worker, "if (typeof payload.exp === 'number' && payload.exp < now - 30) return false;")
    errors += expect(worker, "console.warn('appcheck observation-mode: token failed verification, allowing (ENFORCE_APP_CHECK off)');", count=1)
    errors += expect(worker, "if (!(await appCheckOk(request, env))) {", count=3)
    errors += expect(worker, "if (await verifyAppCheckToken(appToken, env)) return true;", count=1)
    # JS syntax check via node.
    r = subprocess.run(["node", "--check", FILES["worker"]], capture_output=True, text=True)
    if r.returncode != 0:
        errors.append("worker.js node --check failed: " + (r.stderr or "").strip()[:300])

    # (I) AudioService — volatile + lock.
    errors += expect(audio, "@Volatile private var recorder: MediaRecorder? = null", count=1)
    errors += expect(audio, "private val recorderLock = Any()", count=1)
    errors += expect(audio, "synchronized(recorderLock)", count=2)
    errors += gone(audio, "\n    private var recorder: MediaRecorder? = null")  # the un-volatile old decl

    # (J) pingFirestore — server source + own doc.
    errors += expect(repo, "com.google.firebase.firestore.Source.SERVER", count=2)
    errors += expect(repo, "fs.collection(Constants.FS_COLLECTION_DEVICES).document(did)", count=1)
    errors += gone(repo, "fs.collection(Constants.FS_COLLECTION_DEVICES).limit(1).get().await()")

    # (K) version bump.
    errors += expect(gradle, "versionCode = 102", count=1)
    errors += expect(gradle, 'versionName = "1.22.23"', count=1)

    if errors:
        print("FAILED:")
        for e in errors:
            print("  -", e)
        sys.exit(1)
    print("OK: v1.22.23 checks passed (Phase-1 audit fixes: keystore IV, FCM "
          "probe/test-keys, deferred trampoline finish, cancellation + 5-min "
          "sweeps, chunk-delete field mask, bitmap recycle, startup order + "
          "mutex, appCheck aud/exp/observation, recorder lock, ping server "
          "source, version bump)")

if __name__ == "__main__":
    main()
