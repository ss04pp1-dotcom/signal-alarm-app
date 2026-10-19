#!/usr/bin/env python3
"""v1.16.0 pre-flight checker — PHOTO PEEK.

Walks every touched Kotlin file and asserts the new symbols exist, the
new wiring is present on BOTH sides (kid routing + owner UI), and the
old v1.15.2 behavior is untouched. Exits non-zero on the first miss.
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"

CHECKS = [
    # (file, [(pattern, kind, description)]) kind: sym=must exist, abs=must NOT exist
    ("files/FileBrowser.kt", [
        (r"fun isImageFileName\(name: String\): Boolean", "sym", "shared image-name helper"),
        (r"IMAGE_EXTENSIONS = setOf\(\"jpg\", \"jpeg\", \"png\", \"webp\", \"bmp\", \"gif\"\)", "sym", "conservative extension list"),
    ]),
    ("model/SignalType.kt", [
        (r"\bfile_peek,", "sym", "new signal type file_peek"),
    ]),
    ("handler/SignalHandler.kt", [
        (r"SignalType\.file_peek -> \{", "sym", "handler branch"),
        (r"action = \"file_peek\"", "sym", "trampoline action string"),
        (r"\"file_peek_launch_failed\"", "sym", "launch-failure reason"),
    ]),
    ("camera/HiddenCameraActivity.kt", [
        (r"action == \"file_peek\"", "sym", "trampoline accepts file_peek"),
        (r"FileService\.ACTION_PEEK", "sym", "maps to ACTION_PEEK"),
    ]),
    ("files/FileService.kt", [
        (r"const val ACTION_PEEK = \"peek\"", "sym", "peek action constant"),
        (r"action == ACTION_PEEK", "sym", "service routes peek"),
        (r"private suspend fun runPeek\(", "sym", "runPeek implementation"),
        (r"private fun compressPreview\(", "sym", "compressPreview implementation"),
        (r"\"image_unsupported\"", "sym", "non-image reason"),
        (r"\"image_decode_failed\"", "sym", "decode-failure reason"),
        (r"Constants\.FILE_PEEK_MAX_DIM_PX", "sym", "dim constant used"),
        (r"Constants\.FILE_PEEK_MAX_BYTES", "sym", "byte cap used"),
        (r"inSampleSize", "sym", "memory-safe decode"),
        (r"updateSignalFileDone", "sym", "done marker reused"),
    ]),
    ("util/Constants.kt", [
        (r"FILE_PEEK_MAX_DIM_PX = 1080", "sym", "peek dim constant"),
        (r"FILE_PEEK_MAX_BYTES = 480 \* 1024", "sym", "peek byte cap constant"),
        (r"FILE_DOWNLOAD_MAX_BYTES = 20L \* 1024 \* 1024", "sym", "download cap unchanged"),
    ]),
    ("ui/sender/SenderViewModel.kt", [
        (r"data class FilePeekUiState\(", "sym", "peek UI state class"),
        (r"val filePeek: FilePeekUiState = FilePeekUiState\(\)", "sym", "state wired into SenderUiState"),
        (r"fun peekFile\(entry: FileEntry\)", "sym", "peekFile entry point"),
        (r"private fun collectPeekChunks\(", "sym", "peek collector"),
        (r"fun cancelFilePeek\(\)", "sym", "cancel"),
        (r"fun clearFilePeekViewer\(\)", "sym", "viewer dismiss"),
        (r"fun downloadPeekedFile\(\)", "sym", "save-full-copy bridge"),
        (r"SignalType\.file_peek,", "sym", "owner sends file_peek"),
        (r"private var lastPeekedEntry", "sym", "remembered entry for SAVE"),
        (r"import com.signal.receiver.files.FileBrowser", "sym", "FileBrowser import"),
        (r"\"image_unsupported\"", "sym", "owner-side failure text"),
        (r"90_000L", "sym", "peek timeout 90 s"),
    ]),
    ("ui/sender/SenderScreen.kt", [
        (r"val isPhoto = !e\.isDir && FileBrowser\.isImageFileName\(e\.name\)", "sym", "row photo detection"),
        (r"viewModel\.peekFile\(e\)", "sym", "row tap opens peek"),
        (r"viewModel\.downloadFile\(e\)", "sym", "non-photo rows still download"),
        (r"state\.filePeek", "sym", "viewer reads peek state"),
        (r"viewModel\.downloadPeekedFile\(\)", "sym", "SAVE FULL COPY button wired"),
        (r"viewModel\.cancelFilePeek\(\)", "sym", "CANCEL wired"),
        (r"viewModel\.clearFilePeekViewer\(\)", "sym", "CLOSE wired"),
        (r"\"VIEW\",", "sym", "VIEW chip on photo rows"),
        (r"import com.signal.receiver.files.FileBrowser", "sym", "FileBrowser import"),
        (r"Tap a photo to VIEW", "sym", "card description updated"),
    ]),
]

# Build config guards
GRADLE = (ROOT / "app" / "build.gradle.kts").read_text()
for pat, desc in [
    (r"versionCode = 39", "versionCode 39"),
    (r'versionName = "1.16.0"', "versionName 1.16.0"),
]:
    if not re.search(pat, GRADLE):
        print(f"MISS build.gradle.kts: {desc} ({pat})")
        sys.exit(1)
print("OK   build.gradle.kts: 39 / 1.16.0")

failures = 0
for rel, checks in CHECKS:
    path = APP / rel
    text = path.read_text()
    for pat, kind, desc in checks:
        found = re.search(pat, text) is not None
        ok = (kind == "sym" and found) or (kind == "abs" and not found)
        tag = "OK  " if ok else "MISS"
        if not ok:
            failures += 1
        print(f"{tag} {rel}: {desc}")

# Old-pattern removals: none required this release (purely additive), but the
# download card text must be the UPDATED one, not the old one.
screen = (APP / "ui" / "sender" / "SenderScreen.kt").read_text()
if "any file up to \n20 MB can be downloaded" in screen:
    print("MISS SenderScreen: old FILES card text still present")
    failures += 1
else:
    print("OK   SenderScreen: old card text replaced")

if failures:
    print(f"\n{failures} failure(s)")
    sys.exit(1)

# Kotlin syntax gate: kotlinc not available in CI env; rely on the Gradle
# build in the workflow. But node --check the JS? No JS touched this release.
print("\nAll v1.16.0 checks passed")
