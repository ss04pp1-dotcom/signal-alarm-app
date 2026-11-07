#!/usr/bin/env python3
"""verify_v1_23_27.py — structural verification of the v1.23.24 UNLOCK
RECORDS PULL release (the kid-side half of Unlock Replay: the kid phone's
own lock screen records its holder's PIN unlock, the owner PULLs the trails).

Scope of this release:
  - ONE new control-protocol command (ugpull) + ONE new kid->owner message
    (ugrec chunks) on the EXISTING channel, both lane observers choke-pointed
  - kid flavor a11y config: typeViewClicked|typeAnnouncement +
    canRetrieveWindowContent ONLY (full/main config stays event-less)
  - new pure-Kotlin UnlockRecorder + ScreenshotService wiring + keyguard poll
    + control-session injection guard (RealtimeService set/clear)
  - RealtimeService answers the pull (list -> wireChunks -> ack)
  - RealtimeClient re-assembles + onUnlockRecords listener callback
  - UnlockReplayViewModel.pullFromPhone() + live import + honest verdicts
  - UnlockReplayScreen PULL button + digit hints + pulling status + docs
  - tests: UnlockRecorderTest (new) + ControlProtocolTest + UnlockGestureStoreTest
  - ZERO manifest permission change, ZERO rules change, ZERO backend change.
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
TST = "app/src/test/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 143", "versionCode = 143" in g)
check('versionName = "1.23.27"', 'versionName = "1.23.27"' in g)
check("changelog comment mentions the v1.23.27 release",
      "v1.23.27 UNLOCK RECORDS PULL" in g)
check("no stale 142 / 1.23.26 version pins",
      "versionCode = 142" not in g and 'versionName = "1.23.26"' not in g)

print("== 2. ControlProtocol — ugpull command + ugrec reply + caps ==")
cp = read(f"{APP}/realtime/ControlProtocol.kt")
check("pull command type + prefix constants",
      'const val PULL_TYPE = "ugpull"' in cp and 'const val REC_PREFIX = "ugrec:"' in cp)
check("payload ceilings (12 KB chunk, 16 steps/chunk)",
      "MAX_UGREC_JSON = 12_000" in cp and "UGREC_CHUNK_STEPS = 16" in cp)
check("PullRecords command exists (not a gesture)",
      "data class PullRecords(override val seq: Long) : Command()" in cp)
check("parseCommand routes ugpull",
      "PULL_TYPE -> Command.PullRecords(seq)" in cp)
check("owner builder ugpullJson",
      "fun ugpullJson(seq: Long): String =" in cp)
check("encoder + chunk math + parser trio",
      "fun encodeUgrec(" in cp and "fun chunkCount(" in cp and
      "fun parseUgrec(line: String): UgrecChunk?" in cp)
check("parseUgrec validates gid/idx/total/steps",
      "gid.isBlank() || gid.length > 64" in cp and
      "idx < 0 || total < 1 || total > UnlockGestureStore.MAX_STEPS || idx >= total" in cp and
      "arr.length() < 1 || arr.length() > UGREC_CHUNK_STEPS" in cp)
check("class doc documents the pull contract",
      'ctl:{"t":"ugpull"' in cp and "ugrec:{json}" in cp)

print("== 3. UnlockRecorder — the kid-side PIN burst state machine ==")
ur = read(f"{APP}/unlock/UnlockRecorder.kt")
check("pure Kotlin (no android imports)",
      "import android" not in ur)
check("burst gap constant",
      "const val BURST_GAP_MS = 4_000L" in ur)
check("injection guard flag is volatile + companion",
      "@Volatile var controlSessionActive: Boolean = false" in ur)
check("onDigitClick ignores events during a control session",
      "if (controlSessionActive) return null" in ur)
check("digit extraction handles Bengali digits",
      "ch in '০'..'৯'" in ur)
check("wrong-try detector (EN + BN)",
      't.contains("wrong")' in ur and 't.contains("ভুল")' in ur)
check("gap-close returns the previous burst",
      "atMs - lastClickAtMs > BURST_GAP_MS" in ur)
check("position-less digits counted but never replayed blind",
      "if (nx != null && ny != null" in ur)
check("unlock / wrong-try / idle closes",
      "fun onKeyguardLocked(" in ur and "fun onAnnouncement(" in ur and
      "fun closeIfIdle(" in ur)
check("discardOpenBurst drops a half-typed burst",
      "fun discardOpenBurst()" in ur)
check("steps capped at the store ceiling",
      "steps.size < UnlockGestureStore.MAX_STEPS" in ur)

print("== 4. ScreenshotService — capture wiring + keyguard poll ==")
ss = read(f"{APP}/screenshot/ScreenshotService.kt")
check("recorder is kid-only (AppMode.KID gate)",
      "if (!AppMode.KID) return" in ss)
check("keyguard-package allow-list",
      '"com.android.systemui"' in ss and '"com.huawei.systemui"' in ss)
check("clicks only while the keyguard is locked",
      "km?.isKeyguardLocked != true) return" in ss)
check("position from the clicked button's bounds",
      "src.getBoundsInScreen(r)" in ss and "exactCenterX()" in ss)
check("keyguard poll scheduled + self-re-arming + single-flight",
      "private fun scheduleKeyguardPoll()" in ss and
      "keyguardPollScheduled = false" in ss and
      "if (unlockRecorder.hasOpenBurst()) scheduleKeyguardPoll()" in ss)
check("poll honors the injection guard",
      "if (UnlockRecorder.controlSessionActive)" in ss and
      "unlockRecorder.discardOpenBurst()" in ss)
check("poll cadence constant",
      "KEYGUARD_POLL_MS = 800L" in ss)
check("trail naming (time + digits + verdict)",
      '"$time $digits$verdict"' in ss)
check("persist uses the store + clampStep",
      "UnlockGestureStore.save(this, gesture)" in ss and
      "UnlockGestureStore.clampStep(it)" in ss)
check("unbound/destroyed saves an open burst",
      "saveOpenUnlockBurst()" in ss and
      'runCatching { unlockRecorder.closeNow() }.getOrNull()?.let' in ss)

print("== 5. flavor configs ==")

def no_xml_comments(text):
    """Drop <!-- ... --> blocks so comment mentions never fool the check."""
    out = []
    rest = text
    while "<!--" in rest:
        head, _, rest = rest.partition("<!--")
        out.append(head)
        _, _, rest = rest.partition("-->")
    out.append(rest)
    return "".join(out)


kid = no_xml_comments(read("app/src/kid/res/xml/screenshot_service_config.xml"))
check("kid config: exactly the two event types + content",
      'android:canRetrieveWindowContent="true"' in kid and
      'android:accessibilityEventTypes="typeViewClicked|typeAnnouncement"' in kid)
check("kid config keeps capture + gestures",
      'android:canTakeScreenshot="true"' in kid and
      'android:canPerformGestures="true"' in kid)
check("kid config does NOT re-add the v1.22.31 window chatter",
      "typeWindowStateChanged" not in kid and "typeWindowContentChanged" not in kid)
main = no_xml_comments(read("app/src/main/res/xml/screenshot_service_config.xml"))
check("FULL/main config stays event-less (owner phone unchanged)",
      "accessibilityEventTypes" not in main and
      "canRetrieveWindowContent" not in main)
mf = read("app/src/main/AndroidManifest.xml")
check("ZERO new manifest permissions (32, the v1.23.23 set)",
      mf.count("<uses-permission") == 32)
check("BIND_ACCESSIBILITY_SERVICE service unchanged in manifest",
      "android.permission.BIND_ACCESSIBILITY_SERVICE" in mf)

print("== 6. RealtimeService — pull answer + session pause ==")
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("PullRecords handled off the WebRTC thread",
      "cmd is ControlProtocol.Command.PullRecords" in rs and
      "Dispatchers.IO" in rs)
check("kid streams every saved trail then acks",
      "UnlockGestureStore.list(appCtx)" in rs and
      "UnlockGestureStore.wireChunks(g)" in rs and
      'ControlProtocol.encodeAck(ControlProtocol.Ack.Ok, cmd.seq)' in rs)
check("pull failure is an honest ctl_fail",
      'Ack.Failed("pull_failed")' in rs)
check("control session pauses the recorder",
      "UnlockRecorder.controlSessionActive = true" in rs)
check("teardown clears it under the dim-lock ownership guard",
      "UnlockRecorder.controlSessionActive = false" in rs and
      "if (currentSessionId == sessionId || !newOwnerIsControl)" in rs)
check("service death never leaves the recorder paused",
      rs.count("UnlockRecorder.controlSessionActive = false") >= 2)

print("== 7. RealtimeClient — assembler + listener callback ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("listener callback with default no-op (compat)",
      "fun onUnlockRecords(gesture: com.signal.receiver.ui.control.UnlockGesture) {}" in rc)
check("per-client WireAssembler",
      "UnlockGestureStore.WireAssembler()" in rc)
check("one choke point consumes ugrec lines",
      "private fun handleUnlockRecordsMessage(message: String): Boolean" in rc and
      "message.startsWith(ControlProtocol.REC_PREFIX)" in rc)
check("wired into BOTH lane observers (rt + rtc)",
      rc.count("if (handleUnlockRecordsMessage(message)) return") >= 2)
check("a complete trail fires the callback exactly once",
      "listener?.onUnlockRecords(gesture)" in rc)

print("== 8. UnlockGestureStore — digit roundtrip + wire ==")
st = read(f"{APP}/ui/control/UnlockGestureStore.kt")
check("RecordedStep carries the digit annotation",
      'val digit: String = ""' in st)
check('wire key "dg" written only for single digits',
      'if (s.digit.length == 1) o.put("dg", s.digit)' in st)
check('wire read drops multi-char / non-digit values',
      'val digit = if (dg.length == 1 && dg[0] in \'0\'..\'9\') dg else ""' in st)
check("digitsHint joins with the separator, capped",
      'joinToString("·") { it.digit }' in st and ".take(48)" in st)
check("wireChunks delegates to the protocol chunker",
      "fun wireChunks(gesture: UnlockGesture): List<String>" in st and
      "ControlProtocol.encodeUgrec(gesture, it)" in st)
check("WireAssembler fires a gid exactly once (done set)",
      "class WireAssembler" in st and "if (c.gid in done) return null" in st)
check("assembler tolerates duplicates + rejects total mismatch",
      "return null // duplicate chunk for a slot we already hold" in st and
      "if (c.total != p.total || c.idx >= p.total) return null" in st)
check("MAX_SEPS discipline intact (64 steps, 20 saved)",
      "const val MAX_STEPS = 64" in st and "const val MAX_SAVED = 20" in st)

print("== 9. UnlockReplayViewModel — pullFromPhone flow ==")
vm = read(f"{APP}/ui/control/UnlockReplayViewModel.kt")
check("pullFromPhone exists + guards",
      "fun pullFromPhone()" in vm and
      "if (_ui.value.active) return" in vm)
check("pull uses the same wake pipeline (session + signal + retry ladder)",
      "rtSetupOk(sid)" in vm and "rtWakeRetryLoop(sid)" in vm)
check("ONE ugpull command, ack-gated with a long budget",
      "client.sendControl(ControlProtocol.ugpullJson(seq))" in vm and
      "pullAckTimeoutMs = 45_000L" in vm)
check("live import via onUnlockRecords + knownIds delta",
      "override fun onUnlockRecords(gesture: UnlockGesture)" in vm and
      "knownIds" in vm)
check("ids computed once off the main thread",
      "withContext(Dispatchers.IO)" in vm)
check("pullCount state + reset on replay",
      "val pullCount: Int = 0" in vm and "pullCount = 0," in vm)
check("teardown cannot overwrite the verdict (pullDone race guard)",
      "val pullDone = java.util.concurrent.atomic.AtomicBoolean(false)" in vm and
      "if (pullDone.get())" in vm)
check("session self-ends after the pull",
      "pullDone.set(true)" in vm and "client.stop(byOwner = true)" in vm)
check("honest verdicts incl. the ZERO-trails empty answer",
      "That phone has no recorded unlock trails yet" in vm and
      "Pulled $got trail(s) from that phone" in vm)
check("slow-link verdict still credits arrivals",
      "trail(s) still arrived and were saved" in vm)

print("== 10. UnlockReplayScreen — PULL button + hints + status ==")
scr = read(f"{APP}/ui/control/UnlockReplayScreen.kt")
check("PULL FROM THAT PHONE button wired to the VM",
      "vm.pullFromPhone()" in scr and "PULL FROM THAT PHONE" in scr)
check("button disabled while active / without a target",
      "enabled = !ui.active &&" in scr and
      "ui.targetDeviceId != ui.ownDeviceId" in scr)
check("digit hints on every saved row",
      "UnlockGestureStore.digitsHint(g.steps)" in scr and
      'if (digits.isNotBlank()) " · digits $digits" else ""' in scr)
check('"pulling" phase renders spinner + status + count',
      '"connecting", "replaying", "pulling" -> Row {' in scr and
      '"${ui.pullCount} trail(s) arrived so far…"' in scr)
check("pulling gets the primary container color",
      'ui.phase == "pulling"' in scr)
check("docs: intro mentions the two ways, safety card covers compat + PIN-only",
      "PULL the ones that phone recorded off its own lock" in scr and
      "v1.23.27 or newer" in scr and
      "pattern unlocks leave no recordable trail" in scr)
check("phone-to-phone privacy stated (never through any server)",
      "never through any server" in scr)

print("== 11. tests ==")
urt = read(f"{TST}/unlock/UnlockRecorderTest.kt")
check("UnlockRecorderTest exists with the guard tests",
      "class UnlockRecorderTest" in urt and
      "controlSessionSwallowsEveryClick" in urt and
      "discardOpenBurstDropsEverything" in urt and
      "keyguardUnlockClosesBurstAsTheGoodTrail" in urt)
check("UnlockRecorderTest resets the global flag after each test",
      "UnlockRecorder.controlSessionActive = false" in urt and "@After" in urt)
cpt = read(f"{TST}/realtime/ControlProtocolTest.kt")
check("ControlProtocolTest covers the pull surface",
      "parsesUgpull" in cpt and "ugrecRejectsHostileShapes" in cpt and
      "chunkCountMath" in cpt and "ugrecEncodesParsesAndChunks" in cpt)
check("ack parser stays blind to ugrec lines (asserted)",
      "assertNull(ControlProtocol.parseAck(good))" in cpt)
gst = read(f"{TST}/ui/control/UnlockGestureStoreTest.kt")
check("UnlockGestureStoreTest covers wire + assembler",
      "class UnlockGestureStoreTest" in gst and
      "assemblerFiresExactlyOnceWhenAllChunksLand" in gst and
      "assemblerAcceptsOutOfOrderChunks" in gst and
      "assemblerTracksInterleavedGesturesIndependently" in gst)
check("digit round-trip + hostile annotations tested",
      "stepJsonCarriesSingleDigitAnnotation" in gst and
      "multiCharOrNonDigitAnnotationsAreDropped" in gst)
for name, path in [("UnlockRecorderTest", urt), ("UnlockGestureStoreTest", gst)]:
    n = path.count("@Test")
    check(f"{name} has a real suite ({n} methods)", n >= 10)

print("== 12. prior-release regression markers ==")
check("v1.23.22 owner-recorded replay surface intact (REC UNLOCK + store)",
      "startRecording" in read(f"{APP}/ui/control/ScreenControlViewModel.kt") and
      "unlock_gestures" in st)
check("v1.23.23 ack-follow + powerErr surface intact",
      "fun powerReasonText" in read(f"{APP}/ui/power/PowerViewModel.kt") and
      "suspend fun mergePowerErr" in read(f"{APP}/firebase/FirestoreRepository.kt"))
check("v1.23.24 restore still in force (minify OFF)",
      "isMinifyEnabled = false" in g)
check("v1.23.25 wake-timeout terminal write intact",
      "wake-timeout status write failed" in read(f"{APP}/realtime/RealtimeClient.kt"))
check("v1.23.26 answer-delivery surface intact (readSession + consume + receipt)",
      "fun readSession(" in read(f"{APP}/realtime/RealtimeSignaling.kt") and
      "consumeSessionSnapshot" in rs and
      "answer received — negotiating ICE" in rs)
check("v1.23.19 SecurityAdmin toolbox intact",
      "fun wipeNow" in read(f"{APP}/admin/SecurityAdmin.kt"))
check("v1.23.13 link-loss watchdog + v1.23.15 capture gate intact",
      "RT_LINK_LOSS_GRACE_MS" in read(f"{APP}/util/Constants.kt") and
      "rateSafeTakeScreenshot" in ss)
check("v1.22.1 reliable control lane still preferred",
      "controlChannel" in read(f"{APP}/realtime/RealtimeClient.kt") and
      "fun sendControlText" in read(f"{APP}/realtime/RealtimeEngine.kt"))
rules = read("firestore-rules/firestore.rules")
check("rules untouched by this release (ugrec never touches Firestore)",
      "ugrec" not in rules and "ugpull" not in rules)

print("== 13. README ==")
rd = read("README.md")
check("v1.23.27 section present at the top of the history",
      rd.index("## v1.23.27") < rd.index("## v1.23.23"))
check("README states the flavor discipline (kid-only events)",
      "FULL flavor's config stays event-less" in rd)
check("README states the compat + honest-zero behavior",
      "Old kids simply never answer `ugpull`" in rd and
      "an honest empty answer, not an error" in rd)

print()
print(f"RESULT: {'ALL PASS' if not FAILS else str(len(FAILS)) + ' FAIL(S): ' + '; '.join(FAILS)}")
sys.exit(1 if FAILS else 0)
