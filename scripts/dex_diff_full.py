#!/usr/bin/env python3
"""v1.23.18 forensics: FULL-flavor dex descriptor diff.

The v1.23.16 shrink audit class-set-diffed only the KID APKs (v1.23.15 kid
vs v1.23.16 kid). The owner phone runs the FULL flavor — and the owner app
is the one now crashing. This script diffs the FULL flavor's shipped dex
descriptor sets (v1.23.15-full vs v1.23.17-full) and cross-references with
the kid flavor, answering:

  1. Is com/signal/receiver fully intact in the FULL flavor?
  2. Which classes did the FULL build lose that the KID build KEPT
     (flavor-specific reachability loss = owner-crash suspects)?
  3. Are the critical library surfaces intact (org/webrtc, play integrity,
     WorkManager workers, kotlinx.serialization)?
"""
import struct
import sys
import zipfile
from collections import defaultdict

APKS = {
    "full-1.23.15": "/tmp/apks/asset_716309272.apk",
    "full-1.23.17": "/tmp/apks/asset_716598586.apk",
    "kid-1.23.15": "/tmp/apks/asset_716309269.apk",
    "kid-1.23.17": "/tmp/apks/asset_716598585.apk",
}


def dex_descriptors(path):
    """Every class descriptor string in every classes*.dex of the APK."""
    out = set()
    with zipfile.ZipFile(path) as zf:
        names = sorted(
            n for n in zf.namelist()
            if n.startswith("classes") and n.endswith(".dex")
        )
        for name in names:
            data = zf.read(name)
            ssz, soff = struct.unpack_from("<II", data, 56)
            for i in range(ssz):
                (off,) = struct.unpack_from("<I", data, soff + 4 * i)
                p = off
                while data[p] & 0x80:
                    p += 1
                p += 1
                end = data.index(b"\x00", p)
                s = data[p:end]
                if s.startswith(b"L") and s.endswith(b";") and s.count(b"/") >= 1:
                    out.add(s.decode("ascii", "replace"))
    return out


def top_pkg(desc):
    parts = desc[1:-1].split("/")
    return "/".join(parts[:3]) if len(parts) >= 3 else "/".join(parts)


def main():
    sets = {k: dex_descriptors(v) for k, v in APKS.items()}
    for k, v in sets.items():
        print(f"{k}: {len(v):,} descriptors")

    # --- 1. our package intact in FULL? ---
    ours_old = {d for d in sets["full-1.23.15"] if d.startswith("Lcom/signal/receiver/")}
    ours_new = {d for d in sets["full-1.23.17"] if d.startswith("Lcom/signal/receiver/")}
    lost_ours = ours_old - ours_new
    gained_ours = ours_new - ours_old
    print(f"\ncom/signal/receiver: {len(ours_old)} -> {len(ours_new)} "
          f"(removed {len(lost_ours)}, added {len(gained_ours)})")
    for d in sorted(lost_ours)[:40]:
        print(f"  REMOVED-OUR {d}")
    for d in sorted(gained_ours)[:40]:
        print(f"  ADDED-OUR   {d}")

    # --- 2. full lost vs kid kept ---
    full_removed = sets["full-1.23.15"] - sets["full-1.23.17"]
    kid_removed = sets["kid-1.23.15"] - sets["kid-1.23.17"]
    suspect = full_removed - kid_removed  # gone from FULL, alive in KID
    print(f"\nFULL removed {len(full_removed):,} / KID removed {len(kid_removed):,} "
          f"/ removed-in-FULL-but-KEPT-in-KID: {len(suspect):,}")
    groups = defaultdict(list)
    for d in suspect:
        groups[top_pkg(d)].append(d)
    for g in sorted(groups, key=lambda g: -len(groups[g])):
        print(f"  {len(groups[g]):5,}  {g}")

    # --- 3. critical surfaces in the CURRENT full build ---
    critical = {
        "org/webrtc": lambda d: d.startswith("Lorg/webrtc/"),
        "play integrity": lambda d: d.startswith("Lcom/google/android/play/core/integrity/"),
        "workers": lambda d: any(
            w in d for w in ("HeartbeatWorker", "PendingAudioWorker", "CallRecUploadWorker")),
        "serializers": lambda d: d.endswith("$$serializer;") and "signal" in d,
    }
    print("\ncritical surfaces in full-1.23.17:")
    for label, pred in critical.items():
        old = sum(1 for d in sets["full-1.23.15"] if pred(d))
        new = sum(1 for d in sets["full-1.23.17"] if pred(d))
        print(f"  {label:14s} {old} -> {new}  {'OK' if new >= old else '!! LOST'}")

    # --- 4. where did the FULL shrink mass come from ---
    print("\nFULL removals grouped:")
    g2 = defaultdict(int)
    for d in full_removed:
        g2[top_pkg(d)] += 1
    for g in sorted(g2, key=lambda g: -g2[g])[:15]:
        print(f"  {g2[g]:6,}  {g}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
