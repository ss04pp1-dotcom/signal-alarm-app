#!/usr/bin/env python3
"""v1.23.16 APK delivery proof — the shrink-only build is really inside the
shipped artifacts (kid + full) AND the shrinker took the fat it was supposed
to while every critical class survived.

Names survive the shrinker by contract (-dontobfuscate), so string-pool
markers remain meaningful; the descriptor counters parse every dex
string pool the same way the pre-release measurement did.
"""
import io
import json
import struct
import subprocess
import sys
import urllib.request
import zipfile

TOKEN = subprocess.run(
    ["git", "remote", "get-url", "origin"],
    capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app",
).stdout.strip()
TOKEN = TOKEN.split("https://")[1].split("@")[0]


def fetch(url, octet=False):
    headers = {"Authorization": f"token {TOKEN}"}
    if octet:
        headers["Accept"] = "application/octet-stream"
    req = urllib.request.Request(url, headers=headers)
    return urllib.request.urlopen(req).read()


def count_descriptors(dex_names, zf):
    """Parse every dex string pool; return (total, icons, ours)."""
    total = icons = ours = 0
    for name in dex_names:
        data = zf.read(name)
        string_ids_size, string_ids_off = struct.unpack_from("<II", data, 56)
        for i in range(string_ids_size):
            (off,) = struct.unpack_from("<I", data, string_ids_off + 4 * i)
            p = off
            while data[p] & 0x80:
                p += 1
            p += 1
            end = data.index(b"\x00", p)
            s = data[p:end]
            if s.startswith(b"L") and s.endswith(b";") and s.count(b"/") >= 2:
                total += 1
                if s.startswith(b"Landroidx/compose/material/icons/"):
                    icons += 1
                elif s.startswith(b"Lcom/signal/receiver/"):
                    ours += 1
    return total, icons, ours


def v2_block_present(apk_bytes):
    """Light check: an APK Signing Block v2 (id 0x7109871a) exists before
    the CD (full verification is CI's apksigner job). Layout: the block
    ends with size + the magic, so the ID-value records sit BEFORE the
    magic string — the window must look BACKWARD from it."""
    i = apk_bytes.rfind(b"APK Sig Block 42")
    if i < 0:
        return False
    window = apk_bytes[max(0, i - 2_000_000):i]
    return struct.pack("<I", 0x7109871A) in window


rel = json.loads(fetch(
    "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app"
    "/releases/tags/v1.23.16"))

# --- markers that MUST survive the shrinker -------------------------------
OUR_CLASSES = [
    # realtime pipeline (R8-sensitive: WebRTC JNI + engine graph)
    "com/signal/receiver/realtime/RealtimeEngine",
    "com/signal/receiver/realtime/RealtimeService",
    "com/signal/receiver/realtime/RealtimeClient",
    "com/signal/receiver/realtime/RealtimeSignaling",
    # capture paths
    "com/signal/receiver/screenshot/ScreenshotService",
    "com/signal/receiver/screenshot/ScreenshotHoldService",
    "com/signal/receiver/camera/CameraService",
    "com/signal/receiver/camera/HiddenCameraActivity",
    "com/signal/receiver/live/LiveStreamService",
    # other feature services
    "com/signal/receiver/alarm/AlarmService",
    "com/signal/receiver/audio/AudioService",
    "com/signal/receiver/location/LocationService",
    "com/signal/receiver/files/FileService",
    "com/signal/receiver/calls/rec/CallRecService",
    "com/signal/receiver/usage/UsageReporter",
    "com/signal/receiver/notification/KidNotificationListener",
    # reflective instantiation (WorkManager class-name strings)
    "com/signal/receiver/firebase/HeartbeatWorker",
    "com/signal/receiver/audio/PendingAudioWorker",
    "com/signal/receiver/calls/rec/CallRecUploadWorker",
    # serialization (kotlinx.serializer reflective lookup; enums serialize
    # via their Companion, classes via $$serializer — verified against the
    # v1.23.15 unminified dex, which never had SignalType$$serializer)
    "com/signal/receiver/model/Signal$$serializer",
    "com/signal/receiver/model/SignalType$Companion",
    # firebase + decoy
    "com/signal/receiver/firebase/FirestoreRepository",
    "com/signal/receiver/firebase/FcmService",
    "com/signal/receiver/ui/kid/islamic/screens/QuranScreens",
]
LIB_CLASSES = [
    "org/webrtc/PeerConnectionFactory",           # blanket keep (JNI)
    "org/webrtc/PeerConnection",
    "org/webrtc/SurfaceTextureHelper",
    "org/webrtc/DataChannel",
    "org/osmdroid/views/MapView",                 # blanket keep
    "com/google/firebase/firestore/FirebaseFirestore",
    "com/google/firebase/crashlytics/FirebaseCrashlytics",
    "com/google/firebase/appcheck/playintegrity/PlayIntegrityAppCheckProviderFactory",
    "androidx/work/impl/WorkManagerImpl",
    "androidx/camera/lifecycle/ProcessCameraProvider",
    "androidx/compose/runtime/Composer",
    "kotlinx/serialization/KSerializer",
    "com/google/common/util/concurrent/ListenableFuture",
]
REGRESSION = [
    b"rateSafeTakeScreenshot",       # v1.23.15 capture gate
    b"armLinkLossDeadline",          # v1.23.13 link-loss watchdog
    b"MIN_SHOT_SPACING_MS",          # v1.23.15 spacing constant
    b"RT_SCREEN_KICK_MIN_GAP_MS",    # v1.23.15 kick floor constant
]

