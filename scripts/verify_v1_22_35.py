#!/usr/bin/env python3
"""Local sanity checks for v1.22.35 (ABSOLUTE-LATEST SDK).

Owner request: "akdom letest sdk te update koro" — both flavors move to
targetSdk/compileSdk 37 (Android 17, stable June 2026), which forces the
AGP 9 toolchain (built-in Kotlin, Gradle 9.8.2, Kotlin 2.4.21 plugins)
and adds the Android 17 local-network permission path.

CI is the only *compiler*, but the full debug builds for BOTH flavors and
the unit tests were run locally on this exact tree (Gradle 9.8.2 + AGP
9.4.0 + JDK 21) before commit: assembleFullDebug, assembleKidDebug,
testFullDebugUnitTest, testKidDebugUnitTest — all BUILD SUCCESSFUL, and
aapt2 badging confirmed targetSdkVersion='37', ACCESS_LOCAL_NETWORK
present, POST_NOTIFICATIONS absent from the kid merge, READ without
maxSdkVersion in the kid merge. This script catches the structural
regressions a lint pass would."""
import os
import re
import subprocess
import sys

APP = "/home/z/my-project/signal-alarm-app/app"
MAIN = f"{APP}/src/main/java/com/signal/receiver"
KID = f"{APP}/src/kid"
GRADLE = f"{APP}/build.gradle.kts"
ROOT = "/home/z/my-project/signal-alarm-app"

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


