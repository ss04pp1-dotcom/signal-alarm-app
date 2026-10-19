#!/usr/bin/env python3
"""v1.10.0 pre-flight scanner: brace balance for the touched files +
cross-reference verification of the tab split + pinned status bar +
clearer status texts. Pure UI reorganization — the signal path is untouched,
so the checks also guard that every original control still exists exactly
once and that the tab wiring is complete."""
import sys

BASE = "/home/z/my-project/signal-alarm-app"
PKG = f"{BASE}/app/src/main/java/com/signal/receiver"
checks = []

def check(name, ok, detail=""):
    checks.append((name, ok, detail))

def balance(path):
    src = open(path, encoding="utf-8").read()
    bal = {"{": 0, "(": 0, "[": 0}
    close = {"}": "{", ")": "(", "]": "["}
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            while i < n and src[i] != "\n": i += 1
        elif c == "/" and nxt == "*":
            j = src.find("*/", i + 2)
            i = n if j == -1 else j + 2
        elif c == '"':
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        elif c == "'":
            i += 1
            while i < n and src[i] != "'":
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        else:
            if c in bal: bal[c] += 1
            elif c in close: bal[close[c]] -= 1
            i += 1
    return bal

files = {
    "SenderScreen": f"{PKG}/ui/sender/SenderScreen.kt",
    "SenderViewModel": f"{PKG}/ui/sender/SenderViewModel.kt",
}

# ---------------- brace / paren balance ----------------
for name, path in files.items():
    b = balance(path)
    check(f"balance {name} {{}}()[]", all(v == 0 for v in b.values()), str(b))

screen = open(files["SenderScreen"], encoding="utf-8").read()
vm = open(files["SenderViewModel"], encoding="utf-8").read()

# ---------------- tab split wiring ----------------
check("tab state var (rememberSaveable)", "var selectedTab by rememberSaveable { mutableStateOf(0) }" in screen)
check("TabRow present", "TabRow(" in screen)
check("three tabs defined", screen.count("Tab(") == 3, f"count={screen.count('Tab(')}")
check("when(selectedTab) branches", "when (selectedTab)" in screen and "0 -> {" in screen and "1 -> {" in screen and "2 -> {" in screen)
check("end-of-tab0 marker", "end of tab 0: ALERT" in screen)
check("end-of-tab1 marker", "end of tab 1: LIVE VIEW" in screen)
check("end-of-tab2 marker", "end of tab 2: MONITOR" in screen)
check("end-of-when marker", "end of when (selectedTab)" in screen)
check("end-of-scroll marker", "end of scrollable tab content" in screen)
check("per-tab scroll state reset", "remember(selectedTab) { ScrollState(0) }" in screen)
check("ScrollState import", "import androidx.compose.foundation.ScrollState" in screen)
check("Tab imports", "import androidx.compose.material3.Tab" in screen and "import androidx.compose.material3.TabRow" in screen)
check("rememberSaveable import", "import androidx.compose.runtime.saveable.rememberSaveable" in screen)
check("LaunchedEffect import", "import androidx.compose.runtime.LaunchedEffect" in screen)
check("delay import", "import kotlinx.coroutines.delay" in screen)

# ---------------- live-session dot indicators ----------------
check("LIVE VIEW session dot", 'if (state.live.active || state.rt.active)' in screen)
check("MONITOR tracking dot", "if (state.trackingActive)" in screen)

# ---------------- every original control must still exist ----------------
# (counts verified against git HEAD — request+REFRESH dual buttons and
#  send+stop both calling send() are the ORIGINAL design, not duplicates)
once_controls = [
    'Text("Send Signal"',                       # screen title
    '"STOP REMOTE ALARM"',                      # stop alarm button
    '"TAKE STEALTH SNAPSHOT"',                  # snapshot button label
    '"CAPTURE SCREENSHOT"',                     # screenshot button label
    'viewModel.startAudioRecording()',          # record audio action
    'viewModel.startLiveAudio()',               # live audio
    'viewModel.startLiveVideo()',               # live video
    'viewModel.startLiveScreen()',              # live screen
    'viewModel.rtCheck()',                      # realtime check
    'viewModel.rtStart(RealtimeService.KIND_SCREEN)',    # rt screen
    'viewModel.rtStart(RealtimeService.KIND_CAMERA)',    # rt camera
    'viewModel.rtStart(RealtimeService.KIND_BACK_CAMERA)',  # rt back cam
    'viewModel.rtStart(RealtimeService.KIND_AUDIO)',     # rt audio
    'viewModel.rtStart(RealtimeService.KIND_CAM_AUDIO)', # rt video call
    'viewModel.rtStart(RealtimeService.KIND_SCREEN_AUDIO)',  # rt screen cast
    'viewModel.rtStop()',                       # stop realtime
    'viewModel.lockNow()',                      # remote lock (in dialog)
    'viewModel.startTracking()',                # live tracking
    'viewModel.stopTracking()',                 # stop tracking
    'viewModel.checkConnection()',              # connection check
    'viewModel.stopLiveStream()',               # stop live
    'LiveSatelliteMap(',                        # tracking map
    'Text("ALERT"',                             # tab labels
    'Text("LIVE VIEW"',
    'Text("MONITOR"',
]
# dual-button / dual-caller controls — expected twice, as in HEAD
twice_controls = [
    'viewModel.send()',                         # SEND SIGNAL + STOP ALARM
    'viewModel.requestUsageReport()',           # request + REFRESH
    'viewModel.requestCallsSmsReport()',        # request + REFRESH
    'viewModel.requestNotifReport()',           # request + REFRESH
]
for c in once_controls:
    n = screen.count(c)
    check(f"exactly-once: {c}", n == 1, f"count={n}")
