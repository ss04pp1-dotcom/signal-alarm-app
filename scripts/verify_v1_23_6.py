#!/usr/bin/env python3
"""v1.23.6 structural verifier — REALTIME SESSION AUTOPSY.

Owner report this release answers (2026-11-02, Banglish):
  "Network chalu photo screenshot ashlo kintu realtime kaj kno korse
   na...ektu bisletion koro to kono bug ase naki."
  — the red "The other phone ended the session." carried NO cause:
    every kid-side teardown wrote a bare status "stop", so the reason
    (ROM kill, 10-min cap, replacement, camera failure...) died with
    the deleted session doc.

What shipped:
  1. RealtimeSignaling: RtSession.stopReason + endSession() — status +
     stopReason in ONE Firestore write (same observer snapshot); null
     reason degrades to the old bare-status write.
  2. RealtimeService: runSession catches the CancellationException
     BEFORE its teardown finally and turns the scope-cancel reason into
     the terminal stopReason via friendlyEndReason(). onDestroy /
     replacement / remote-stop cancels now carry reasons. All existing
     end paths keep their current behavior (failed writes, deletes).
  3. RealtimeClient (owner): the "stop" branch shows the reason (or an
     honest no-reason fallback for old kids) + failureDiag(); the
     "failed" branch is untouched.
  4. SenderViewModel: an RT session ended by the other side leaves its
     reason in resultText instead of silently vanishing; the owner's
     own STOP (no phase) is unaffected.
  5. No Firestore rules change needed: stopReason is not in the
     kid-frozen field list.

Run from the repo root: python3 scripts/verify_v1_23_6.py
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


sig = read("app/src/main/java/com/signal/receiver/realtime/RealtimeSignaling.kt")
svc = read("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt")
cli = read("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt")
vm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")

print("== A. Signaling: stopReason on the wire ==")
check("A1 RtSession carries stopReason",
      "val stopReason: String? = null," in sig)
check("A2 endSession writes status + stopReason in ONE update",
      re.search(r"suspend fun endSession\(\s*sessionId: String,\s*status: String,\s*stopReason: String\?,\s*\): Result<Unit>", sig) is not None
      and '"status" to status,\n                "stopReason" to stopReason.take(500),' in sig)
check("A3 null reason degrades to the old bare-status write",
      "val updates = if (stopReason.isNullOrBlank()) {\n            mapOf(\"status\" to status)" in sig)
check("A4 observer parses stopReason",
      'stopReason = snapshot.getString("stopReason"),' in sig)
check("A5 old setStatus kept for every other caller",
      re.search(r"suspend fun setStatus\(sessionId: String, status: String\): Result<Unit>", sig) is not None)

print("== B. Kid side: the reason is captured BEFORE the teardown write ==")
check("B1 endReason declared inside runSession (per-session autopsy state)",
      re.search(r"val endReason = java\.util\.concurrent\.atomic\.AtomicReference<String\?>\(null\)", svc)
      and svc.count("val endReason = java.util.concurrent.atomic.AtomicReference<String?>(null)") == 1)
check("B2 catch sits between awaitCancellation and the finally",
      re.search(r"awaitCancellation\(\)\s*\}\s*catch \(ce: CancellationException\) \{.*?"
                r"endReason\.compareAndSet\(null, friendlyEndReason\(ce\.message\)\)\s*\n\s*throw ce\s*\n\s*\} finally \{",
                svc, re.S) is not None)
check("B3 teardown finally writes endSession with the reason",
      'RealtimeSignaling.endSession(sessionId, "stop", endReason.get())' in svc)
check("B4 the old causeless setStatus(stop) teardown is gone",
      'RealtimeSignaling.setStatus(sessionId, "stop")' not in svc)
check("B5 friendlyEndReason maps every known cancel reason",
      all(s in svc for s in (
          '"session cap reached"',
          '"owner closed the pc"',
          '"session ended by status"',
          '"no answer from owner (current engine)"',
          '"control display wake failed"',
          'raw.startsWith("camera failed:")',
          '"replaced by a newer realtime command"',
          "the receiver phone's app was killed mid-session",
      )) and
      re.search(r"private fun friendlyEndReason\(raw: String\?\): String\? \{", svc) is not None)
check("B6 friendlyEndReason passes unknown reasons through, null stays null",
      "if (raw.isNullOrBlank()) return null" in svc and "else -> raw" in svc)
check("B7 onDestroy cancel carries the ROM-kill reason",
      re.search(r'override fun onDestroy\(\).*?sessionJob\?\.cancel\(\s*"the receiver phone\'s app was killed mid-session',
                svc, re.S) is not None)
check("B8 replacement cancel carries its reason",
      'sessionJob?.cancel("replaced by a newer realtime command")' in svc)
check("B9 remote STOP cancel carries its reason",
      'sessionJob?.cancel("stopped by the owner (STOP button or stop signal)")' in svc)
check("B10 existing failure paths untouched (failed writes kept)",
      svc.count('RealtimeSignaling.setStatus(sessionId, "failed")') >= 4)
check("B11 doc deletion after the terminal write still present",
      "RealtimeSignaling.deleteSession(sessionId)" in svc)

print("== C. Owner side: the reason reaches the screen ==")
check("C1 stop branch appends the kid's reason",
      re.search(r'append\("The other phone ended the session\."\).*?append\(" Reason: "\)\.append\(why\)',
                cli, re.S) is not None)
check("C2 old-kid honest fallback present",
      "No reason was recorded — the receiver " in cli)
check("C3 stop branch now also appends failureDiag (kidDiag + candidate counts)",
      re.search(r'else buildString \{.*?append\(failureDiag\(\)\)\s*\}', cli, re.S) is not None)
check("C4 failed branch message unchanged",
      '"The other phone could not start the connection." +' in cli)
check("C5 CHECK path unchanged (checkText = message.ifBlank)",
      'checkText = message.ifBlank { "Realtime is NOT available right now." }' in vm)
check("C6 RT stopped branch surfaces the reason in resultText",
      re.search(r'"stopped" -> \{.*?val endedText = message\.trim\(\).*?resultText = if \(endedText\.isNotEmpty\(\)\) endedText else cur\.resultText',
                vm, re.S) is not None)
check("C7 owner's own STOP still fires no phase (quiet, as before)",
      re.search(r"fun stop\(byOwner: Boolean\) \{\s*if \(stopped && !byOwner\) return\s*stopped = true\s*if \(byOwner\) \{",
                cli) is not None)

print("== D. Version + docs + untouched neighbours ==")
gradle = read("app/build.gradle.kts")
readme = read("README.md")
rules = read("firestore-rules/firestore.rules")
check("D1 versionCode 122", "versionCode = 122" in gradle)
check("D2 versionName 1.23.6", 'versionName = "1.23.6"' in gradle)
check("D3 README documents v1.23.6",
      "## v1.23.6 — REALTIME SESSION AUTOPSY" in readme)
check("D4 rules untouched: stopReason not added to the kid-frozen list",
      "'targetDid', 'kind', 'createdAt', 'answerSdp', 'ownerCandidates', 'ownerIce'" in rules
      and "stopReason" not in rules)
check("D5 brace balance on all four edited Kotlin files (RealtimeService paren "
      "delta -6 predates this release — comment parens, verified equal to HEAD)",
      all(s.count("{") == s.count("}") for s in (sig, svc, cli, vm))
      and all(s.count("(") == s.count(")") for s in (sig, cli, vm)))

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.6 CHECKS PASSED")
