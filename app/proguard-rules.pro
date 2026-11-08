# v1.23.12 (audit): the blanket "-keep class com.google.firebase.** { *; }"
# and "com.google.android.gms.** { *; }" rules that used to sit here are
# GONE - both SDKs ship their own consumer rules inside their AARs, and the
# blanket keeps pinned thousands of entry points, defeating the entire
# shrinker. (v1.23.24 FULL RESTORE: minify is OFF again - this file is the
# documented contract for any future re-flip, live again only then.)
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**

# v1.23.24 FULL RESTORE - MINIFY IS OFF AGAIN (owner request "shob kichhu
# phiriye ano": the v1.23.16 shrink-only build is retired; the packaging
# returns to the exact v1.23.15 shape, no R8 run at all). Everything below
# stays as the documented contract should minify ever be re-proven on real
# phones - the v1.23.16-era shape retained for the record:
#   * -dontobfuscate: R8 may REMOVE unreachable code but may never RENAME
#     anything. Crashlytics stacks stay readable (the mapping upload is a
#     no-op in CI - no FIREBASE_TOKEN), and every name-based reflection in
#     the tree (WorkManager worker class names, kotlinx.serialization
#     serializer lookups) keeps matching its strings even if a rule below
#     were ever incomplete.
#   * -dontoptimize + -dontobfuscate: code bodies are never inlined,
#     rewritten or renamed; only unreachable code is removed. (AGP 9.4
#     rejects the old non-optimizing proguard-android.txt default file
#     outright, so the optimize default is used with -dontoptimize pinned
#     here - the officially suggested workaround.)
# The v1.23.16..v1.23.23 runtime problem waves (realtime dying, owner-app
# crashes, device-admin powers not executing, the kid phone not waking on
# posted signals) all began after the shrinker turned ON and none was ever
# reproduced off-phone - the v1.22.7 call ("reliability beats 13 MB")
# stands permanently.
-dontobfuscate
-dontoptimize

# v1.23.16 — readable stacks: keep source positions alongside the names
# (with -dontobfuscate these stay the original file/line values).
-keepattributes SourceFile,LineNumberTable

# v1.23.16 — OUR OWN PACKAGE, KEPT WHOLE (future re-flip only).
# Measured on the v1.23.15 APK: all of com.signal.receiver is 1,818 of
# 47,095 dex descriptors (3.9%) —
# pinning it costs ~nothing and closes EVERY "our class got stripped" path
# in one line: Firestore's reflective model mapping wherever a POJO lives,
# the DataStore/serialization graphs, any future Class.forName on our
# classes (the one reflective load in the tree — the debug-only App Check
# factory — targets a com.google.firebase class and stays
# runCatching-guarded either way). The shrink prize is all in the
# LIBRARIES (unused material-icons-extended, Play Services, Guava, gRPC,
# protobuf, ...), which their own consumer rules + the targeted rules
# below handle.
-keep class com.signal.receiver.** { *; }

# Keep Kotlin metadata (Compose + reflection)
-keep class kotlin.Metadata { *; }
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions

# kotlinx.serialization
# v1.23.33 (audit L-86): SUBSUMPTION NOTE — the blanket
# "-keep class com.signal.receiver.** { *; }" above already covers every
# rule in this section and the model keeps below. They stay DELIBERATELY:
# if the blanket is ever narrowed (the planned follow-up to shrink the
# APK), these targeted rules must already be in place, exactly correct.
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
# stored in each WorkSpec (PendingAudioWorker, HeartbeatWorker,
# CallRecUploadWorker) — R8 must never rename or remove them, or every
# queued background job dies.
-keep class * extends androidx.work.ListenableWorker {
    <init>(...);
}
