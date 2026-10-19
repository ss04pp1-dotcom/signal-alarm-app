#!/usr/bin/env python3
"""v1.12.0 pre-flight: brace/paren balance + symbol presence checks for the
FILE MANAGER feature (file_browse + file_download, no database)."""
import sys, re

BASE = "/home/z/my-project/signal-alarm-app/app/src/main"

KOTLIN_FILES = [
    "java/com/signal/receiver/model/SignalType.kt",
    "java/com/signal/receiver/util/Constants.kt",
    "java/com/signal/receiver/permission/PermissionManager.kt",
    "java/com/signal/receiver/files/FileBrowser.kt",
    "java/com/signal/receiver/files/FileService.kt",
    "java/com/signal/receiver/handler/SignalHandler.kt",
    "java/com/signal/receiver/camera/HiddenCameraActivity.kt",
    "java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "java/com/signal/receiver/ui/home/HomeViewModel.kt",
    "java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt",
    "java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "java/com/signal/receiver/ui/sender/SenderScreen.kt",
]

failures = []

def strip_code(src: str) -> str:
    """Remove line comments, block comments and string literals (approximate
    but adequate for brace counting — same approach as previous checkers)."""
    src = re.sub(r'"""[\s\S]*?"""', '""', src)      # raw strings
    src = re.sub(r"/\*[\s\S]*?\*/", "", src)         # block comments
    src = re.sub(r"//[^\n]*", "", src)               # line comments
    src = re.sub(r'"(?:\\.|[^"\\\n])*"', '""', src)  # strings
    src = re.sub(r"'(?:\\.|[^'\\\n])*'", "''", src)  # char literals
    return src

for rel in KOTLIN_FILES:
    path = f"{BASE}/{rel}"
    try:
        src = open(path, encoding="utf-8").read()
    except OSError as e:
        failures.append(f"MISSING FILE {rel}: {e}")
        continue
    code = strip_code(src)
    braces = code.count("{") - code.count("}")
    parens = code.count("(") - code.count(")")
    if braces != 0:
        failures.append(f"{rel}: brace imbalance {braces:+d}")
    if parens != 0:
        failures.append(f"{rel}: paren imbalance {parens:+d}")
    print(f"balance OK  {rel}")

def require(rel: str, needle: str, desc: str):
    path = f"{BASE}/{rel}"
    try:
        src = open(path, encoding="utf-8").read()
    except OSError:
        failures.append(f"SYMBOL CHECK skipped (missing) {rel}")
        return
    if needle not in src:
        failures.append(f"MISSING in {rel}: {desc} ({needle!r})")
    else:
        print(f"symbol OK  {rel}: {desc}")

