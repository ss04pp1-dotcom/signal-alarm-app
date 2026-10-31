// Top-level build file. Plugins declared here, applied in :app.
plugins {
    alias(libs.plugins.android.application) apply false
    // v1.22.35: kotlin-android apply-false declaration REMOVED with the
    // plugin itself — AGP 9 provides Kotlin built-in.
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.firebase.crashlytics) apply false // optional, off by default
}
