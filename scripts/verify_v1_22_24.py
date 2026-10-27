#!/usr/bin/env python3
"""
verify_v1_22_24.py — static verifier for v1.22.24 (audit Phase 2:
kid-scoped signals LIST + chunk doc-id pin).

Checks (all must pass):
  A. firestore-rules/firestore.rules (kid-aware-6)
     1. RULES_VERSION line says kid-aware-6
     2. signals list: two kid branches present
        (targetDeviceId == myDid(), did == myDid())
     3. NEGATIVE: the v1.21.0 open list `allow list: if isOwner() || isKid();`
        is GONE from the signals block
     4. chunkForKid(): doc-id pin
        signalId.matches('^' + liveStreamId + '__c[0-9]+$')
     5. chunkForKid(): id-safe alphabet guard on liveStreamId
     6. NEGATIVE: stale "dies on firebaserules 403" deployment-gap prose
        removed (the gap was closed 2026-10-24)
     7. brace balance (comment/string aware)
  B. FirestoreRepository.kt
     8. deleteAllLiveChunks fallback: AppMode.KID gate + did filter +
        blank-did guard
     9. deterministic chunkCount path intact (no query)
    10. brace balance
  C. firestore-rules/tests/rules.test.js
    11. updated delivery-paths test (targetDeviceId filter + unfiltered
        list denial)
    12. did-filter sweep test (succeeds with did filter, fails with
        liveStreamId-only)
    13. chunk doc-id pin test (evil_collision_id / __x0 / metachar)
    14. NEGATIVE: no assertSucceeds on a foreign did filter
    15. brace balance
  D. app/build.gradle.kts
    16. versionCode 103 / versionName 1.22.24
"""

import re
import sys

ROOT = "/home/z/my-project/signal-alarm-app"
failures = []
passes = 0


def check(name, cond):
    global passes
    if cond:
        passes += 1
        print(f"  PASS  {name}")
    else:
        failures.append(name)
        print(f"  FAIL  {name}")


def strip_comments_strings(text):
    """Comment/string-aware reduction so brace counting stays honest."""
    out = []
    i, n = 0, len(text)
    in_line = in_block = in_str = in_chr = False
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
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
        elif in_chr:
            if c == "\\":
                i += 1
            elif c == "'":
                in_chr = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
            elif c == "'":
                in_chr = True
            else:
                out.append(c)
        i += 1
    return "".join(out)


def balanced(text, name):
    t = strip_comments_strings(text)
    check(f"{name}: brace balance", t.count("{") == t.count("}"))
    check(f"{name}: paren balance", t.count("(") == t.count(")"))


# ---------------------------------------------------------------- rules ----
print("A. firestore-rules/firestore.rules")
rules_path = f"{ROOT}/firestore-rules/firestore.rules"
rules = open(rules_path, encoding="utf-8").read()

check("A1 RULES_VERSION kid-aware-6",
      re.search(r"^// RULES_VERSION: kid-aware-6$", rules, re.M) is not None)

check("A2a kid list branch targetDeviceId",
      "(isKid() && resource.data.targetDeviceId == myDid())" in rules)
check("A2b kid list branch did",
      "(isKid() && resource.data.did == myDid())" in rules)

# A3 negative: the OLD open list line must be gone. Match any whitespace
# variant of `allow list: if isOwner() || isKid();`
check("A3 NEGATIVE open kid list removed",
      re.search(r"allow\s+list:\s*if\s+isOwner\(\)\s*\|\|\s*isKid\(\)\s*;", rules) is None)

check("A4 chunk doc-id pin",
      "signalId.matches('^' + request.resource.data.liveStreamId + '__c[0-9]+$')"
      in rules)
check("A5 liveStreamId id-safe alphabet guard",
      "request.resource.data.liveStreamId.matches('^[A-Za-z0-9_-]{1,64}$')"
      in rules)

check("A6 NEGATIVE stale 403 gap prose removed",
      "dies\n// on firebaserules 403" not in rules
      and "dies on firebaserules 403" not in rules.replace("\n// ", ""))

balanced(rules, "A7 rules")

# ------------------------------------------------------- repository -------
print("B. FirestoreRepository.kt")
repo_path = (f"{ROOT}/app/src/main/java/com/signal/receiver/firebase/"
             "FirestoreRepository.kt")
repo = open(repo_path, encoding="utf-8").read()

