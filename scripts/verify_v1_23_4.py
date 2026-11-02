#!/usr/bin/env python3
"""v1.23.4 structural verifier.

Owner request this release answers (2026-11-01, Banglish):
  "tumi egulo bad dao. files er sort-by hobe — notungulo prothome ashbe.
   erokom filter korar option rakh."
  — drop the photo-speed options; the FILES browser must sort with the
  NEW ones first, and there must be a filter/sort option for it.

What shipped:
  1. NEWEST is the DEFAULT ordering of the owner's file browser, on both
     sides of the wire:
       - kid side (FileBrowser.listDirectory): dirs first, then NEWEST
         first within each group — so the 500-entry truncation window
         carries the NEWEST entries (the alphabetical window used to drop
         them on big folders);
       - owner side: the received listing is sorted locally, so even an
         OLD kid app (alphabetical wire order) displays newest-first.
  2. A SORT option row in the file browser: NEWEST / OLDEST / NAME /
     LARGEST chips — one tap re-sorts the ALREADY-received listing
     locally (no signal to the kid phone, no re-download).
  3. Directories always form the first block in every mode (a parent can
     navigate folders in a 500-file listing); ties are stable
     (case-insensitive name).
  4. The photo/screenshot pipeline (camera speeds, upload order) is
     UNTOUCHED — the owner explicitly dropped those options.

Run from the repo root: python3 scripts/verify_v1_23_4.py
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


print("== A. Sort model (SenderUiModels) ==")
models = read("app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt")
check("A1 FileSortMode enum exists with 4 modes",
      re.search(r"enum class FileSortMode\(val label: String\) \{\s*"
                r"NEWEST\(\"Newest first\"\),\s*"
                r"OLDEST\(\"Oldest first\"\),\s*"
                r"NAME\(\"Name A-Z\"\),\s*"
                r"LARGEST\(\"Largest first\"\),\s*\}", models) is not None)
check("A2 sortFileEntries: dirs-first block in EVERY mode",
      "compareByDescending<FileEntry> { it.isDir }" in models)
check("A3 NEWEST sorts by lastModified descending (mtime PRIMARY, name tiebreak)",
      re.search(r"FileSortMode\.NEWEST ->\s*"
                r"compareByDescending<FileEntry> \{ it\.lastModified \}\s*"
                r"\.thenBy \{ it\.name\.lowercase\(\) \}", models) is not None)
check("A4 LARGEST sorts by size descending (size PRIMARY)",
      re.search(r"FileSortMode\.LARGEST ->\s*"
                r"compareByDescending<FileEntry> \{ it\.size \}\s*"
                r"\.thenBy \{ it\.name\.lowercase\(\) \}", models) is not None)
check("A4b NAME mode is pure alphabetical (no mtime/size key)",
      re.search(r"FileSortMode\.NAME ->\s*"
                r"compareBy<FileEntry> \{ it\.name\.lowercase\(\) \}\s*"
                r"FileSortMode\.LARGEST", models) is not None)
check("A5 FileBrowserUiState.sortMode defaults to NEWEST",
      re.search(r"val sortMode: FileSortMode = FileSortMode\.NEWEST,", models) is not None)
check("A6 FileEntry still carries lastModified (the sort key)",
      re.search(r"data class FileEntry\([\s\S]*?val lastModified: Long,", models) is not None)

print("== B. Kid side — newest-first truncation window (FileBrowser) ==")
kid = read("app/src/main/java/com/signal/receiver/files/FileBrowser.kt")
check("B1 listDirectory sorts dirs-first then NEWEST first",
      re.search(r"val sorted = children\.sortedWith\(\s*"
                r"compareByDescending<File> \{ it\.isDirectory \}\s*"
                r"\.thenByDescending \{ safeLastModified\(it\) \}\s*\)", kid) is not None)
check("B2 the OLD alphabetical sort is gone",
      "thenBy { it.name.lowercase() }" not in kid)
check("B3 truncation still capped at FILE_LIST_MAX_ENTRIES after the sort",
      "sorted.take(Constants.FILE_LIST_MAX_ENTRIES)" in kid)
check("B4 wire still carries m (lastModified) per entry",
      '.put("m", safeLastModified(f))' in kid)
check("B5 path jail (security) untouched",
      "isSafeDirectory" in kid and "canonical != root && !canonical.startsWith" in kid)

print("== C. ViewModel — local re-sort, no new request ==")
vm = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
check("C1 listing arrival sorts into the chosen mode",
      re.search(r"entries = sortFileEntries\(\s*listing\.entries, _ui\.value\.files\.sortMode,\s*\)", vm) is not None)
check("C2 setFileSort() re-sorts the held entries locally",
      re.search(r"fun setFileSort\(mode: FileSortMode\) \{[\s\S]*?"
                r"entries = sortFileEntries\(f\.entries, mode\),", vm) is not None)
check("C3 setFileSort() sends NO signal (pure local)",
      re.search(r"fun setFileSort[\s\S]{0,600}?sendSignal", vm) is None)
check("C4 same-mode tap is a no-op",
      "if (f.sortMode == mode) return" in vm)
check("C5 browseFiles / browseUp / refreshFiles untouched",
      "fun browseFiles(path: String?)" in vm and
      "fun browseUp()" in vm and
      "fun refreshFiles()" in vm)

print("== D. Owner UI — the SORT option row ==")
ui = read("app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt")
check("D1 SORT chips row rendered from FileSortMode.entries",
      "FileSortMode.entries.forEach { mode ->" in ui and '"SORT:"' in ui)
check("D2 chips call viewModel.setFileSort(mode)",
      "onClick = { viewModel.setFileSort(mode) }" in ui)
check("D3 active chip is visually highlighted",
      "if (selected) Amber.copy(alpha = 0.22f)" in ui)
check("D4 truncated hint says the NEWEST entries were shipped",
      "Showing the newest ${state.files.entries.size}" in ui)
check("D5 item count line names the active mode",
      "state.files.sortMode.label.lowercase()" in ui)
check("D6 file rows still navigate folders / peek media / download",
      "viewModel.browseFiles(e.path)" in ui and "viewModel.peekFile(e)" in ui and
      "viewModel.downloadFile(e)" in ui)
check("D7 UP / REFRESH / CLOSE path bar untouched",
      'Text("UP"' in ui and '"REFRESH"' in ui and '"CLOSE"' in ui)

print("== E. Tests + version ==")
test = read("app/src/test/java/com/signal/receiver/ui/sender/FileSortTest.kt")
check("E1 dirs-first locked for every mode",
      "dirs always first in every mode" in test)
check("E2 newest-first default locked",
      "newest default puts newest files first" in test and
      "newest is the default mode in the UI state" in test)
check("E3 name/oldest/largest + immutability locked",
      "name mode ignores mtime and size" in test and
      "oldest reverses the file order" in test and
      "largest puts the video first" in test and
      "newest ties fall back to name order" in test and
      "sorter never mutates the input" in test)
gradle = read("app/build.gradle.kts")
check("E4 versionCode 120", "versionCode = 120" in gradle)
check("E5 versionName 1.23.4", 'versionName = "1.23.4"' in gradle)

print("== F. Photo pipeline untouched (owner dropped those options) ==")
cam = read("app/src/main/java/com/signal/receiver/camera/CameraService.kt")
shot = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("F1 camera MAX_DIM_PX 1600 unchanged (no size reduction)",
      "private const val MAX_DIM_PX = 1600" in cam)
check("F2 photo MAX_RAW_BYTES 330_000 unchanged",
      "private const val MAX_RAW_BYTES = 330_000" in cam)
check("F3 uploads stay sequential (back first)",
      "backUploadJob?.join()" in cam)
check("F4 screenshot caps unchanged (320 KB / 1280 px)",
      "MAX_RAW_BYTES = 320_000" in shot and "MAX_DIM_PX = 1280" in shot)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL v1.23.4 CHECKS PASSED")
