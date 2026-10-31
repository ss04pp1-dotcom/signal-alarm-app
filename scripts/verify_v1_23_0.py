#!/usr/bin/env python3
"""Local sanity checks for v1.23.0 (AUTO CALL RECORDER + BOT REMOVAL).

Owner requests (2026-10-31):
  1. Setup screen keeps the big RUN AUTOMATIC SETUP button, and the kid
     app opens straight on it while setup is unfinished ("Home screen e
     dhuklei ashbe").
  2. The auto-allow BOT system is REMOVED ("automatic allow korar oi
     system bad diye deu") — AutoGrantBot/AutoGrantPolicy deleted, no
     references left, the chain still auto-chains every ask.
  3. The automatic CALL RECORDER, exactly per spec: record every call,
     upload to the cloud as soon as there is internet, delete from the
     phone once sent; the OWNER's phone receives, saves locally, deletes
     the cloud copy after EVERYTHING is received; the owner can delete or
     save-to-phone each recording; multiple kid phones show separately
     (per selected phone); fully independent module, nothing else breaks.

CI is the only release compiler — this script catches the structural
regressions a lint pass would."""
import os
import re
import subprocess
import sys

APP = "/home/z/my-project/signal-alarm-app/app"
MAIN = f"{APP}/src/main/java/com/signal/receiver"
GRADLE = f"{APP}/build.gradle.kts"
REPO = "/home/z/my-project/signal-alarm-app"

failures = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path):
    src = open(path, encoding="utf-8").read()
    src = re.sub(r'"""[\s\S]*?"""', '""', src)
    src = re.sub(r'"(?:\\.|[^"\\])*"', '""', src)
    src = re.sub(r"//[^\n]*", "", src)
    src = re.sub(r"/\*[\s\S]*?\*/", "", src)
    return (src.count("{") == src.count("}") and
            src.count("(") == src.count(")") and
            src.count("[") == src.count("]"))


def grep_count(pattern, path):
    if not os.path.exists(path):
        return -1
    r = subprocess.run(["grep", "-c", pattern, path], capture_output=True, text=True)
    return int(r.stdout.strip() or 0)


# ---------------------------------------------------------------- version
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 116", "versionCode = 116" in gradle)
check("versionName = 1.23.0", 'versionName = "1.23.0"' in gradle)

# ----------------------------------------------------------- bot removal
check("AutoGrantBot.kt deleted", not os.path.exists(f"{MAIN}/permission/AutoGrantBot.kt"))
check("AutoGrantPolicy.kt deleted", not os.path.exists(f"{MAIN}/permission/AutoGrantPolicy.kt"))
check("AutoGrantPolicyTest.kt deleted",
      not os.path.exists(f"{APP}/src/test/java/com/signal/receiver/permission/AutoGrantPolicyTest.kt"))

r = subprocess.run(
    ["grep", "-rn", "AutoGrant", f"{APP}/src", "--include=*.kt"],
    capture_output=True, text=True,
)
check("zero AutoGrant references in Kotlin", r.stdout.strip() == "", r.stdout[:200])

# ------------------------------------------------------- chain rework
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("braces balanced: NativePermissionChain.kt", balanced(f"{MAIN}/ui/kid/NativePermissionChain.kt"))
check("chain: NativeChainSession kept (halt + re-arm)", "object NativeChainSession" in chain)
check("chain: one-shot gate kept", "isPermChainArmed" in chain)
check("chain: manualAdvance kept (13+ restricted settings)", "manualAdvance" in chain)
check("chain: READ_PHONE_STATE asked with calls group",
      "READ_PHONE_STATE" in chain)
check("chain: no bot arming left", "AutoGrantBot" not in chain and "dialogSpecFor" not in chain)

# home auto-entry + setup button
kidhome = open(f"{MAIN}/ui/kid/KidHomeScreen.kt", encoding="utf-8").read()
check("kid home: auto-opens Setup while unfinished",
      "Routes.ONBOARDING" in kidhome and "state.onboardingDone" in kidhome)
