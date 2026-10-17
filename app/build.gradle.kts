plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
}

android {
    namespace = "com.signal.receiver"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.self.signalalarm"
        minSdk = 26          // Android 8.0+ for notification channels + foreground service
        targetSdk = 34       // Android 14 for new foreground service types
        versionCode = 25
        versionName = "1.10.3"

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

    // PINNED SIGNING KEY — every build (CI or local) signs with this committed
    // keystore instead of a machine-generated ~/.android/debug.keystore:
    //
    //   1. A new APK installs OVER the previous one (no signature mismatch,
    //      so updating never forces an uninstall/reinstall).
    //   2. Settings.Secure.ANDROID_ID — which Android 8+ scopes per signing
    //      key — stays identical across reinstalls, so a reinstalled app
    //      re-registers the SAME Firestore device doc instead of leaving a
    //      stale duplicate behind (the "2 IDs for one phone" bug).
    //
    // The file is a debug-grade self-signed key inside a private repo — an
    // acceptable tradeoff so device identity survives reinstalls.
    val pinnedKeystore = file("signing/pinned.keystore")
    if (pinnedKeystore.exists()) {
        signingConfigs.getByName("debug") {
            storeFile = pinnedKeystore
            storePassword = "REDACTED-ROTATED-2026"
            keyAlias = "signalalarm"
            keyPassword = "REDACTED-ROTATED-2026"
        }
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
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sign with debug for local build only; replace with release keystore in CI.
            signingConfig = signingConfigs.getByName("debug")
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
        }
    }
}

dependencies {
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