check("B8a kid gate in sweep fallback", "if (AppMode.KID) {" in repo)
check("B8b did filter in sweep fallback",
      'q = q.whereEqualTo("did", myDid)' in repo)
check("B8c blank-did guard", "if (myDid.isNotBlank()) {" in repo)

# The fallback query block must sit in the else-branch (query path), and
# the deterministic path must still batch-delete by constructed ids.
check("B9a deterministic path intact",
      'document("${streamSignalId}__c$i")' in repo)
check("B9b sweep fallback still filters liveStreamId",
      re.search(
          r"var q = fs\.collection\(Constants\.FS_COLLECTION_SIGNALS\)\s*"
          r"\.whereEqualTo\(Constants\.LIVE_FIELD_STREAM_ID, streamSignalId\)",
          repo) is not None)

balanced(repo, "B10 repo")

# ------------------------------------------------------------ tests -------
print("C. firestore-rules/tests/rules.test.js")
tests_path = f"{ROOT}/firestore-rules/tests/rules.test.js"
tests = open(tests_path, encoding="utf-8").read()

check("C11a delivery-paths test renamed to the filtered form",
      "LIST with the targetDeviceId filter" in tests)
check("C11b unfiltered kid list denied",
      "assertFails(kid.collection('signals').get())" in tests)
check("C11c foreign targetDeviceId filter denied",
      re.search(
          r"assertFails\(\s*kid\.collection\('signals'\)"
          r"\.where\('targetDeviceId', '==', 'dev_other_kid'\)\.get\(\)",
          tests) is not None)

check("C12a did-filter sweep succeeds",
      re.search(
          r"assertSucceeds\(\s*kid\.collection\('signals'\)\s*"
          r"\.where\('liveStreamId', '==', 'sig_parent_kid'\)\s*"
          r"\.where\('did', '==', 'dev_kid1'\)\s*\.get\(\)",
          tests) is not None)
check("C12b liveStreamId-only sweep denied (pre-v1.22.24 app)",
      re.search(
          r"assertFails\(\s*kid\.collection\('signals'\)"
          r"\.where\('liveStreamId', '==', 'sig_parent_kid'\)\.get\(\)",
          tests) is not None)
check("C12c foreign did filter denied",
      re.search(
          r"assertFails\(\s*kid\.collection\('signals'\)"
          r"\.where\('did', '==', 'dev_other_kid'\)\.get\(\)",
          tests) is not None)

check("C13a pin test present",
      "PINNED to the {liveStreamId}__c{seq} doc id" in tests)
check("C13b arbitrary-id create denied",
      "evil_collision_id" in tests)
check("C13c wrong-infix id denied",
      "sig_parent_kid__x0" in tests)
check("C13d metachar liveStreamId denied",
      "sig_parent_ki.'" in tests)
check("C13e valid pattern regression create",
      re.search(
          r"assertSucceeds\(kid\.collection\('signals'\)"
          r"\.doc\('sig_parent_kid__c0'\)\.set\(kidHybrid\(0\)\)\)",
          tests) is not None)

check("C14 NEGATIVE no assertSucceeds on foreign did filter",
      re.search(
          r"assertSucceeds\([^)]*where\('did', '==', 'dev_other_kid'\)",
          tests, re.S) is None)

check("C15a other-kid list denials added",
      re.search(
          r"assertFails\(otherKid\.collection\('signals'\)\.get\(\)\)",
          tests) is not None)
check("C15b other-kid foreign target filter denied",
      re.search(
          r"assertFails\(\s*otherKid\.collection\('signals'\)"
          r"\.where\('targetDeviceId', '==', 'dev_kid1'\)\.get\(\)",
          tests) is not None)

balanced(tests.replace("//", "//"), "C16 tests")  # JS + Kotlin share the stripper

# ----------------------------------------------------------- version ------
print("D. app/build.gradle.kts")
gradle = open(f"{ROOT}/app/build.gradle.kts", encoding="utf-8").read()
check("D16 versionCode 103", "versionCode = 103" in gradle)
check("D16 versionName 1.22.24", 'versionName = "1.22.24"' in gradle)

# ------------------------------------------------------------- report -----
print()
if failures:
    print(f"FAILED: {len(failures)} check(s):")
    for f in failures:
        print(f"  - {f}")
    sys.exit(1)
print(f"ALL {passes} CHECKS PASS")
