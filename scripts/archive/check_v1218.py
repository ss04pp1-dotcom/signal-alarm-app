#!/usr/bin/env python3
"""v1.21.8 pre-flight checks — screenshot wake stealth fix.

Fix summary (user report: screenshot lights the kid phone's screen at FULL
brightness; old version lit nothing because the wake was ignored):
  1. Layer-1 wake lock SCREEN_BRIGHT -> SCREEN_DIM (where honored, the
     panel now comes up dimmest, not full-bright; framebuffer capture does
     not need the backlight).
  2. wokeIt threading through the capture ladder; after the ONE-SHOT
     capture's final outcome, lockDisplayAfterCapture() sends
     GLOBAL_ACTION_LOCK_SCREEN so the display goes dark ~2-3 s after the
     flash instead of lingering until the system screen timeout.
  3. Live-frame path passes wokeIt=false and ignores it (never locks
     between frames — kid may be using the phone during a live stream).
  4. holdUploadAwake(): partial wake lock (45 s cap) around the post-
     capture upload so it survives the display going dark again.
  5. DimWakeActivity.onAttachedToWindow(): re-assert
     BRIGHTNESS_OVERRIDE_OFF (some ROMs reset window attrs when attached
     over the keyguard).
  6. takeScreenshot-threw catch path now also releases dimWakeActive and
     locks back (previously latched to the 12 s cap).

Checks: brace/paren balance on both edited files + new symbols present +
SCREEN_BRIGHT_WAKE_LOCK fully gone + v1.21.6/1.21.7 survivors intact +
version bump 1.21.8/75.
"""
import sys

REPO = "/home/z/my-project/signal-alarm-app"

def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()

def balance(src, name):
    # strip line comments / strings (rough but effective for these files)
    out = []
    in_str = False
    in_lc = False
    prev = ""
    for ch in src:
        if in_lc:
            if ch == "\n":
                in_lc = False
                out.append(ch)
            continue
        if in_str:
            if ch == '"' and prev != '\\':
                in_str = False
            prev = ch
            continue
        if ch == '"':
            in_str = True
            prev = ch
            continue
        if ch == '/' and prev == '/':
            in_lc = True
            out.pop()  # remove the first '/'
            prev = ch
            continue
        out.append(ch)
        prev = ch
    clean = "".join(out)
    problems = []
    for o, c in (("(", ")"), ("{", "}"), ("[", "]")):
        if clean.count(o) != clean.count(c):
            problems.append(f"{o}{c}: {clean.count(o)} vs {clean.count(c)}")
    if problems:
        print(f"FAIL {name}: unbalanced {problems}")
        return False
    print(f"OK   {name}: braces/parens balanced")
    return True

def symbols(path, must_have, name):
    src = read(path)
    missing = [s for s in must_have if s not in src]
    if missing:
        print(f"FAIL {name}: missing {missing}")
        return False
    print(f"OK   {name}: all {len(must_have)} symbols present")
    return True

def absent(path, must_not_have, name):
    src = read(path)
    present = [s for s in must_not_have if s in src]
    if present:
        print(f"FAIL {name}: should NOT contain {present}")
        return False
    print(f"OK   {name}: none of the forbidden symbols present")
    return True

def count_at_least(path, needle, minimum, name):
    n = read(path).count(needle)
    if n < minimum:
        print(f"FAIL {name}: '{needle}' occurs {n}x, expected >= {minimum}")
        return False
    print(f"OK   {name}: '{needle}' occurs {n}x (>= {minimum})")
    return True

ok = True

ss = f"{REPO}/app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt"
dw = f"{REPO}/app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt"
hist_store = f"{REPO}/app/src/main/java/com/signal/receiver/storage/SignalHistoryStore.kt"
hist_screen = f"{REPO}/app/src/main/java/com/signal/receiver/ui/history/HistoryScreen.kt"
svm = f"{REPO}/app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"
fsr = f"{REPO}/app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt"
gradle = f"{REPO}/app/build.gradle.kts"