# 1. brace balance on every touched Kotlin file
for f in [
    f"{MAIN}/permission/PermissionManager.kt",
    f"{MAIN}/ui/home/HomeViewModel.kt",
    f"{MAIN}/ui/onboarding/OnboardingScreen.kt",
    f"{MAIN}/ui/kid/NativePermissionChain.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. build.gradle.kts: version bump + the SDK jump + AGP 9 built-in Kotlin
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 114", "versionCode = 114" in gradle)
check("versionName = 1.22.35", 'versionName = "1.22.35"' in gradle)
check("old version retired", 'versionName = "1.22.34"' not in gradle)
check("compileSdk = 37", re.search(r"compileSdk = 37\b", gradle) is not None)
check("targetSdk = 37 (defaultConfig)", re.search(r"targetSdk = 37\b", gradle) is not None)
check("no targetSdk = 35 left", "targetSdk = 35" not in gradle)
kid_block = re.search(r'create\("kid"\) \{[\s\S]*?\n        \}', gradle)
check("kid flavor exists", kid_block is not None)
check("kid flavor has NO targetSdk override (ships 37 like full)",
      kid_block is not None and "targetSdk =" not in kid_block.group(0))
check("no targetSdk = 28 left anywhere", "targetSdk = 28" not in gradle)
check("kotlin-android plugin removed from app build script",
      "libs.plugins.kotlin.android" not in gradle)
check("old android.kotlinOptions DSL gone (AGP 9 built-in Kotlin)",
      re.search(r"^\s*kotlinOptions \{", gradle, re.M) is None)
check("new kotlin{compilerOptions{}} block present",
      re.search(r"kotlin \{\s*\n\s*compilerOptions \{", gradle) is not None)
check("opt-in flags carried into the new DSL",
      "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api" in gradle)
check("lint: SDK-age disables removed (target is current now)",
      'disable += "Expired' not in gradle and 'disable += "Expiring' not in gradle)

# 3. toolchain: catalog + wrapper + root script + gradle.properties
toml = open(f"{ROOT}/gradle/libs.versions.toml", encoding="utf-8").read()
check("toml: agp = 9.4.0", 'agp = "9.4.0"' in toml)
check("toml: kotlin = 2.4.21", 'kotlin = "2.4.21"' in toml)
check("toml: serializationPlugin = 2.4.21", 'serializationPlugin = "2.4.21"' in toml)
check("toml: google-services = 4.5.0", 'googleServices = "4.5.0"' in toml)
check("toml: crashlytics plugin = 3.0.8", 'version = "3.0.8"' in toml)
check("toml: kotlin-android alias deleted",
      'kotlin-android = ' not in toml)
wrapper = open(f"{ROOT}/gradle/wrapper/gradle-wrapper.properties", encoding="utf-8").read()
check("wrapper: gradle-9.8.2", "gradle-9.8.2-bin.zip" in wrapper)
rootb = open(f"{ROOT}/build.gradle.kts", encoding="utf-8").read()
check("root: kotlin-android apply-false removed",
      "libs.plugins.kotlin.android" not in rootb)
props = open(f"{ROOT}/gradle.properties", encoding="utf-8").read()
check("gradle.properties: AGP-9-removed buildconfig flag gone",
      "android.defaults.buildfeatures.buildconfig=true" not in props)

# 4. manifests: local-network declared (main) + kid overlay invariants
manifest = open(f"{APP}/src/main/AndroidManifest.xml", encoding="utf-8").read()
check("main manifest declares ACCESS_LOCAL_NETWORK",
      'android:name="android.permission.ACCESS_LOCAL_NETWORK"' in manifest)
kid_manifest = f"{KID}/AndroidManifest.xml"
km = open(kid_manifest, encoding="utf-8").read()
check("kid overlay still strips POST_NOTIFICATIONS",
      'android:name="android.permission.POST_NOTIFICATIONS"' in km and
      'tools:node="remove"' in km)
check("kid overlay still re-declares READ via replace (no maxSdkVersion)",
      re.search(
          r'<uses-permission\s+android:name="android\.permission\.READ_EXTERNAL_STORAGE"\s+'
          r'tools:node="replace"\s*/>', km) is not None)

# 5. chain: the new local_network step
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("chain: KEY_LOCAL_NETWORK constant present",
      'private const val KEY_LOCAL_NETWORK = "local_network"' in chain)
check("chain: local_network step (runtime, optional, BAKLAVA-gated)",
      re.search(
          r'key = KEY_LOCAL_NETWORK,\s*\n\s*isRuntime = true,\s*\n\s*optional = true,\s*\n'
          r'\s*check = \{\s*\n\s*Build\.VERSION\.SDK_INT < Build\.VERSION_CODES\.BAKLAVA \|\|\s*\n'
          r'\s*it\.hasLocalNetworkPermission\(\)\s*\n\s*\},\s*\n'
          r'\s*runtimePermissions = listOf\(\s*\n\s*Manifest\.permission\.ACCESS_LOCAL_NETWORK,\s*\n\s*\),',
          chain) is not None)
calls_pos = chain.find('key = "calls_sms"')
local_pos = chain.find('key = KEY_LOCAL_NETWORK')
storage_pos = chain.find('key = "storage_files"')
check("chain: local_network sits between calls_sms and storage_files",
      0 < calls_pos < local_pos < storage_pos)

# 6. PermissionManager: the truth source
pm = open(f"{MAIN}/permission/PermissionManager.kt", encoding="utf-8").read()
check("pm: hasLocalNetworkPermission (BAKLAVA gate + ACCESS_LOCAL_NETWORK)",
      re.search(
          r"fun hasLocalNetworkPermission\(\): Boolean \{\s*\n"
          r"\s*if \(Build\.VERSION\.SDK_INT < Build\.VERSION_CODES\.BAKLAVA\) return true\s*\n"
          r"\s*return context\.checkSelfPermission\(android\.Manifest\.permission\.ACCESS_LOCAL_NETWORK\) ==",
          pm) is not None)

# 7. HomeViewModel: state field wired in both compute sites, never critical
hv = open(f"{MAIN}/ui/home/HomeViewModel.kt", encoding="utf-8").read()
check("hv: permLocalNetwork state field declared", "val permLocalNetwork: Boolean = false," in hv)
check("hv: permLocalNetwork computed in init AND refresh",
      hv.count("permLocalNetwork = app.permissionManager.hasLocalNetworkPermission(),") == 2)
check("hv: permLocalNetwork NOT counted in allCritical",
      "permLocalNetwork" not in hv.split("val allCritical")[1].split("\n")[0])

# 8. onboarding: card 5.5 (shared, Android 17+ gated) + launcher + request
ob = open(f"{MAIN}/ui/onboarding/OnboardingScreen.kt", encoding="utf-8").read()
check("onboarding: localNetworkPermission launcher present",
      "val localNetworkPermission = rememberLauncherForActivityResult(" in ob)
check("onboarding: card 5.5 gated on CINNAMON_BUN (API 37)",
      re.search(
          r"if \(Build\.VERSION\.SDK_INT >= Build\.VERSION_CODES\.CINNAMON_BUN\) \{\s*\n"
          r"\s*OnboardingCard\(\s*\n\s*title = \"5\.5 Local Network",
          ob) is not None)
check("onboarding: card 5.5 requests ACCESS_LOCAL_NETWORK",
      "arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK)" in ob)

# 9. CI: Java 21
ci = open(f"{ROOT}/.github/workflows/build.yml", encoding="utf-8").read()
check("CI runs on Java 21", "java-version: '21'" in ci)

# 10. ADB silent-grant scripts carry the new permission
for s in ["scripts/adb_silent_grant.sh", "scripts/adb_silent_grant.ps1"]:
    body = open(f"{ROOT}/{s}", encoding="utf-8").read()
    check(f"{s}: grants ACCESS_LOCAL_NETWORK",
          "android.permission.ACCESS_LOCAL_NETWORK" in body)

# 11. docs updated
sp = open(f"{ROOT}/docs/SILENT_PERMISSIONS.md", encoding="utf-8").read()
check("SILENT_PERMISSIONS: kid ships targetSdk = 37", "targetSdk = 37" in sp)
lim = open(f"{ROOT}/docs/LIMITATIONS.md", encoding="utf-8").read()
check("LIMITATIONS: OTP 3h delay documented (section 18)",
      "## 18. Android 17 / targetSdk 37" in lim and "three hours" in lim)

# 12. no stray placeholders in the touched docs/code
for f in [f"{ROOT}/docs/SILENT_PERMISSIONS.md", f"{ROOT}/docs/LIMITATIONS.md"]:
    body = open(f, encoding="utf-8").read()
    check(f"no TODO/XXX placeholders: {f.split('/')[-1]}",
          not re.search(r"TODO|XXX|待补充", body))

# 13. informational: git dirty scope (uncommitted work sits on top of an
# older HEAD — same situation v1.22.34's script documented)
try:
    out = subprocess.run(["git", "-C", ROOT, "status", "--porcelain"],
                         capture_output=True, text=True, timeout=20).stdout
    changed = [l for l in out.splitlines() if l.strip()]
    print(f"INFO git dirty files: {len(changed)}")
    for l in changed[:25]:
        print(f"     {l}")
except Exception as e:  # noqa: BLE001
    print(f"INFO git status unavailable: {e}")

print()
if failures:
    print(f"FAILED: {len(failures)} check(s):")
    for f in failures:
        print(f"  - {f}")
    sys.exit(1)
print("ALL v1.22.35 CHECKS PASSED")