for c in twice_controls:
    n = screen.count(c)
    check(f"exactly-twice (as in HEAD): {c}", n == 2, f"count={n}")

# picker must exist exactly once (moved to pinned header, old copy deleted)
check("picker: single 'var expanded'", screen.count("var expanded by remember") == 1,
      f"count={screen.count('var expanded by remember')}")

# dialogs still present exactly once
check("single lock dialog", screen.count('Text("Lock the other phone now?")') == 1)
check("single manage dialog", screen.count('Text("Manage Devices")') == 1)
check("single delete confirm dialog", screen.count('Text("Remove device?")') == 1)

# ---------------- pinned status bar ----------------
check("LastCommandBar defined", "private fun LastCommandBar(state: SenderUiState)" in screen)
check("LastCommandBar invoked", "LastCommandBar(state)" in screen)
check("status bar gating on resultText", "if (state.resultText.isNotBlank()) {\n            LastCommandBar(state)" in screen)
check("status bar: elapsed ticker", "LaunchedEffect(t, isWaiting)" in screen)
check("status bar: 60s offline hint", "elapsed >= 60" in screen)
check("status bar: three states", '"❌"' in screen and '"⏳"' in screen and '"✅"' in screen)

# the OLD top result card must be gone (replaced by the pinned bar)
check("old top result card removed", screen.count('if (state.resultText.isNotBlank())') == 1,
      f"count={screen.count('if (state.resultText.isNotBlank())')}")

# ---------------- clearer status texts in the ViewModel ----------------
vm_once = [
    '"Signal sent — waiting for the other phone to pick it up…"',
    '"Sent — waiting for the other phone…"',
    '"Done — the alarm was stopped on the other phone!"',
    '"Delivered — live tracking started. Updates appear in MONITOR › Live Tracking."',
    '"Done — tracking stopped."',
    '"Delivered — the message popped up on the other phone!"',
    '"Delivered — the alarm is now RINGING on the other phone!"',
    '"Failed — the other phone did not respond. It may be offline, out of network, or the app was killed on that phone."',
    '"Expired — the other phone never picked this up (offline too long). Try again later."',
    '"Lock command sent — waiting for the other phone…"',
]
for s in vm_once:
    n = vm.count(s)
    check(f"vm text: {s[:48]}…", n == 1, f"count={n}")

# expired must now count as an error (was green before)
check("expired counts as error",
      "isError = status == com.signal.receiver.model.SignalStatus.failed ||\n                        status == com.signal.receiver.model.SignalStatus.expired" in vm)

# old confusing strings must be gone
gone = [
    '"Signal sent successfully. Waiting..."',
    '"Signal sent. Waiting for delivery..."',
    '"Signal delivered. Ringing..."',
    '"Alarm stopped remotely!"',
    '"Failed to deliver signal."',
    '"Signal expired (device not found)."',
    '"Lock command sent…"',
]
for s in gone:
    check(f"vm old text removed: {s[:44]}", s not in vm)

# ---------------- regression guards: signal-path code untouched ----------------
# The tab split is pure UI; these ViewModel entry points must be unchanged
# in count (all still present).
for fn in ["fun send()", "fun lockNow()", "fun requestCallsSmsReport()",
           "fun requestNotifReport()", "fun requestUsageReport()",
           "fun startTracking()", "fun stopTracking()", "fun rtCheck()",
           "private fun observeStatus(", "private fun observeLockResult("]:
    check(f"vm keeps: {fn}", fn in vm)

# waiting-phase strings must keep their waiting keyword so the bar
# classifies them amber
for s in ["Waiting for photos...", "Waiting for screenshot...",
          "Waiting ${duration}s for audio", "Waiting for the usage report...",
          "Waiting for the calls + SMS report...", "Waiting for the notification report..."]:
    check(f"vm waiting keyword kept: {s[:40]}", s in vm)

# ---------------- report ----------------
fails = [c for c in checks if not c[1]]
for name, ok, detail in checks:
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
print(f"\n{len(checks) - len(fails)}/{len(checks)} PASS")
sys.exit(1 if fails else 0)
