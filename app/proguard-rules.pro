# v1.23.12 (audit): the blanket "-keep class com.google.firebase.** { *; }"
# and "com.google.android.gms.** { *; }" rules that used to sit here are
# GONE — both SDKs ship their own consumer rules inside their AARs, and the
# blanket keeps pinned thousands of entry points, defeating the entire
# shrinker the day minify turns on. (minify is OFF today; this file is the
# contract for when it flips, and it must not start life as a no-op.)
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**

# Keep Kotlin metadata (Compose + reflection)
-keep class kotlin.Metadata { *; }
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions

# kotlinx.serialization
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keep,includedescriptorclasses class com.signal.receiver.**$$serializer { *; }
-keepclassmembers class com.signal.receiver.** {
    *** Companion;
}
-keepclasseswithmembers class com.signal.receiver.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# v1.22.5 (audit D4): the blanket "-keep class androidx.compose.** { *; }"
# that used to sit here is GONE — it kept every one of the thousands of
# material-icons-extended icon classes alive, which is exactly what made the
# APK the ~43 MB it was. Compose UI code is referenced through ordinary,
# direct Kotlin calls that R8 traces statically — the whole ecosystem ships
# minified Compose apps with NO Compose keep rules. Icons shrink to just
# the referenced set now. If a preview/tooling-only issue ever shows up in
# a minified build, re-add targeted keeps — not the blanket.
-dontwarn androidx.compose.**

# Keep our serializable models
-keep class com.signal.receiver.model.** { *; }

# v1.17.4 (audit): belt-and-braces for FUTURE minified release builds.
# v1.22.5: that future arrived — minify is ON in the release buildType and
# these rules are now LIVE contract, no longer insurance.
#
# WebRTC: libwebrtc is JNI-heavy — native code calls back into Java members
# by exact name; R8 renaming/stripping them breaks the whole realtime
# pipeline with UnsatisfiedLinkError at RUNTIME (long after build success).
# (The stream-webrtc AAR ships consumer rules, but rules files are cheap
# insurance against a dependency swap or a packaging bug.)
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# osmdroid: map tile providers + reflection-based XML inflating.
-keep class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**

# WorkManager instantiates worker classes REFLECTIVELY from the class name
# stored in each WorkSpec (PendingAudioWorker, HeartbeatWorker) — R8 must
# never rename or remove them, or every queued background job dies.
-keep class * extends androidx.work.ListenableWorker {
    <init>(...);
}
