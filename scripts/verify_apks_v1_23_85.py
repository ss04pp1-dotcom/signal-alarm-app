#!/usr/bin/env python3
"""v1.23.85 post-release: verify the shipped APKs carry this round's fixes.

Both APKs are fetched from the v1.23.85 GitHub Release (API asset lane) and
their DEX string pools are checked for the round's distinctive markers:

  kid-side HD ladder (the "back camera high resolution ashe na" round):
    - "the guard ladder (memory + slow-link honesty)"  (verbatim-ceiling skip)
    - "guard ladder landed at"                          (the dim ladder win)
    - "A2 re-encode failed after the guard"             (the honest give-up)
    - "capped at " + " px"                              (the 4096 A2 rescue)

  owner-side honesty (the "kintu bole je ashse" half):
    - "could not be uploaded" + "internet was too slow or dropped"

  per-device photo vault (the "device change korle photo delete" round):
    - "[^A-Za-z0-9_-]"  (OwnerMediaStore.sanitizeDeviceId's fold regex)

Run: python3 scripts/verify_apks_v1_23_85.py  (expects the APKs in /tmp)
"""
import re
import subprocess
import sys
import zipfile

APKS = {
    "full": "/tmp/rel_v1_23_85_full.apk",
    "kid": "/tmp/rel_v1_23_85_kid.apk",
}

MARKERS = [
    "the guard ladder (memory + slow-link honesty)",
    "guard ladder landed at",
    "A2 re-encode failed after the guard",
    "capped at ",
    "could not be uploaded",
    "internet was too slow or dropped",
    "[^A-Za-z0-9_-]",
]

# Strings that must NOT be present (none expected this round — placeholder
# for the old same-resolution A2 text that is gone).
GONE = [
    "quality-drop retry at the same resolution",
]


def dex_strings(path):
    """All classes*.dex string-pool bytes concatenated (UTF-8/UTF-16 tolerant)."""
    blob = b""
    with zipfile.ZipFile(path) as z:
        for n in sorted(z.namelist()):
            if n.startswith("classes") and n.endswith(".dex"):
                blob += z.read(n)
    return blob


def main():
    ok = True
    for flavor, path in APKS.items():
        blob = dex_strings(path)
        # DEX string pool is MUTF-8: plain ASCII substrings match directly.
        print(f"--- {flavor} ({path}) ---")
        for m in MARKERS:
            present = m.encode() in blob
            print(f"  {'PASS' if present else 'MISS'}  marker: {m!r}")
            ok &= present
        for g in GONE:
            present = g.encode() in blob
            print(f"  {'PASS' if not present else 'LEAK'} gone:   {g!r}")
            ok &= not present
    print("ALL PASS" if ok else "FAILED")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