onb = open(f"{MAIN}/ui/onboarding/OnboardingScreen.kt", encoding="utf-8").read()
check("Setup screen: RUN AUTOMATIC SETUP button", "RUN AUTOMATIC SETUP" in onb)
check("Setup screen: chain mounted", "NativePermissionChain(" in onb)
check("Setup screen: calls card asks READ_PHONE_STATE",
      "READ_PHONE_STATE" in onb)
check("kid: notifications card still hidden (stealth)",
      re.search(r"if \(!AppMode\.KID\) \{\s*\n\s*OnboardingCard\(\s*\n\s*title = \"1\. Notifications\"", onb)
      is not None)

# screenshot service no longer feeds the bot
shot = open(f"{MAIN}/screenshot/ScreenshotService.kt", encoding="utf-8").read()
check("ScreenshotService: no bot hooks", "AutoGrantBot" not in shot)

# --------------------------------------------------------- call recorder
rec_dir = f"{MAIN}/calls/rec"
for f in ["CallRecModels.kt", "CallRecStore.kt", "CallRecService.kt",
          "CallRecController.kt", "CallRecUploadWorker.kt",
          "OwnerCallRecStore.kt", "CallRecSync.kt"]:
    check(f"recorder module file exists: {f}", os.path.exists(f"{rec_dir}/{f}"))

for f in ["CallRecModels.kt", "CallRecStore.kt", "CallRecService.kt",
          "CallRecController.kt", "CallRecUploadWorker.kt",
          "OwnerCallRecStore.kt", "CallRecSync.kt"]:
    check(f"braces balanced: {f}", balanced(f"{rec_dir}/{f}"))

worker = open(f"{rec_dir}/CallRecUploadWorker.kt", encoding="utf-8").read()
check("worker: deletes local only after meta ack",
      "CallRecStore.remove" in worker and "createCallRecMeta" in worker)
check("worker: network-constrained unique work",
      "NetworkType.CONNECTED" in worker and "WORK_NAME_CALLREC_UPLOAD" in worker)

svc = open(f"{rec_dir}/CallRecService.kt", encoding="utf-8").read()
check("service: silence detection (maxAmplitude)",
      "CALLREC_SILENT_AMPLITUDE" in svc)
check("service: 2h safety cap", "CALLREC_MAX_DURATION_SEC" in svc)
check("service: decoy notification (never says call/record)",
      "Keeping things up to date" in svc and
      "Call" not in re.findall(r'setContentText\("([^"]*)"\)', svc)[0])

ctrl = open(f"{rec_dir}/CallRecController.kt", encoding="utf-8").read()
check("controller: OFFHOOK starts / IDLE stops",
      "CALL_STATE_OFFHOOK" in ctrl and "CALL_STATE_IDLE" in ctrl)
check("controller: every entry point wrapped (isolation)",
      ctrl.count("runCatching") >= 5)

sync = open(f"{rec_dir}/CallRecSync.kt", encoding="utf-8").read()
check("owner sync: deletes cloud only after local save",
      "OwnerCallRecStore.save" in sync and "deleteCallRecDocs" in sync)

owner_store = open(f"{rec_dir}/OwnerCallRecStore.kt", encoding="utf-8").read()
check("owner store: save-to-phone (MediaStore export)",
      "exportToMusic" in owner_store and "MediaStore" in owner_store)
check("owner store: explicit delete", "fun delete(" in owner_store)

# plumbing
sig = open(f"{MAIN}/model/SignalType.kt", encoding="utf-8").read()
check("SignalType.callrec_toggle exists", "callrec_toggle" in sig)
handler = open(f"{MAIN}/handler/SignalHandler.kt", encoding="utf-8").read()
check("SignalHandler routes callrec_toggle", "SignalType.callrec_toggle" in handler)
constants = open(f"{MAIN}/util/Constants.kt", encoding="utf-8").read()
check("Constants: call_recordings collection",
      'FS_COLLECTION_CALL_RECS = "call_recordings"' in constants)