ok = True
for asset in rel["assets"]:
    print(f"\n{asset['name']} — {round(asset['size'] / 1048576, 2)} MB")
    raw = fetch(asset["url"], octet=True)
    zf = zipfile.ZipFile(io.BytesIO(raw))
    dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
    dex = b"".join(zf.read(n) for n in dex_names)
    manifest = zf.read("AndroidManifest.xml")

    # 1. size proof: the shrink actually happened
    res = asset["size"] < 31 * 1048576
    print(f"  [{'PASS' if res else 'FAIL'}] APK < 31 MB "
          f"(v1.23.15 was 33.99 MB)")
    ok &= res
    dex_comp = sum(i.compress_size for i in zf.infolist()
                   if i.filename.endswith(".dex"))
    res = dex_comp < 12 * 1048576
    print(f"  [{'PASS' if res else 'FAIL'}] DEX compressed < 12 MB "
          f"(was 16.58 MB; now {dex_comp / 1048576:.2f} MB)")
    ok &= res

    # 2. shrink proof: the icon mountain + dead library code really left
    total, icons, ours = count_descriptors(dex_names, zf)
    res = total < 35000
    print(f"  [{'PASS' if res else 'FAIL'}] total descriptors < 35,000 "
          f"(was 47,095; now {total})")
    ok &= res
    res = icons < 4000
    print(f"  [{'PASS' if res else 'FAIL'}] icons-extended classes < 4,000 "
          f"(was ~11,503; now {icons})")
    ok &= res
    res = ours >= 1700
    print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 1,700 "
          f"(v1.23.15 had 1,818; now {ours})")
    ok &= res

    # 3. survival proof: every critical class is still in the dex
    for m in OUR_CLASSES:
        res = m.encode() in dex
        print(f"  [{'PASS' if res else 'FAIL'}] our class: {m}")
        ok &= res
    for m in LIB_CLASSES:
        res = m.encode() in dex
        print(f"  [{'PASS' if res else 'FAIL'}] library class: {m}")
        ok &= res
    for m in REGRESSION:
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] regression marker: {m.decode()}")
        ok &= res

    # 4. manifest version + integrity + signature block
    res = ("1.23.16".encode("utf-8") in manifest
           or "1.23.16".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.16")
    ok &= res
    res = not ("1.23.15".encode("utf-8") in manifest
               or "1.23.15".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.15")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res
    res = v2_block_present(raw)
    print(f"  [{'PASS' if res else 'FAIL'}] v2 signing block present")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
