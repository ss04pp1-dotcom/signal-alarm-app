#!/usr/bin/env python3
"""v1.17.4 pre-flight checker — THE BIG CLAIM-BY-CLAIM AUDIT FIXES.

13 verified-real fixes (out of ~30 claimed; the rest were false,
already fixed, or by-design — see the commit message):

 A  RealtimeClient: relay-retry candidate loss (pc==null window) —
    appliedCandidates cleared on rebuild + candidates never consumed
    while no pc exists
 B  rt_sessions docs: kid deletes its session doc at session end
 C  SenderViewModel: endLiveStreamLocally swept NOTHING (ids cleared
    before toList) + photo failure path gets reason-mapped texts
 D  KidNotificationListener.Buffer: lock + atomic write
 E  FileService: video-frame/album-art/intermediate bitmap recycle +
    misleading wake-lock log text
 F  CameraService + LiveStreamService: sensor rotationDegrees applied
    (photos/frames arrived sideways on 90/270-degree sensors)
 G  PendingAudioWorker: PERMISSION_DENIED is terminal (queue jam)
 H  AlarmService: meaningless ON_AFTER_RELEASE flag dropped
 I  BootReceiver: 8 s goAsync budget (ANR window)
 J  NativePermissionChain: 400 ms MIUI/ColorOS re-check before halt
 K  Backends (send.js / worker.js / functions): dead FCM tokens cleared
 L  ProGuard: org.webrtc + osmdroid + ListenableWorker keeps
 M  docs/LIMITATIONS.md: honest security-model section

Brace/paren balance on every touched Kotlin file + symbol presence +
dead-pattern absence. Exits non-zero on the first miss.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"

CHECKS = [
    # ---------------- A: RealtimeClient candidate window
    ("realtime/RealtimeClient.kt", [
        (r"appliedCandidates\.clear\(\)", "sym",
         "A appliedCandidates cleared on rebuild"),
        (r"if \(p != null && appliedCandidates\.add\(c\)\)", "sym",
         "A candidates consumed only when a pc exists"),
        (r"appliedCandidates\.add\(c\)\) \{\n\s*val p = pc", "abs",
         "A old consume-then-check pattern gone"),
    ]),
    # ---------------- B: rt_sessions cleanup
    ("realtime/RealtimeSignaling.kt", [
        (r"suspend fun deleteSession\(sessionId: String\)", "sym",
         "B deleteSession added"),
        (r"doc\(sessionId\)\.delete\(\)\.await\(\)", "sym",
         "B doc delete implemented"),
    ]),
    ("realtime/RealtimeService.kt", [
        (r"RealtimeSignaling\.deleteSession\(sessionId\)", "sym",
         "B kid deletes session doc at session end"),
    ]),
    # ---------------- C: live sweep + photo texts
    ("ui/sender/SenderViewModel.kt", [
        (r"val sids = liveWakeIds\.toList\(\)\n\s*cancelLiveJobs\(\)", "sym",
         "C ids snapshotted BEFORE cancelLiveJobs"),
        (r"cancelLiveJobs\(\)\n\s*// Sweep any leftover chunk docs of EVERY wake signal of this session\n"
         r"\s*// \(the receiver may still write a few for a moment after STOP —\n"
         r"\s*// chunks are encrypted, so leftovers are inert\)\.\n"
         r"\s*val sids = liveWakeIds\.toList\(\)", "abs",
         "C old dead order gone (cancel -> sweep comment -> sids)"),
        (r"private fun photoFailureText\(reason: String\?\): String", "sym",
         "C photo failure text mapper"),
        (r"\"camera_busy\" ->", "sym", "C camera-busy text"),
        (r"observeSignalStatusWithReason\(signalId\)\n\s*\.collect \{ \(status, reason\) ->", "sym",
         "C photo watcher reads the reason"),
    ]),
    # ---------------- D: notification buffer
    ("notification/KidNotificationListener.kt", [
        (r"private val ioLock = Any\(\)", "sym", "D shared lock"),
        (r"synchronized\(ioLock\)", "sym", "D read+append locked"),
        (r"target\.name \+ \".tmp\"", "sym", "D atomic temp file"),
        (r"tmp\.renameTo\(target\)", "sym", "D atomic rename"),
        (r"private fun readLocked\(context: Context\)", "sym",
         "D locked read helper"),
    ]),
    # ---------------- E: FileService recycle + log
    ("files/FileService.kt", [
        (r"preview = compressBitmapPreview\(frame\)\n\s*frame\.recycle\(\)", "sym",
         "E video frame recycled"),
        (r"preview = compressBitmapPreview\(bmp\)\n\s*bmp\.recycle\(\)", "sym",
         "E album art recycled"),
        (r"if \(scaled !== src\) runCatching \{ scaled\.recycle\(\) \}", "sym",
         "E intermediates recycled"),
        (r"action over \(wake lock already released by the work finally\)", "sym",
         "E honest log text"),
        (r"action over — wake lock released \(warm-hold is FGS-only\)", "abs",
         "E misleading log gone"),
    ]),
    # ---------------- F: rotation
    ("camera/CameraService.kt", [
        (r"val rotation = image\.imageInfo\?\.rotationDegrees \?: 0", "sym",
         "F rotation read before close"),
        (r"compressToBase64\(it, rotation\)", "sym", "F rotation passed"),
        (r"postRotate\(rotationDegrees\.toFloat\(\)\)", "sym",
         "F rotation applied"),
        (r"postRotate", "sym", "F postRotate present"),
    ]),
    ("live/LiveStreamService.kt", [
        (r"val rotation = image\.imageInfo\?\.rotationDegrees \?: 0", "sym",
         "F live frame rotation read"),
        (r"compressFrame\(it, rotation\)", "sym", "F live rotation passed"),
        (r"private fun compressFrame\(jpegBytes: ByteArray, rotationDegrees: Int = 0\)", "sym",
         "F compressFrame signature"),
    ]),
    # ---------------- G: pending audio jam
    ("audio/PendingAudioWorker.kt", [
        (r"FIRESTORE_EXCEPTION", "abs", "G no bogus identifier"),
        (r"PERMISSION_DENIED", "sym", "G permission-denied terminal"),
        (r"val terminal = fe\?\.code", "sym", "G terminal computation"),
    ]),
    # ---------------- H: alarm wake lock flag
    ("alarm/AlarmService.kt", [
        (r"PARTIAL_WAKE_LOCK or", "abs", "H flag OR-combination gone"),
        (r"PowerManager\.PARTIAL_WAKE_LOCK,", "sym", "H plain partial lock"),
    ]),
    # ---------------- I: BootReceiver budget
    ("receiver/BootReceiver.kt", [
        (r"withTimeoutOrNull\(8_000L\)", "sym", "I 8 s goAsync budget"),
        (r"import kotlinx\.coroutines\.withTimeoutOrNull", "sym",
         "I import present"),
    ]),
    # ---------------- J: permission chain recheck
    ("ui/kid/NativePermissionChain.kt", [
        (r"rememberCoroutineScope", "sym", "J chain scope"),
        (r"delay\(400\)", "sym", "J 400 ms grace"),
        (r"The grant just was not visible yet", "sym",
         "J late-success continue branch"),
        (r"import kotlinx\.coroutines\.launch", "sym", "J launch import"),
    ]),
]

BALANCE_FILES = [c[0] for c in CHECKS]


def strip_comments_and_strings(src: str) -> str:
    out = []
    i, n = 0, len(src)
    mode = None
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if mode is None:
            if c == "/" and nxt == "/":
                mode = "line"; i += 2; continue
            if c == "/" and nxt == "*":
                mode = "block"; i += 2; continue
            if c == '"':
                mode = "str"; i += 1; continue
            if c == "'":
                mode = "chr"; i += 1; continue
            out.append(c); i += 1
        elif mode == "line":
            if c == "\n":
                out.append("\n"); mode = None
            i += 1
        elif mode == "block":
            if c == "*" and nxt == "/":
                mode = None; i += 2; continue
            if c == "\n":
                out.append("\n")
            i += 1
        elif mode == "str":
            if c == "\\":
                i += 2; continue
            if c == '"':
                mode = None
            i += 1
        elif mode == "chr":
            if c == "\\":
                i += 2; continue
            if c == "'":
                mode = None
            i += 1
    return "".join(out)


def main() -> int:
    failures = 0
    for rel, checks in CHECKS:
        path = APP / rel
        if not path.exists():
            print(f"MISSING FILE: {path}")
            failures += 1
            continue
        src = path.read_text(encoding="utf-8")
        for pattern, kind, desc in checks:
            found = re.search(pattern, src, re.MULTILINE) is not None
            ok = found if kind == "sym" else not found
            print(f"[{'OK ' if ok else 'FAIL'}] {rel}: {desc}")
            if not ok:
                failures += 1
    for rel in BALANCE_FILES:
        path = APP / rel
        s = strip_comments_and_strings(path.read_text(encoding="utf-8"))
        ok = (s.count("{") == s.count("}") and
              s.count("(") == s.count(")") and
              s.count("[") == s.count("]"))
        print(f"[{'OK ' if ok else 'FAIL'}] {rel}: brace/paren balance")
        if not ok:
            failures += 1

    # Non-Kotlin artifacts
    pg = (ROOT / "app" / "proguard-rules.pro").read_text(encoding="utf-8")
    for needle in ("org.webrtc", "org.osmdroid", "ListenableWorker"):
        ok = needle in pg
        print(f"[{'OK ' if ok else 'FAIL'}] proguard-rules.pro: keep {needle}")
        if not ok:
            failures += 1

    for rel, needles in [
        ("vercel-backend/api/send.js",
         ["registration-token-not-registered", "fcmToken: ''"]),
        ("cloudflare-backend/src/worker.js",
         ["UNREGISTERED", "fcmToken: { stringValue: '' }"]),
        ("functions/src/index.js",
         ["messaging/registration-token-not-registered", 'fcmToken: ""']),
        ("docs/LIMITATIONS.md",
         ["Security model", "App Check", "Auto-start"]),
    ]:
        src = (ROOT / rel).read_text(encoding="utf-8")
        for needle in needles:
            ok = needle in src
            print(f"[{'OK ' if ok else 'FAIL'}] {rel}: contains {needle!r}")
            if not ok:
                failures += 1

    # JS syntax sanity (node --check where available)
    import subprocess
    for rel in ("vercel-backend/api/send.js", "cloudflare-backend/src/worker.js",
                "functions/src/index.js"):
        r = subprocess.run(["node", "--check", str(ROOT / rel)],
                           capture_output=True, text=True)
        ok = r.returncode == 0
        print(f"[{'OK ' if ok else 'FAIL'}] node --check {rel}"
              + ("" if ok else f"\n  {r.stderr[:400]}"))
        if not ok:
            failures += 1

    print()
    if failures:
        print(f"FAILED: {failures} check(s)")
        return 1
    print("ALL CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
