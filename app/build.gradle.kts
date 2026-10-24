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

// v1.22.3: minify was off until v1.22.5, so R8 produced no mapping file
// and the Crashlytics mapping-upload tasks were skipped with NO-SOURCE
// (the release build stayed network-free). v1.22.5 turns minify ON, which
// re-activates those upload tasks — but the repo has NO FIREBASE_TOKEN
// secret, so an upload attempt would fail the release build. The tasks are
// disabled below: Crashlytics still receives crash reports, just with
// R8-obfuscated (un-symbolicated) stacks. To get symbolicated stacks, add
// a FIREBASE_TOKEN secret and remove the onlyIf { false } block.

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
        versionCode = 85
        versionName = "1.22.6"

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
    //     app. It is removed from the tree; the SAME key material now lives
    //     only in GitHub Actions Secrets (RELEASE_KEYSTORE_B64 + passwords)
    //     so the APK signature is UNCHANGED — updates still install over
    //     v1.17.4, and ANDROID_ID-derived device identity survives.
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
            // v1.22.5 (audit D4 + LOW "minify off / 43 MB"): shrinking is
            // BACK ON. The v1.18.0 blocker — R8 (AGP 8.5.2) failing to read
            // material-icons-extended's classes.jar
            // ("Could not read file … DashboardCustomizeKt.class") — is
            // resolved by the AGP 8.7.3 / R8 bump that ships with this
            // change (Gradle 8.10.2 was needed for AGP 8.7.x). The blanket
            // Compose keep rule that would have re-shipped the whole icon
            // pack was lifted from proguard-rules.pro, so R8 now strips the
            // thousands of unused material icons — the APK shrinks from
            // ~43 MB to a fraction of it. JNI-reflective code paths
            // (org.webrtc), reflective workers, kotlinx.serialization
            // serializers and the Firestore models all keep their explicit
            // keep rules; verify realtime on a real phone after upgrade.
            isMinifyEnabled = true
            isShrinkResources = true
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
