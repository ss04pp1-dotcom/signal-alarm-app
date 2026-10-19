# Keep Firebase classes
-keep class com.google.firebase.** { *; }
-keep class com.google.android.gms.** { *; }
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

# Compose
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

# Keep our serializable models
-keep class com.signal.receiver.model.** { *; }

# v1.17.4 (audit): belt-and-braces for FUTURE minified release builds.
# (Shipped CI artifacts are debug builds — minify off — so none of this can
# regress the current pipeline; it only future-proofs `assembleRelease`.)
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
