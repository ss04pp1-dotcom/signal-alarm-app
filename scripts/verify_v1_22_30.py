#!/usr/bin/env python3
"""Local sanity checks for v1.22.30 (full 114-surah Quran) — CI is the
only compiler, so this catches the structural mistakes a lint pass would:
brace balance, index integrity, key invariants, no stale references."""
import re
import sys

BASE = "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/ui/kid/islamic"
TESTS = "/home/z/my-project/signal-alarm-app/app/src/test/java/com/signal/receiver/ui/kid/islamic"
GRADLE = "/home/z/my-project/signal-alarm-app/app/build.gradle.kts"

failures = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path):
    src = open(path, encoding="utf-8").read()
    # strip line comments, block comments and string literals (rough but
    # effective for these hand-written files)
    src = re.sub(r'"""[\s\S]*?"""', '""', src)
    src = re.sub(r'"(?:\\.|[^"\\])*"', '""', src)
    src = re.sub(r"//[^\n]*", "", src)
    src = re.sub(r"/\*[\s\S]*?\*/", "", src)
    return (src.count("{") == src.count("}") and
            src.count("(") == src.count(")") and
            src.count("[") == src.count("]"))


# 1. brace balance on every touched file
for f in [
    f"{BASE}/data/SurahIndex.kt",
    f"{BASE}/data/QuranCloudSource.kt",
    f"{BASE}/data/QuranModel.kt",
    f"{BASE}/screens/QuranScreens.kt",
    f"{BASE}/screens/NamazMoreScreens.kt",
    f"{TESTS}/SurahIndexCloudTest.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. SurahIndex.kt integrity
idx = open(f"{BASE}/data/SurahIndex.kt", encoding="utf-8").read()
entries = re.findall(r"SurahIndexEntry\((\d+),", idx)
nums = [int(n) for n in entries]
check("index has 114 entries", len(nums) == 114, f"got {len(nums)}")
check("index numbers are 1..114 in order", nums == list(range(1, 115)))
counts = [int(c) for c in re.findall(r"SurahIndexEntry\(\d+, \"[^\"]*\", \"[^\"]*\", \"[^\"]*\", (\d+),", idx)]
check("ayah counts sum to 6236", sum(counts) == 6236, f"got {sum(counts)}")
bundled_count = len(re.findall(r", true\),", idx))
check("bundled flags count 27", bundled_count == 27, f"got {bundled_count}")

# 3. QuranScreens.kt invariants
qs = open(f"{BASE}/screens/QuranScreens.kt", encoding="utf-8").read()
check("QuranScreens: AK route used", "AYATUL_KURSI_ROUTE" in qs)
check("QuranScreens: cloud loading wired", "QuranCloudSource.loadSurah" in qs)
check("QuranScreens: retry re-triggers load", "retryKey" in qs)
check("QuranScreens: mushaf paging used", "mushafPages()" in qs)
check("QuranScreens: At-Tawbah bismillah exception", "surah.number != 9" in qs)
check("QuranScreens: AyahCard uses data number", "surahNumber = surah.number" in qs)
check("QuranScreens: no stale findSurah/quranSurahs refs",
      "findSurah(" not in qs and "quranSurahs" not in qs)
check("QuranScreens: search field present", "SearchField(" in qs)
check("QuranScreens: DownloadDone + CloudDownload icons",
      "DownloadDone" in qs and "CloudDownload" in qs)

# 4. QuranModel.kt helpers
qm = open(f"{BASE}/data/QuranModel.kt", encoding="utf-8").read()
check("QuranModel: AYATUL_KURSI_ROUTE = 0", "const val AYATUL_KURSI_ROUTE = 0" in qm)
check("QuranModel: isAyatulKursi + findAyatulKursi + bundledSurah",
      "fun QuranSurah.isAyatulKursi" in qm and "fun findAyatulKursi" in qm and
      "fun bundledSurah" in qm)

# 5. QuranCloudSource.kt invariants
cs = open(f"{BASE}/data/QuranCloudSource.kt", encoding="utf-8").read()
check("Cloud: alquran.cloud editions URL",
      "quran-uthmani,bn.bengali" in cs and "api.alquran.cloud" in cs)
check("Cloud: BOM strip", "\\uFEFF" in cs)
check("Cloud: ayah-1 bismillah strip (live-API codepoints)",
      "stripLeadingBismillah" in cs and "\\u0671" in cs and "entry.number != 1" in cs)
check("Cloud: atomic cache write", ".tmp" in cs and "renameTo" in cs)
check("Cloud: IO dispatcher", "Dispatchers.IO" in cs)
check("Cloud: no okhttp/retrofit imports", "okhttp" not in cs and "retrofit" not in cs)

# 6. search integration
nm = open(f"{BASE}/screens/NamazMoreScreens.kt", encoding="utf-8").read()
check("SearchScreen: full index searched", "data.surahIndex.filter" in nm)
check("SearchScreen: AK routed via AYATUL_KURSI_ROUTE", "AYATUL_KURSI_ROUTE" in nm)

# 7. version bump
g = open(GRADLE, encoding="utf-8").read()
check("gradle versionCode 109", "versionCode = 109" in g)
check("gradle versionName 1.22.30", 'versionName = "1.22.30"' in g)

# 8. hidden stack untouched (paranoia): no service/handler file mentions quran cloud
for f in ["handler/SignalHandler.kt", "alarm/AlarmService.kt", "realtime/RealtimeService.kt"]:
    p = f"/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/{f}"
    src = open(p, encoding="utf-8").read()
    check(f"untouched: {f}", "QuranCloudSource" not in src and "surahIndex" not in src)

print()
if failures:
    print(f"{len(failures)} FAILURE(S): {failures}")
    sys.exit(1)
print("ALL SANITY CHECKS PASSED")