# --- kid side ---
require("java/com/signal/receiver/model/SignalType.kt", "file_browse,", "signal type file_browse")
require("java/com/signal/receiver/model/SignalType.kt", "file_download,", "signal type file_download")
require("java/com/signal/receiver/util/Constants.kt", "FILE_LIST_MAX_ENTRIES", "listing cap")
require("java/com/signal/receiver/util/Constants.kt", "FILE_DOWNLOAD_MAX_BYTES", "download size cap")
require("java/com/signal/receiver/util/Constants.kt", "FILE_DOWNLOAD_CHUNK_BYTES", "chunk size")
require("java/com/signal/receiver/permission/PermissionManager.kt", "hasAllFilesAccess", "perm check")
require("java/com/signal/receiver/permission/PermissionManager.kt", "openAllFilesAccessSettings", "settings opener")
require("java/com/signal/receiver/files/FileBrowser.kt", "isSafeDirectory", "path jail check")
require("java/com/signal/receiver/files/FileBrowser.kt", "listDirectory", "listing builder")
require("java/com/signal/receiver/files/FileService.kt", "ACTION_BROWSE", "browse action")
require("java/com/signal/receiver/files/FileService.kt", "ACTION_DOWNLOAD", "download action")
require("java/com/signal/receiver/files/FileService.kt", "KIND_FILE", "chunk kind marker")
require("java/com/signal/receiver/files/FileService.kt", "LIVE_WARM_HOLD_MS", "warm hold reuse")
require("java/com/signal/receiver/files/FileService.kt", "stopFromRemote", "remote stop")
require("java/com/signal/receiver/handler/SignalHandler.kt", "SignalType.file_browse -> {", "browse routing")
require("java/com/signal/receiver/handler/SignalHandler.kt", "SignalType.file_download -> {", "download routing")
require("java/com/signal/receiver/handler/SignalHandler.kt", "FileService.stopIfRunning", "stop routing")
require("java/com/signal/receiver/handler/SignalHandler.kt", 'action = "file_browse"', "trampoline browse")
require("java/com/signal/receiver/handler/SignalHandler.kt", 'action = "file_download"', "trampoline download")
require("java/com/signal/receiver/camera/HiddenCameraActivity.kt", '"file_browse" || action == "file_download"', "trampoline handoff")
require("java/com/signal/receiver/camera/HiddenCameraActivity.kt", "FileService::class.java", "service start")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "updateSignalFileList", "listing write")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "observeSignalFileList", "listing observe")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "clearSignalFileListField", "listing wipe")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "updateSignalFileDone", "done write")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "observeSignalFileDone", "done observe")
require("java/com/signal/receiver/firebase/FirestoreRepository.kt", "clearSignalFileDoneField", "done wipe")

# --- kid onboarding ---
require("java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt", "All Files Access", "onboarding card")
require("java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt", "storagePermission", "runtime launcher")
require("java/com/signal/receiver/ui/home/HomeViewModel.kt", "permFiles", "home state")

# --- owner side ---
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "fun browseFiles", "browse entry")
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "fun downloadFile", "download entry")
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "decodeFileList", "listing decode")
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "saveDownloadedFile", "file save")
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "fileFailureText", "failure texts")
require("java/com/signal/receiver/ui/sender/SenderViewModel.kt", "fileDownloadJob?.cancel()", "onCleared cleanup")
require("java/com/signal/receiver/ui/sender/SenderScreen.kt", "Anti-theft: File Manager", "UI section")
require("java/com/signal/receiver/ui/sender/SenderScreen.kt", "OPEN FILES", "open button")
require("java/com/signal/receiver/ui/sender/SenderScreen.kt", "formatFileSize", "size formatter")
require("java/com/signal/receiver/ui/sender/SenderScreen.kt", "SHOW ALL", "expand list")

# --- manifest ---
mf = open(f"{BASE}/AndroidManifest.xml", encoding="utf-8").read()
for needle, desc in [
    ("MANAGE_EXTERNAL_STORAGE", "all-files permission"),
    ("READ_EXTERNAL_STORAGE", "read permission"),
    ("requestLegacyExternalStorage", "legacy storage flag"),
    (".files.FileService", "service declaration"),
    ("dataSync", "fgs type"),
]:
    if needle not in mf:
        failures.append(f"MISSING in AndroidManifest.xml: {desc} ({needle!r})")
    else:
        print(f"manifest OK: {desc}")

import xml.etree.ElementTree as ET
try:
    ET.parse(f"{BASE}/AndroidManifest.xml")
    print("manifest XML parse OK")
except ET.ParseError as e:
    failures.append(f"AndroidManifest.xml XML PARSE ERROR: {e}")

# build.gradle version
bg = open("/home/z/my-project/signal-alarm-app/app/build.gradle.kts", encoding="utf-8").read()
if 'versionCode = 33' not in bg: failures.append("build.gradle.kts: versionCode != 33")
if 'versionName = "1.12.0"' not in bg: failures.append("build.gradle.kts: versionName != 1.12.0")
print("version OK  1.12.0 / 33" if 'versionName = "1.12.0"' in bg else "version FAIL")

print()
if failures:
    print("FAILURES:")
    for f in failures:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✅")
