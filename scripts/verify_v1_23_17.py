#!/usr/bin/env python3
"""verify_v1_23_17.py — structural verification of the v1.23.17 realtime
post-mortem release (dead TURN credential fix, worker + app self-healing).

Owner request (2026-11-06): "Realtime thik vabe kaj korse na kno? Realtime
chalu theke shuru kore api app er shob kisu dekho push shoho shob dekho
thik ase naki" — audit the whole realtime chain incl. push. Found: the
Worker's TURN cache served already-dead credentials with a fresh-looking
expiresAt (serve-time + 12h instead of mint + 12h). Fixes: worker serves
the REAL expiry and retires the cache 10 h after the MINT; the app drops
its credential caches whenever a relay-capable session produced ZERO relay
candidates (the dead-credential signature), so the next session re-fetches.
"""
import subprocess
import sys

FAILS = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        FAILS.append(name)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 133", "versionCode = 133" in g)
check('versionName = "1.23.17"', 'versionName = "1.23.17"' in g)
check("changelog comment mentions v1.23.17 post-mortem",
      "v1.23.17: REALTIME POST-MORTEM" in g)

print("== 2. worker fix — real expiry, mint-anchored cache ==")
w = read("cloudflare-backend/src/worker.js")
check("mint timestamp tracked", "let cachedTurnMintedAt = 0;" in w)
check("served expiresAt is MINT-based",
      "expiresAt: mintedAt + TURN_CRED_TTL_SEC * 1000," in w)
check("OLD serve-time expiry GONE",
      "expiresAt: now + TURN_CRED_TTL_SEC * 1000," not in w)
check("cache dies MINT + 10h",
      "cachedTurnExpiresAt = mintedAt + TURN_CACHE_MS;" in w)
check("OLD serve-time cache window GONE",
      "cachedTurnExpiresAt = now + TURN_CACHE_MS;" not in w)
check("mint anchored before the credential fetch",
      w.find("const mintedAt = Date.now();") < w.find("rtc.live.cloudflare.com"))
check("post-mortem comment present in worker",
      "v1.23.17 (realtime post-mortem)" in w)

print("== 3. app fix — TurnCredentials.invalidate ==")
t = read(f"{APP}/realtime/TurnCredentials.kt")
check("invalidate() defined", "fun invalidate(context: Context)" in t)
check("invalidate clears the memory cache", "memoryCache = null" in t)
check("invalidate clears the memory expiry", "memoryCacheExpiresAt = 0L" in t)
check("invalidate deletes the disk cache",
      'File(context.filesDir, CACHE_FILE).delete()' in t)

print("== 4. app fix — kid-side hooks (RealtimeService) ==")
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("attempt-1 dead + relay=0 -> invalidate",
      rs.count("TurnCredentials.invalidate(applicationContext)") == 2)
import re
m1 = re.search(
    r'if \(dead\.ownCandidateCounts\(\)\s*\.contains\("relay=0"\)\s*\) \{\s*\n\s*TurnCredentials\.invalidate\(applicationContext\)',
    rs)
check("attempt-1 hook on THIS phone's relay=0", m1 is not None)
m2 = re.search(
    r'if \(kidCounts\.contains\("relay=0"\)\) \{\s*\n\s*TurnCredentials\.invalidate\(applicationContext\)',
    rs)
check("relay-only-attempt-2 hook on relay=0", m2 is not None)
check("kid-side hooks sit in v1.23.17-commented blocks",
      rs.count("(realtime post-mortem)") >= 2)

print("== 5. app fix — owner-side hook (RealtimeClient) ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("failureDiag checks relayConfigured",
      "val relayConfigured =" in rc)
check("relayConfigured reads dynamic + shared lists",
      "dynamicIceServers.any" in rc and "sharedKidIce.any" in rc)
check("owner hook invalidates on own relay=0",
      re.search(r"if \(relayConfigured && own\.contains\(\"relay=0\"\)\) \{\s*\n\s*TurnCredentials\.invalidate\(context\)",
                rc) is not None)
check("RealtimeService.kt braces balanced", rs.count("{") == rs.count("}"))
check("RealtimeClient.kt braces balanced", rc.count("{") == rc.count("}"))
check("TurnCredentials.kt braces balanced", t.count("{") == t.count("}"))

print("== 6. regression guards (nothing else changed) ==")
sc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("v1.23.15 capture gate untouched",
      "rateSafeTakeScreenshot" in sc and "MIN_SHOT_SPACING_MS = 400L" in sc)
sh = read(f"{APP}/screenshot/ScreenshotHoldService.kt")
check("v1.23.14 escort untouched", "ESCORT_MS = 90_000L" in sh)
check("v1.23.13 watchdog untouched", "private fun armLinkLossDeadline()" in rc)
check("v1.23.16 shrink config untouched",
      "isMinifyEnabled = true" in g and "-dontobfuscate" in
      read("app/proguard-rules.pro"))
check("relay-retry logic untouched (claimRelayRetry)",
      "fun claimRelayRetry(): Boolean = relayRetried.compareAndSet(false, true)" in rs)

print("== 7. changed file set (git) ==")
out = subprocess.run(["git", "status", "--porcelain"],
                     capture_output=True, text=True).stdout.strip()
files = [l.split()[-1] for l in out.splitlines()] if out else []
expected = {
    "README.md",
    "app/build.gradle.kts",
    "cloudflare-backend/src/worker.js",
    f"{APP}/realtime/TurnCredentials.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/realtime/RealtimeClient.kt",
    "scripts/verify_v1_23_17.py",
}
check(f"only intended files changed ({len(files)}): {sorted(files)}",
      set(files) <= expected)

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✔")