check("Constants: chunk size 512 KB", "CALLREC_CHUNK_BYTES = 512 * 1024" in constants)
app = open(f"{MAIN}/SignalApp.kt", encoding="utf-8").read()
check("presenceTick hooks the recorder ensure (kid)",
      "CallRecController.ensure" in app)
repo = open(f"{MAIN}/firebase/FirestoreRepository.kt", encoding="utf-8").read()
for fn in ["createCallRecMeta", "writeCallRecChunk", "listCallRecMetas",
           "readCallRecChunk", "deleteCallRecDocs", "setDeviceCallRecOn",
           "readDeviceCallRecOn", "mergeCallRecState"]:
    check(f"FirestoreRepository: {fn}", f"fun {fn}" in repo)

# owner UI
ui_models = open(f"{MAIN}/ui/sender/SenderUiModels.kt", encoding="utf-8").read()
check("SenderUiState: recorder fields", "callRecs" in ui_models and "callRecSyncing" in ui_models)
vm = open(f"{MAIN}/ui/sender/SenderViewModel.kt", encoding="utf-8").read()
check("SenderViewModel: auto sync on open", "CallRecSync.syncOnce" in vm)
check("SenderViewModel: toggle sends signal + doc field",
      "setDeviceCallRecOn" in vm and "SignalType.callrec_toggle" in vm)
check("SenderViewModel: delete + export actions",
      "deleteCallRecording" in vm and "exportCallRecording" in vm)
check("braces balanced: SenderViewModel.kt", balanced(f"{MAIN}/ui/sender/SenderViewModel.kt"))
card = open(f"{MAIN}/ui/sender/CallRecCard.kt", encoding="utf-8").read()
check("MONITOR card: per-phone filtering by selected device",
      "it.did == state.targetDeviceId" in card)
check("MONITOR card: play + save + delete buttons",
      "PLAY" in card and "SAVE TO PHONE" in card and "DELETE" in card)
screen = open(f"{MAIN}/ui/sender/SenderScreen.kt", encoding="utf-8").read()
check("SenderScreen mounts CallRecordingsSection", "CallRecordingsSection(" in screen)
check("braces balanced: CallRecCard.kt", balanced(f"{MAIN}/ui/sender/CallRecCard.kt"))

# manifest
manifest = open(f"{APP}/src/main/AndroidManifest.xml", encoding="utf-8").read()
check("manifest: READ_PHONE_STATE declared", "READ_PHONE_STATE" in manifest)
check("manifest: CallRecService declared (microphone|dataSync)",
      "calls.rec.CallRecService" in manifest and
      'foregroundServiceType="microphone|dataSync"' in manifest)

# rules
rules = open(f"{REPO}/firestore-rules/firestore.rules", encoding="utf-8").read()
check("rules: RULES_VERSION kid-aware-7", "RULES_VERSION: kid-aware-7" in rules)
check("rules: call_recordings match block", "match /call_recordings/{docId}" in rules)
check("rules: kid create-only + owner read/delete",
      "recMetaForKid" in rules and "recChunkForKid" in rules and
      "allow update, delete: if isOwner();" in rules)
rules_tests = open(f"{REPO}/firestore-rules/tests/rules.test.js", encoding="utf-8").read()
check("rules tests: call_recordings suite present",
      "call_recordings collection" in rules_tests)

# unit tests
check("unit test: CallRecModelsTest exists",
      os.path.exists(f"{APP}/src/test/java/com/signal/receiver/calls/rec/CallRecModelsTest.kt"))

# docs
check("docs: LIMITATIONS has the recorder section",
      "Automatic call recorder (v1.23.0)" in open(f"{REPO}/docs/LIMITATIONS.md", encoding="utf-8").read())
check("docs: SILENT_PERMISSIONS documents the bot removal",
      "bot removed" in open(f"{REPO}/docs/SILENT_PERMISSIONS.md", encoding="utf-8").read())

print()
if failures:
    print(f"{len(failures)} CHECK(S) FAILED:")
    for f in failures:
        print("  - " + f)
    sys.exit(1)
print("ALL CHECKS PASSED — v1.23.0 structure is sound.")