ok &= balance(read(ss), "ScreenshotService.kt")
ok &= balance(read(dw), "DimWakeActivity.kt")

# --- v1.21.8 new logic (ScreenshotService) ---
ok &= symbols(ss, [
    "v1.21.8: [wokeIt] remembers whether THIS cycle had to light the",
    "private fun withScreenAwake(wokeIt: Boolean, then: (Boolean) -> Unit)",
    "PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP",
    "private fun wakeWithDimActivity(then: (Boolean) -> Unit)",
    "private fun lockDisplayAfterCapture(wokeIt: Boolean)",
    "AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN",
    "private fun holdUploadAwake(): PowerManager.WakeLock?",
    "PowerManager.PARTIAL_WAKE_LOCK, \"SignalReceiver::ShotUpload\"",
    "UPLOAD_WAKE_CAP_MS = 45_000L",
    "attemptCapture(appContext, signalId, 0, wokeIt = false)",
    "{ attemptCapture(appContext, signalId, attempt + 1, wokeIt) }",
    "withScreenAwake(false) { _ -> doCaptureFrameForLive(",
    "lockDisplayAfterCapture(wokeIt)",
    "runCatching { uploadLock?.release() }",
    "v1.21.8: this path previously left dimWakeActive latched",
], "ScreenshotService v1.21.8 lock-back + dim ladder")

# lockDisplayAfterCapture must be CALLED at every terminal outcome of the
# one-shot ladder: onSuccess, final onFailure, throw-catch = exactly 3
# (the live path at doCaptureFrameForLive deliberately NEVER locks).
ok &= count_at_least(ss, "lockDisplayAfterCapture(wokeIt)", 3,
                     "ScreenshotService lock-back call sites")
# dimWakeActive released in every terminal path of the one-shot ladder
ok &= count_at_least(ss, "dimWakeActive.value = false", 4,
                     "ScreenshotService dimWakeActive releases")

# forbidden: the old full-bright layer-1 lock must be gone
ok &= absent(ss, ["SCREEN_BRIGHT_WAKE_LOCK"], "ScreenshotService no full-bright wake")

# --- v1.21.8 new logic (DimWakeActivity) ---
ok &= symbols(dw, [
    "override fun onAttachedToWindow()",
    "v1.21.8: some ROMs reset window attributes",
    "BRIGHTNESS_OVERRIDE_OFF",
], "DimWakeActivity attach-time brightness re-assert")
ok &= count_at_least(dw, "BRIGHTNESS_OVERRIDE_OFF", 2,
                     "DimWakeActivity override set in onCreate AND onAttachedToWindow")

# --- v1.21.6 / v1.21.7 survivors — must remain untouched ---
ok &= symbols(ss, [
    "dimWakeActive", "DimWakeActivity", "WATCH_SCREENSHOT",
    "DIM_WAKE_SETTLE_MS = 1_800L", "MAX_CAPTURE_ATTEMPTS = 3",
    "updateSignalScreenshot", "screenshot_upload_timeout",
], "ScreenshotService v1.21.6 ladder + upload survivors")
ok &= symbols(dw, ["WATCH_SCREENSHOT", "isUp", "12_000L"], "DimWakeActivity v1.21.6 modes")
ok &= symbols(hist_store, [
    ".sortedByDescending { it.receivedAt }",
    ".distinctBy { it.signalId }",
    "list.removeAll { it.signalId == signal.signalId }",
], "SignalHistoryStore v1.21.7 dedupe survivors")
ok &= symbols(hist_screen, ["val unique = items.distinctBy { it.signalId }"],
              "HistoryScreen v1.21.7 defensive layer")
ok &= symbols(svm, ["Device Guard Service"], "SenderViewModel kid-aware texts")
ok &= symbols(fsr, ["writeLiveChunk", "live_chunk"], "hybrid chunk writes")

# --- version bump ---
ok &= symbols(gradle, ['versionCode = 75', 'versionName = "1.21.8"'], "version bump 1.21.8/75")

print("\nALL OK" if ok else "\nFAILURES PRESENT")
sys.exit(0 if ok else 1)
