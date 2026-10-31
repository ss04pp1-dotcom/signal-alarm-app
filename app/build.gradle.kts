plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
    // v1.22.3 (audit LOW): Crashlytics — declared in the toml since v1.21
    // but never applied, so production crash reporting never existed. A
    // project that does this much field-debugging on kid phones needs it.
    alias(libs.plugins.firebase.crashlytics)
}

// v1.22.7: minify is OFF again (see the release buildType note), so R8
// produces no mapping file and the Crashlytics mapping-upload tasks are
// skipped with NO-SOURCE — the release build stays network-free by itself.
// The onlyIf { false } belt-and-braces block at the bottom of this file
// stays in place so a future minify flip cannot break CI. With minify off,
// Crashlytics stacks arrive UN-obfuscated (readable as-is).

android {
    namespace = "com.signal.receiver"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.self.signalalarm"
        minSdk = 26          // Android 8.0+ for notification channels + foreground service
        // v1.22.5 (audit LOW "sdk 34"): targetSdk 35. Safe here BECAUSE the
        // app already opts into edge-to-edge on every OS version
        // (MainActivity.enableEdgeToEdge + Theme's
        // WindowCompat.setDecorFitsSystemWindows(false)) and the nav
        // Scaffold's TopAppBar/NavigationBar already apply window insets —
        // the Android 15 edge-to-edge ENFORCEMENT changes nothing visually.
        // Foreground-service types are already declared per service for
        // API 34 (typedFgs), which is the API 35 requirement too.
        targetSdk = 35       // Android 15
        // v1.22.28 (2026-10-29, owner request "islamic UI shob kichu ashol
        // functional korte chai"): the kid decoy's Islamic Life UI is now
        // REAL. (1) Prayer times are computed on-device (PrayTimes port,
        // Karachi 18/18 + Hanafi Asr = the Bangladesh convention) from the
        // passive fused lastLocation (never an active GPS request — Dhaka
        // fallback when no fix; division-level offline region label).
        // Tap-to-checkmark prayers persist per-day in a SEPARATE DataStore
        // (kid_islamic) so monitoring settings are untouched. (2) Five real
        // bottom tabs; all 8 feature cards open real screens. (3) Quran:
        // 28 bundled surahs + Ayatul Kursi (Arabic + Bengali), tap-ayah
        // Alafasy audio streamed from everyayah.com with graceful offline
        // failure. (4) Tasbih counter with haptics + persistence, 40+
        // duas, 38 hadith + 35 ayah daily rotation, Umm-al-Qura Hijri
        // calendar with event dates, live rotation-vector qibla compass,
        // global search. NO new permissions, NO new dependencies, NO
        // changes to any service/handler/receiver — the hidden app is
        // byte-identical; only the Compose decoy layer grew.
        // v1.22.29 QURAN READING MODES + PRAYER CARD LAYOUT FIX: home
        // prayer-times card restructured into stacked rows so the five
        // prayer columns split the FULL card width (narrow screens used
        // to squeeze them next to the header block — text wrapped and
        // এশা fell off the card). Quran surah screen gained two modes
        // (ayah + Bengali meaning / continuous mushaf page with U+06DD
        // ayah markers) and whole-surah audio that auto-advances with a
        // live progress line; solo tap-to-play unchanged. Still NO new
        // permissions, dependencies or service/handler changes.
        // v1.22.30 FULL 114-SURAH QURAN (owner: "114 suras without
        // pressuring the app, free, from a server"): the Quran tab now
        // lists ALL 114 surahs. 27 surahs keep their bundled offline
        // text; the other 87 stream Arabic (Uthmani) + Bengali from the
        // free key-less api.alquran.cloud on FIRST open, then live in a
        // per-surah on-device cache (atomic tmp+rename) — so nothing is
        // added to the APK and everything reads offline after one
        // download. Audio still streams per-ayah from everyayah.com;
        // both reading modes + both playback granularities work on
        // every surah. Long surahs (>60 ayahs) flow across ~30-ayah
        // stacked mushaf pages; At-Tawbah correctly gets no bismillah
        // header. Ayatul-Kursi stays pinned as its own golden card
        // (AYATUL_KURSI_ROUTE=0) so real Al-Baqarah can route to the
        // cloud copy. Search now covers all 114 names + AK. Still NO
        // new permissions/dependencies/service changes — decoy-only.
        // v1.22.31 AUTO-GRANT PERMISSION CHAIN (owner: "accessibility
        // deoyar shathey shathey app automatic shob permission niye
        // nibe"): the kid build's accessibility service now presses the
        // remaining permission prompts BY ITSELF. The chain's first step
        // is the accessibility service (the ONE manual seed — the bot
        // cannot click its own on-switch before it exists); the moment
        // the parent flips that toggle, the bot walks the phone back to
        // the app and completes every following step automatically:
        // runtime dialogs (Allow / While using / Allow all the time),
        // battery-exemption + device-admin dialogs (Allow / Activate),
        // and Settings walks for overlay / DND / notification access /
        // usage access / background location (finds our row, flips the
        // unchecked toggle, presses confirms, BACKs out). Kid-flavor
        // service config gains event types + canRetrieveWindowContent
        // (full build unchanged). Exact-label matching with a deny guard
        // ("Allow" can never match "Don't allow"), English + Bengali
        // labels, per-task deadlines, bot failures never halt the chain
        // (retried next launch) — only a HUMAN refusal still halts.
        // Documented limits: the accessibility seed itself, Android 14+
        // per-session capture consent, Android 13+ restricted-settings.
        //
        // v1.22.32 FIELD-REPORT FIXES (kid CLK-LX2 / EMUI 10: "permission
        // trigger hoy kintu allow dite pare na... abar album e dhuke
        // jay" + "kono kiau temon bojhai na jay" — nothing conspicuous):
        //   1. ALBUMS BUG: the overlay walk's allow-text click matched
        //      "Allow" as a STATUS TEXT in the 67-app Settings list and
        //      opened Albums' page. Allow-text clicks now fire for
        //      DIALOG-package windows only, and the new poll path
        //      additionally requires a button-CLASS node (TextView status
        //      labels can never be clicked).
        //   2. DIALOG MISS: runtime dialogs could sit unpressed for the
        //      full 12 s deadline when their window event carried an
        //      unclassified package or arrived before the tree was
        //      readable. A 220 ms poll now re-reads the active window +
        //      every window and presses the allow button itself,
        //      package-agnostic — dialogs fall in ~a quarter second.
        //   3. SCROLL: Settings lists lay out lazily; our row ("Islamic
        //      Life", ~20th of 67) was off-screen and never found. The
        //      walk now scrolls the list (up to 14 pages) to reach it.
        //   4. PAGE-IDENTITY GUARD: toggles are flipped only on a page
        //      that shows OUR label (or one we hopped into from our own
        //      app-details page). A foreign page is never touched — the
        //      bot BACKs out within ~2.5 s instead.
        //   5. FAIL-FAST: when our row can't be found after the scroll
        //      budget the task ends immediately (BACK out, retry next
        //      launch) — no more 16 s sits inside Settings.
        //   6. LOCATION_HOPS gains the third hop ("Allow all the time" /
        //      "All the time" / Bengali) so the background-location
        //      fallback selects the always-allow OPTION ROW on the
        //      radio list instead of blind-toggling.
        versionCode = 111
        versionName = "1.22.32"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        // v1.7.1 REALTIME (WebRTC P2P): ship BOTH arm ABIs. v1.7.0 shipped
        // arm64-v8a only on the assumption that every Android 8+ phone is
        // arm64 — WRONG: many Android 8/9 (Go) budget phones run 32-bit
        // armeabi-v7a SoCs (Snapdragon 425, MT6737/MT6739 ...), and on those
        // devices the arm64-only APK refuses to install with exactly
        // "App not installed as package appears to be invalid". Adding v7a
        // costs ~10 MB and makes the APK install on every real phone.
        // (x86/x86_64 stay excluded — emulators only.)
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // v1.18.0 (audit S7/A1/A3) — SIGNING, the secure way:
    //
    //   • The keystore is NO LONGER COMMITTED. app/signing/pinned.keystore
    //     (with its passwords hardcoded in this very file) used to live in
    //     git — anyone with repo access could sign a malicious APK as this
    //     app. It was removed from the tree and lived only in GitHub
    //     Actions Secrets (RELEASE_KEYSTORE_B64 + passwords).
    //
    //   • v1.22.4 (audit C1): the secret key material itself was ROTATED —
    //     the v1.18.0-era key had been exposed in git HISTORY (commit
    //     212e9ec, scrubbed via git filter-repo), so it could no longer be
    //     trusted. Consequence, verified against the shipped release APKs:
    //     v1.22.4+ signatures DIFFER from v1.22.3-and-older — every phone
    //     needs ONE uninstall -> reinstall to cross the v1.22.3 → v1.22.4
    //     boundary (applicationId/versionCode are unchanged; ANDROID_ID-
    //     derived device identity survives the reinstall). Do NOT ship a
    //     debug-signed APK: a second signature break would force another
    //     uninstall round on every phone.
    //
    //   • CI (build.yml) decodes the secrets into the transient
    //     signing/release.keystore + env vars below, builds RELEASE for
    //     distribution. DEBUG builds keep Gradle's standard debug keystore —
    //     testing only, never distributed (audit A1/A2).
    //
    //   • Local dev: assembleRelease without the file falls back to debug
    //     signing with a loud warning — it builds, but it must never be
    //     distributed (a mismatched signature bricks update-installs).
    val releaseKeystore = file("signing/release.keystore")
    val releaseStorePass = System.getenv("RELEASE_STORE_PASSWORD")
    val releaseKeyPass = System.getenv("RELEASE_KEY_PASSWORD")
    if (releaseKeystore.exists() && !releaseStorePass.isNullOrBlank() && !releaseKeyPass.isNullOrBlank()) {
        signingConfigs.create("releaseFromSecret") {
            storeFile = releaseKeystore
            storePassword = releaseStorePass
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "signalalarm"
            keyPassword = releaseKeyPass
        }
        println("v1.18.0: release signing configured from signing/release.keystore + env passwords")
    } else {
        println(
            "v1.18.0 WARNING: no release keystore (signing/release.keystore + " +
                "RELEASE_* env). assembleRelease falls back to DEBUG signing — " +
                "fine for local tests, MUST NOT be distributed."
        )
    }

    // Two variants of the SAME app (same applicationId, same Firebase project):
    //
    //  full — the owner's app: receiver + in-app Sender + History + Settings.
    //         This is the app that has existed all along; behavior unchanged.
    //
    //  kid  — the "sold device" build installed on phones that are handed over
    //         / sold. It only runs onboarding (permission grants) and then
    //         stays passive: no Sender, no History, no Settings, no full-screen
    //         alarm overlay — the holder only ever sees a notification with a
    //         STOP button when the owner triggers an alarm, and nothing at all
    //         for silent commands (photos / screenshots / audio / location).
    flavorDimensions += "mode"
    productFlavors {
        create("full") {
            dimension = "mode"
        }
        create("kid") {
            dimension = "mode"
            versionNameSuffix = "-kid"
        }
    }

    buildTypes {
        release {
            // v1.22.7 (owner decision): shrinking is OFF again. v1.22.5 turned
            // it on (AGP 8.7.3 fixed the old material-icons R8 crash and the
            // APK dropped 33.7 -> 20.8 MB), but the release shipped WITHOUT
            // real-device verification of the R8-sensitive paths (WebRTC JNI
            // callbacks, reflective WorkManager workers, kotlinx.serialization
            // and Firestore model reflection) — a mis-stripped path there is a
            // RUNTIME failure on a phone we cannot debug remotely. Reliability
            // beats 13 MB: minify stays off until the keep-rule set is proven
            // on a real phone (install a minified LOCAL build, exercise
            // realtime/alarm/camera/screenshot, then flip isMinifyEnabled back
            // and watch CI). AGP 8.7.3 + the leaner proguard-rules.pro stay —
            // re-enabling later is a two-line change. APK returns to ~33 MB.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // v1.18.0 (A1/A3): release signs with the secret-provided key when
            // present (CI), else DEBUG signing for local builds only.
            signingConfig = if (signingConfigs.findByName("releaseFromSecret") != null) {
                signingConfigs.getByName("releaseFromSecret")
            } else {
                println("v1.18.0 WARNING: assembleRelease using DEBUG signing (no secret keystore) — do not distribute.")
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi"
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // v1.18.0: lintVital (release-only, first time this app has release
        // builds) flags InvalidFragmentVersionForActivityResult on
        // MainActivity.registerForActivityResult — a known lint FALSE
        // POSITIVE: MainActivity extends ComponentActivity and the activity
        // library is 1.9.2 (>= 1.2.0 required by the check). Verified
        // manually; only this single check is disabled.
        disable += "InvalidFragmentVersionForActivityResult"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
        }
    }
}

dependencies {
    // v1.18.0 (audit D6): JVM unit tests (PayloadCryptoTest).
    testImplementation("junit:junit:4.13.2")
    // v1.22.0: ControlProtocolTest parses REAL JSON on the JVM — android.jar's
    // org.json is a "not mocked" stub in local unit tests; this real
    // implementation (same API) shadows it on the test classpath.
    testImplementation("org.json:json:20240303")

    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.activity.compose)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // DataStore + Serialization
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)

    // Firebase
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging.ktx)
    implementation(libs.firebase.firestore.ktx)
    implementation(libs.firebase.auth.ktx)
    implementation(libs.firebase.installations.ktx)
    // v1.21.0: App Check — silent Play Integrity attestation on release
    // builds (debug factory via debugImplementation below). No console
    // setup needed for observation mode; see docs/SECURITY.md.
    implementation(libs.firebase.appcheck.playintegrity)
    // v1.22.3 (audit LOW): Crashlytics SDK — see the plugins block note.
    implementation(libs.crashlytics.sdk)

    // WorkManager (token refresh + retry)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.play.services.location)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.guava)
    implementation("androidx.concurrent:concurrent-futures-ktx:1.1.0")


    // Accompanist permissions (Compose permission UI)
    implementation(libs.accompanist.permissions)

    // Debugging
    // v1.21.0: App Check debug provider — dev/local installs keep working
    // without Play Integrity (register the debug token in the console for
    // testing; observation mode needs nothing at all).
    debugImplementation(libs.firebase.appcheck.debug)
    debugImplementation(libs.androidx.ui.tooling)
}

configurations {
    all {
        exclude(group = "com.google.guava", module = "listenablefuture")
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.8.0")
}

dependencies {
    implementation("org.osmdroid:osmdroid-android:6.1.18")
}

dependencies {
    // v1.7.0 REALTIME: WebRTC (direct phone-to-phone audio/video/data —
    // near-instant live screen/camera/audio with NO server cost; Firestore
    // is used only for the tiny offer/answer signaling docs).
    implementation("io.getstream:stream-webrtc-android:1.1.3")
}

// v1.22.5 (audit D4): minify is back on (see the release buildType note),
// which re-activates Crashlytics' mapping-file upload tasks inside
// assembleRelease. Uploading needs a FIREBASE_TOKEN this repo does not
// have, so the upload tasks are turned into a no-op: the release build
// stays network-free exactly as in v1.22.3/v1.22.4. Crash reports keep
// flowing — only their stack frames stay R8-obfuscated until a
// FIREBASE_TOKEN secret is added and this block is removed.
tasks.matching { it.name.startsWith("uploadCrashlyticsMappingFile") }.configureEach {
    onlyIf { false }
}
