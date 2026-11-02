#!/usr/bin/env python3
"""v1.23.5 structural verifier.

Owner request this release answers (2026-11-02, Banglish):
  "ar camera je chhobi tolay prothome font camera dao tarpor hobe
   back camera."
  — the stealth snapshot must take + upload the FRONT photo FIRST,
    the BACK photo second (it was back-first since v1.19.3).

What shipped:
  1. CameraService lens order mirrored: FRONT is the FIRST bind
     (2-attempt ladder — what the first bind always had), BACK is the
     SECOND bind and inherits the 3-attempt / 400-900-1600 ms rebind
     ladder (the rebind is the flakiest moment; the protection moved
     WITH the rebind, so the reliability profile is unchanged).
  2. Upload order mirrored: the front upload starts the moment the
     front photo exists; the BACK upload queues behind it
     (frontUploadJob?.join()) — sequential front-then-back, so the
     kid's face lands in half the time. Total wall time unchanged.
  3. Dim-wake retry pass retries the front lens first; the v1.22.10
     late-upload rescue is mirrored (lateFront — a front photo that
     only arrived via dim-wake still gets uploaded).
  4. Owner display order matches: "Front Camera:" card above "Back
     Camera:"; progressive display logic untouched.
  5. Everything else byte-identical: caps (1600 px / 330 KB / 45 s × 2
     upload attempts / 300 s wake lock), per-lens diagnostics,
     photoSetComplete marker, opsEnter/opsLeave wake accounting,
     screenshot pipeline, Firestore fields + rules.

Run from the repo root: python3 scripts/verify_v1_23_5.py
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


cam = read("app/src/main/java/com/signal/receiver/camera/CameraService.kt")

print("== A. Capture order: FRONT lens first ==")
FRONT_PRIMARY = 'captureLensWithRetries(it, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 2)'
BACK_PRIMARY = 'captureLensWithRetries(it, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 3)'
check("A1 front captured FIRST (primary ladder, first bind)",
      FRONT_PRIMARY in cam)
check("A2 back captured SECOND as the rebind victim (3-attempt ladder)",
      BACK_PRIMARY in cam)
check("A3 front primary ladder runs BEFORE the back primary ladder",
      cam.find(FRONT_PRIMARY) < cam.find(BACK_PRIMARY))
check("A4 old first-bind back ladder (attempts = 2) is gone",
      'captureLensWithRetries(it, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 2)' not in cam)
check("A5 old second-bind front ladder (attempts = 3) is gone",
      'captureLensWithRetries(it, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 3)' not in cam)

print("== B. Upload order: front uploads immediately, back queues behind ==")
i_front_job = cam.find("var frontUploadJob = front?.let")
i_back_capture = cam.find("var back = provider?.let")
front_block = cam[i_front_job:i_back_capture] if 0 <= i_front_job < i_back_capture else ""
check("B1 front upload launch site exists before the back capture",
      0 <= i_front_job < i_back_capture)
check("B2 front upload block uploads frontImageBase64 with NO join (immediate)",
      "uploadPhotoWithRetry(app, signalId, \"frontImageBase64\", photo)" in front_block
      and ".join()" not in front_block)
check("B3 front upload launch keeps synchronous opsEnter() (audit A1)",
      re.search(r"var frontUploadJob = front\?\.let \{ photo ->\s*\n\s*opsEnter\(\)", cam) is not None)
check("B4 back upload queues behind the front upload (sequential front-first)",
      re.search(r"val backUploadJob = back\?\.let \{ photo ->.*?"
                r"frontUploadJob\?\.join\(\)\s*\n\s*"
                r"backUploaded = uploadPhotoWithRetry\(app, signalId, \"backImageBase64\", photo\)",
                cam, re.S) is not None)
check("B5 join counts mirror the old design (front joined 2x, back 1x)",
      cam.count("frontUploadJob?.join()") == 2 and cam.count("backUploadJob?.join()") == 1)
check("B6 back upload launch keeps synchronous opsEnter() (audit A1)",
      re.search(r"val backUploadJob = back\?\.let \{ photo ->\s*\n\s*opsEnter\(\)", cam) is not None)

print("== C. Dim-wake retry layer (order mirrored, depth kept) ==")
DW_FRONT = 'provider, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 2'
DW_BACK = 'provider, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 2'
check("C1 dim-wake pass retries the FRONT lens first",
      DW_FRONT in cam and cam.find(DW_FRONT) < cam.find(DW_BACK))
check("C2 dim-wake back retry still present (attempts = 2)", DW_BACK in cam)
check("C3 dim-wake trigger + 1.5 s display settle unchanged",
      "if ((front == null || back == null) && screenWasOff)" in cam
      and "delay(1500)" in cam)
check("C4 late-upload rescue mirrored to the front lens (v1.22.10 fix)",
      "val lateFront = front" in cam
      and "if (lateFront != null && frontUploadJob == null)" in cam
      and 'uploadPhotoWithRetry(app, signalId, "frontImageBase64", lateFront)' in cam
      and "lateBack" not in cam)
check("C5 late front rescue sits AFTER dim-wake, BEFORE the camera unbind",
      cam.find("DimWakeActivity") < cam.find("val lateFront = front")
      < cam.find("runCatching { provider?.unbindAll() }"))
check("C6 camera still unbound after the lens phase, before the back upload",
      cam.find("runCatching { provider?.unbindAll() }")
      < cam.find("val backUploadJob = back?.let"))

print("== D. Safety nets byte-identical ==")
enter_calls = re.findall(r"^\s*opsEnter\(\)", cam, re.M)
leave_calls = re.findall(r"^\s*opsLeave\(\)", cam, re.M)
check("D1 opsEnter/opsLeave wake accounting balanced (6 launch sites)",
      len(enter_calls) == len(leave_calls) == 6,
      f"enter={len(enter_calls)} leave={len(leave_calls)}")
check("D2 per-lens honest diagnostics all kept",
      all(s in cam for s in (
          '"front_capture_failed"', '"front_upload_failed"',
          '"back_capture_failed"', '"back_upload_failed"',
          '"camera_capture_failed"', '"photo_upload_failed"')))
check("D3 completion marker call unchanged",
      "markPhotoSetComplete(signalId, frontErr, backErr)" in cam)
check("D4 marker job still joins BOTH uploads before reporting",
      "frontUploadJob?.join()\n                    backUploadJob?.join()" in cam)
check("D5 both-failed / both-null failure paths unchanged",
      "if (back == null && front == null)" in cam
      and "Both photo uploads failed" in cam)
caps = ("private const val PROVIDER_TIMEOUT_MS = 15_000L",
        "private const val SHOT_TIMEOUT_MS = 10_000L",
        "private const val MAX_DIM_PX = 1600",
        "private const val MAX_RAW_BYTES = 330_000",
        "val settleDelays = longArrayOf(400L, 900L, 1600L)",
        "attempts.coerceAtMost(settleDelays.size)",
        "withTimeoutOrNull(45_000L)",
        "acquire(300_000L)",
        "setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)",
        "Base64.encodeToString(out, Base64.DEFAULT)")
check("D6 compression / timeout / ladder constants unchanged", all(c in cam for c in caps))
check("D7 upload retry policy unchanged (2 attempts, 1 s apart)",
      re.search(r"var attempt = 0\s*\n\s*while \(attempt < 2\) \{", cam) is not None
      and "if (attempt < 2) delay(1_000)" in cam)
check("D8 brace / paren balance on CameraService.kt",
      cam.count("{") == cam.count("}") and cam.count("(") == cam.count(")"))
check("D9 wake-lock comment names the new order",
      "sequential front-then-back since v1.23.5" in cam)

print("== E. Owner side ==")
scr = read("app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt")
vm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
check("E1 Front Camera card displayed ABOVE the Back Camera card",
      0 < scr.find('Text("Front Camera:")') < scr.find('Text("Back Camera:")'))
check("E2 progressive display trigger untouched (either photo shows the card)",
      "if (state.frontImageBase64 != null || state.backImageBase64 != null)" in scr)
check("E3 both decode paths kept (front + back)",
      "decodedStillBitmap(state.frontImageBase64)" in scr
      and "decodedStillBitmap(state.backImageBase64)" in scr)
check("E4 observer comment reflects the new wire order",
      "front\n        // first since v1.23.5, back seconds later" in vm)
check("E5 owner save paths untouched (saveFront + saveBack)",
      "OwnerMediaStore.saveFront(app, f)" in vm
      and "OwnerMediaStore.saveBack(app, b)" in vm)

print("== F. Version + docs + untouched neighbours ==")
gradle = read("app/build.gradle.kts")
readme = read("README.md")
shot = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("F1 versionCode 121", "versionCode = 121" in gradle)
check("F2 versionName 1.23.5", 'versionName = "1.23.5"' in gradle)
check("F3 README documents v1.23.5",
      "## v1.23.5 — SNAPSHOT ORDER FLIPPED: FRONT PHOTO FIRST" in readme)
check("F4 screenshot pipeline untouched (320 KB / 1280 px)",
      "MAX_RAW_BYTES = 320_000" in shot and "MAX_DIM_PX = 1280" in shot)
check("F5 Firestore photo fields untouched (front/back base64 + wipe)",
      'field == "frontImageBase64" || field == "backImageBase64"' in
      read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt"))

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.5 CHECKS PASSED")
