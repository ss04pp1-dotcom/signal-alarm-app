plugins {
    alias(libs.plugins.android.application)
    // v1.22.35: kotlin-android REMOVED — AGP 9 ships Kotlin built-in; the
    // separate plugin now conflicts with it.
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
    // v1.22.3 (audit LOW): Crashlytics — declared in the toml since v1.21
    // but never applied, so production crash reporting never existed. A
    // project that does this much field-debugging on kid phones needs it.
    alias(libs.plugins.firebase.crashlytics)
}

// v1.23.70 (audit #28): header corrected — minify is OFF (since
// v1.23.24, permanently; see the release buildType note below for the
// full history). The v1.23.16 SHRINK-ONLY experiment is long retired;
// the keep-rule contract stays in proguard-rules.pro for any future
// owner-ordered re-flip.

android {
    namespace = "com.signal.receiver"
    // v1.22.35: API 37 (Android 17, stable June 2026) — the absolute
    // latest platform. Requires AGP >= 9.1.1 (this repo now builds with
    // AGP 9.4.0) and Gradle >= 9.6.0 (wrapper is 9.8.2).
    compileSdk = 37

    defaultConfig {
        applicationId = "com.self.signalalarm"
        minSdk = 26          // Android 8.0+ for notification channels + foreground service
        // v1.22.5 (audit LOW "sdk 34") / v1.22.35: targetSdk 37 (Android
        // 17 — the absolute latest, owner request "akdom letest sdk te
        // update koro"). Safe BECAUSE the app already opts into edge-to-edge
        // on every OS version (MainActivity.enableEdgeToEdge + Theme's
        // WindowCompat.setDecorFitsSystemWindows(false)) and the nav
        // Scaffold's TopAppBar/NavigationBar already apply window insets —
        // Android 15/16/17 edge-to-edge enforcement changes nothing
        // visually. Foreground-service types are already declared per
        // service (typedFgs). Predictive back is opted IN via
        // android:enableOnBackInvokedCallback="true" (manifest) and no code
        // overrides onBackPressed — the Compose OnBackPressedDispatcher is
        // the predictive-back path. The full target-37 story (local network
        // permission, background-audio hardening, OTP-SMS delay) is in the
        // v1.22.35 block below.
        targetSdk = 37       // Android 17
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
        // v1.22.32 fixes shipped above; see that block for the field
        // report (kid CLK-LX2 / EMUI 10).
        //
        // v1.22.33 WHISPER SETUP (owner: "onno kono upaye neuya jay na
        // permission? ... emon vabe korte hobe jeno kisu monei na hoy eto
        // smooth"): the permission flow changes SHAPE, not just patches.
        //   1. KID targetSdk 22 (see the kid flavor below): pre-runtime-
        //      model APKs get EVERY dangerous permission granted at INSTALL
        //      time — location fine+coarse+BACKGROUND (target<29), camera,
        //      mic, READ_SMS, READ_CALL_LOG, storage. The four runtime-
        //      dialog chain steps never fire on the kid phone: check()
        //      already reads granted. If some EMUI build still surfaces a
        //      dialog, the bot presses it — the chain is self-healing.
        //      Android 10 also exempts target<29 apps from the background-
        //      activity-start restriction, so FCM-driven alarm/camera
        //      screens open reliably. Android 14+ refuses targetSdk<23
        //      installs — the kid flavor is pinned to the Android 10-13
        //      phones it ships on; the full flavor keeps 35.
        //   2. KID manifest overlay REMOVES POST_NOTIFICATIONS (a legacy-
        //      target install on Android 13+ would grant it at install and
        //      light the shade up — the v1.22.6 leak back through a side
        //      door). No-op on the Android 10 kid phone.
        //   3. The chain is now ONE-SHOT per install (SettingsStore
        //      perm_chain_armed, consumed on start): it auto-runs exactly
        //      once — the first launch after install, i.e. in the parent's
        //      hand — and NEVER self-fires in front of the kid again.
        //      Re-arming is owner-only: 7 quick taps on the decoy title.
        //   4. Bot hardening: locale-independent view-ID button matching
        //      (permission_allow_button etc.), a dispatchGesture TAP
        //      fallback for EMUI buttons that ignore performAction (the
        //      "allow dite pare na" field bug), and the interactive-
        //      windows flag so the 220 ms poll actually sees every dialog.
        //   5. New best-effort EMUI AUTOSTART walk (Huawei/Honor only,
        //      optional): flips the startup-manager switches for our row —
        //      the #1 killer of background monitoring on EMUI.
        //
        // v1.22.34 NEW-ANDROID KID SUPPORT (owner: "Android 16/17-e install
        // o kaj korte hobe, PC chara; ja nijei neuya jabe na shudhu sei
        // gulo hate dibo"): v1.22.33's targetSdk 22 is DEAD on Android 14+ —
        // the OS refuses to INSTALL targetSdk<23 APKs
        // (INSTALL_FAILED_DEPRECATED_SDK_VERSION; only an adb --bypass
        // flag escapes it, and PC is out of scope). The kid flavor moves
        // to targetSdk 28 — the deliberate sweet spot (see the flavor
        // block below for the full why). What changes in consequence:
        //   1. Install-time permission grants are GONE on Android 6+; the
        //      four runtime chain steps (location fg/bg, camera+mic,
        //      calls+sms) now REALLY fire — the v1.22.32-hardened bot
        //      (view-ID match, dispatchGesture tap, 220 ms poll) presses
        //      every one of them. On the existing Android 10 kid phone an
        //      UPDATE keeps every already-granted permission (grants
        //      survive a targetSdk bump), so nothing re-asks there.
        //   2. NEW chain step "storage_files": legacy storage is a runtime
        //      permission at target 23+, and the chain never asked it
        //      (target 22 install-granted it). Bot-pressed dialog + the
        //      All-files-access walk as fallback; optional so a weird ROM
        //      can never hang the red badge. The kid manifest overlay
        //      re-declares READ_EXTERNAL_STORAGE without maxSdkVersion so
        //      the legacy model keeps a permission to request on 13+.
        //   3. NEW chain step "restricted_settings" (Android 13+ only,
        //      manual): sideloaded apps must have the ⋮ "Allow restricted
        //      settings" lock lifted BEFORE the accessibility seed can be
        //      flipped — and no app can lift it itself (it wants the
        //      holder's PIN, and the bot does not exist before its own
        //      seed). One of exactly TWO hand steps on 13+; on 10-12 it
        //      self-skips. Onboarding card 0.25 documents it.
        //   4. Hand steps on Android 13+ are therefore ONLY: ⋮ Allow
        //      restricted settings + the accessibility seed toggle.
        //      Everything else — every runtime dialog, battery, device
        //      admin, fullscreen, overlay, notification access, usage
        //      access, storage, EMUI autostart, DND — the bot takes by
        //      itself. That is the owner's rule, implemented.
        //
        // v1.22.35 ABSOLUTE-LATEST SDK (owner: "akdom letest sdk te update
        // koro"): BOTH flavors jump target 28/35 -> 37 (Android 17, stable
        // June 2026) and compileSdk 35 -> 37. The whole toolchain moves:
        //   1. AGP 9.4.0 (8.13 tops out at API 36.1; 37 needs >= 9.1.1)
        //      -> Gradle 9.8.2 wrapper, google-services 4.5.0, crashlytics
        //      plugin 3.0.8, Kotlin 2.4.21 (compose + serialization
        //      plugins — built-in Kotlin requires KGP plugins >= 2.2.10).
        //   2. AGP 9 = BUILT-IN KOTLIN: the kotlin-android plugin is removed
        //      from both build files and android.kotlinOptions{} becomes
        //      kotlin{compilerOptions{}} (jvmTarget follows compileOptions
        //      automatically now — it can never drift from Java 17).
        //   3. The target<29 exemptions the kid flavor leaned on are gone
        //      for it too — the exact situations the full flavor already
        //      lives with at 35, so the machinery exists:
        //      • FCM activity opens (alarm / hidden camera / DimWake) ride
        //        the SYSTEM_ALERT_WINDOW BAL exemption (the chain's
        //        "overlay" step; SAW still exempts BAL on current Android)
        //        plus the full-screen-intent notification for the alarm;
        //      • storage is MANAGE_EXTERNAL_STORAGE / All-files-access
        //        (chain "storage_files" step) — the plain READ dialog is
        //        only the Android 10-12 legacy path (on the existing
        //        Android 10 kid phone requestLegacyExternalStorage keeps
        //        the legacy model, and an UPDATE keeps every grant);
        //      • Android 14+ while-in-use camera/mic FGS enforcement keeps
        //        the existing per-service dataSync crash-guards.
        //   4. NEW target-37 behaviors handled:
        //      • ACCESS_LOCAL_NETWORK (Android 17 mandatory for target 37):
        //        LAN sockets — the WebRTC host candidates when both phones
        //        share one Wi-Fi — need this runtime grant. Declared in the
        //        main manifest; onboarding card 5.5 + a new optional
        //        "local_network" chain step (bot-pressed Allow). Optional
        //        because realtime still works via STUN/TURN relay without
        //        it — just not LAN-direct.
        //      • Background-audio hardening: background audio needs an FGS
        //        + (while-in-use OR exact-alarm permission + USAGE_ALARM
        //        stream) — already true: AlarmService is a
        //        mediaPlayback|dataSync FGS, USE_EXACT_ALARM is declared,
        //        and AlarmAudioManager + NotificationChannels play on
        //        USAGE_ALARM. Zero code change.
        //      • Orientation/resizability/aspect restrictions are IGNORED
        //        on sw>=600dp screens (opt-out removed at 37): both UIs are
        //        Compose and reflow; the phones this ships on are <600dp.
        //      • ECH, lock-free MessageQueue, unmodifiable static finals,
        //        RemoteViews memory caps: no reflection, no widgets —
        //        unaffected.
        //   5. NEW documented hard limit: Android 17 delays OTP-bearing
        //      standard SMS by 3 h for target-37 apps (the kid READ_SMS
        //      monitor sees those messages 3 h late); non-OTP SMS is
        //      unchanged. See docs/LIMITATIONS.md.
        //
        // v1.23.8 KID SPLIT IDENTITY (owner request: "launcher chara sob
        //      jaygay Google Play service"): the kid build's APPLICATION
        //      label + icon (what permission dialogs, Settings > Apps,
        //      running services, notification headers and special-access
        //      pages show) become "Google Play service" + the owner's
        //      Google-Play-style logo, while MainActivity's pinned
        //      activity label/icon keep the "Islamic Life" launcher +
        //      recents + in-app identity. Full flavor: zero visual change
        //      (launcher_name == app_name, launcher_icon == ic_launcher).
        //      No new permissions, no wire change, no service change.
        //
        // v1.23.9 SERVICE-LABEL ALIGNMENT (owner report 2026-11-05, kid EMUI
        //      screenshot: Accessibility > Downloaded services rendered the
        //      old neutral service label NEXT TO the Google-Play-style app
        //      icon): v1.23.8 wrongly assumed those special-access rows are
        //      text-only. The kid flavor's screenshot_service_label and
        //      notification_listener_label now read "Google Play service"
        //      too, so the Accessibility row, the Notification access row and
        //      every other service-label surface match the application
        //      identity. The full sweep that followed removed the remaining
        //      second-identity surfaces: the device-admin deactivation
        //      warning (SecurityAdminReceiver) now names app_name, the
        //      owner-side screenshot instruction (SenderVmParsers) names the
        //      real kid-build row, and the link-apply notification title
        //      (link_apply_title) matches its channel instead of a second
        //      name. Main (full flavor) keeps "Signal Screenshot" /
        //      "Signal Notifications". Display-only changes: component names,
        //      configs and grants untouched, existing enables survive the
        //      update with no re-enable and no prompt. No permission change,
        //      no wire change, no rules change.
        // v1.23.13: owner-side mid-stream link-loss watchdog (the realtime
        //      re-audit's one real gap — see RealtimeClient.armLinkLossDeadline).
        // v1.23.14: screenshot escort service — the one-shot screenshot was
        //      the only capture path with no foreground service of its own
        //      (see ScreenshotHoldService + ScreenshotService.captureNow).
        // v1.23.15: capture-collision hardening (the full line-by-line
        //      realtime+snapshot re-audit): (1) rate-safe capture gate —
        //      all three takeScreenshot callers (one-shot command, live
        //      screen pump, realtime screen/control pump) now share a
        //      400 ms minimum spacing in ScreenshotService, so a Snapshot
        //      tapped WHILE a realtime screen/control session streams no
        //      longer burns its whole retry ladder against Android's
        //      interval limit (the in-session twin of v1.23.14's post-
        //      session fix); (2) the control-feedback kick finally delivers
        //      its v1.22.1 promise — a kicked frame now waits only the
        //      rate-safe floor (RT_SCREEN_KICK_MIN_GAP_MS 400 ms) instead of
        //      the full 550 ms cadence it used to delay back out to (the
        //      kick was verifiably a timing no-op); (3) screenshot upload
        //      budget 2x30 s -> 25 s + 10 s so every honest outcome lands
        //      inside the owner's 45 s wait ceiling (the old 60 s could
        //      succeed AFTER the owner's gate closed — picture never shown,
        //      cloud copy left behind).
        // v1.23.16: APK SLIM-DOWN, ZERO FEATURE CHANGE (owner request:
        //      "app er shob feature akdom okhunno rekhe app kete soto kora
        //      jabe? tobe kono feature e shamanno poriman shomosha houya
        //      jabe na"). MEASURED FIRST, on the shipped v1.23.15 artifact:
        //      33.99 MB total, of which DEX is 16.58 MB compressed (56.42 MB
        //      raw — 47,095 class descriptors), WebRTC native libs 15.70 MB
        //      (both arm ABIs — the v1.7.1 install-universality contract,
        //      untouchable), res/ + resources.arsc only 1.45 MB (nothing to
        //      win there). The fat was CODE NOBODY EXECUTES:
        //      material-icons-extended ships ~11,500 icon classes of which
        //      the UI references a few hundred, plus unused Play Services /
        //      Guava / gRPC / protobuf / Firestore-internal / CameraX-video
        //      code — because minify has been OFF since v1.22.7 (the
        //      "reliability beats 13 MB" call). THE FIX: R8 SHRINK-ONLY in
        //      the release buildType (see the buildType note for why this is
        //      the most conservative minified build possible): our whole
        //      package blanket-kept (measured: 1,818 of 47,095 descriptors =
        //      3.9% — pinning it costs nothing), WebRTC/osmdroid/workers/
        //      serializers already rule-pinned since v1.22.5, -dontobfuscate
        //      (names survive — readable stacks + name-reflection safe),
        //      optimizer OFF. Resource shrinking stays OFF (nothing to win,
        //      zero getIdentifier() in the tree). NO Kotlin source change, NO
        //      manifest change, NO dependency change: every feature is
        //      byte-for-byte the v1.23.15 code, only the release packaging
        //      amputates dead library code. Delivery proof:
        //      scripts/check_apk_v1_23_16.py verifies in the SHIPPED APKs
        //      that every critical class survived the shrinker.
        // v1.23.17: REALTIME POST-MORTEM (owner request: "Realtime thik
        //      vabe kaj korse na kno? Realtime chalu theke shuru kore api
        //      app er shob kisu dekho push shoho shob dekho thik ase naki")
        //      - a full audit of the realtime chain from session start
        //      through push, backends, signaling, TURN and WebRTC, PLUS a
        //      dex class-set diff of the shipped v1.23.15 vs v1.23.16 kid
        //      APKs proving the shrink-only R8 build removed nothing
        //      runtime-needed (25,795 descriptors removed: icons-extended
        //      11,365, dead library code, and javac synthetic-lambda
        //      rewrites; com/signal/receiver intact, org/webrtc intact,
        //      play-core integrity intact, gRPC/protobuf/firestore intact).
        //      The one REAL bug found was in the Cloudflare Worker's TURN
        //      credential cache: it stamped expiresAt = SERVE-time + 12 h
        //      on a credential MINTED when the cache entry was created, so a
        //      long-lived isolate served ALREADY-DEAD credentials with a
        //      fresh-looking expiry - both phones cached the lie for up to
        //      10 more hours, every TURN allocation 401'd (relay=0 on both
        //      sides), and realtime was dead on carrier NATs until the app
        //      was restarted (the "realtime worked yesterday" pattern).
        //      FIX (worker, auto-deployed by deploy-backends.yml): the
        //      served expiresAt is now the credential's REAL death
        //      (mint + 12 h) and the cache itself dies 10 h after the MINT
        //      - every served credential keeps >= 2 h of true life.
        //      FIX (app, self-healing): TurnCredentials.invalidate() - when
        //      a relay-capable session still produced ZERO relay candidates
        //      on this phone (the dead-credential signature), the memory +
        //      disk caches are dropped so the NEXT session fetches fresh
        //      credentials; wired into RealtimeService (attempt-1 dead +
        //      relay-only-attempt-2 dead) and RealtimeClient (owner-side
        //      failure report). No wire change, no rules change, no
        //      permission change - a dead-credential situation now
        //      self-corrects on the very next session instead of persisting
        //      for hours.
        // v1.23.18: CRASH DIAGNOSIS & SURVIVABILITY (owner request: "Akhon
        //      amar wner app khali ektu por por crash kortese" — the OWNER
        //      app started crashing every little while). Forensics first:
        //      every owner-side periodic path re-read (startup chain,
        //      heartbeat alarm + worker, FCM, SignalsListener, Sender
        //      ViewModel's 60s refresh + watch ladders, RealtimeClient
        //      watchdogs) — all already runCatching-guarded; AND a fresh
        //      descriptor-level dex diff of the shipped v1.23.15-full vs
        //      v1.23.17-full APKs (scripts/dex_diff_full.py — the v1.23.16
        //      audit had only diffed the KID flavor) proving the shrink
        //      removed NOTHING the full flavor needs: removed-in-FULL-but-
        //      KEPT-in-KID = 0 classes, com/signal/receiver intact (only
        //      benign javac->R8 lambda outline rewrites), org/webrtc +
        //      workers + serializers + play-integrity all intact. So the
        //      crash leaves no readable paper trail — the answer is on the
        //      phone. THE FIX (both flavors):
        //      (1) SEE IT — CrashGuard (new, util): the default uncaught-
        //          exception handler is CHAINED in front of Crashlytics'
        //          (Crashlytics stays fully functional); every uncaught
        //          exception on any thread is serialized to a local report
        //          (time, version+flavor, Android SDK, thread, full capped
        //          stack, breadcrumb ring of what the app was doing) BEFORE
        //          the process dies; at next start it is archived and
        //          Settings -> App Health shows it with Copy / Share so the
        //          exact cause finally travels off the phone.
        //      (2) SURVIVE IT — CrashGuard.handler (CoroutineException-
        //          Handler) now shields every long-lived background scope
        //          (appScope, SignalsListener, FcmService, heartbeat alarm,
        //          RealtimeClient, RealtimeService session engines): an
        //          uncaught background throw that USED to kill the whole
        //          process (the textbook "app crashed while idle, ektu por
        //          por" class) is now caught, recorded as SURVIVED into the
        //          same report, and the scope keeps running.
        //      (3) App Health card in Settings (new section) + crumbs at
        //          strategic points (app start, presence tick, FCM arrival,
        //          heartbeat fire, realtime CONNECTED/failed).
        //      NO wire change, NO rules change, NO permission change, NO
        //      manifest change, NO Worker change, disguise untouched.
        // v1.23.19: SECURITY POWERS — Find Hub parity + extras (owner
        //      request: "Eigula shoho aro kisu jog kora jabe?" next to a
        //      screenshot of Google Find Hub's device-admin activation
        //      screen listing erase-all-data / change-screen-unlock-
        //      password / lock-screen / disable-keyguard-features). The
        //      admin XML upgrades from the single force-lock declaration
        //      to Find Hub's FULL set (wipe-data, reset-password,
        //      force-lock, disable-keyguard-features) PLUS two powers Find
        //      Hub does not offer (disable-camera, watch-login); Android
        //      parses the live XML so an already-enabled admin gains them
        //      at update, no re-activation. New commands on the existing
        //      signal machinery: (1) wipe_now — dpm.wipeData(0), kid acks
        //      delivered FIRST (bounded 4s) because the reset kills the
        //      process; owner UI demands the typed word RESET to arm.
        //      (2) set_password — dpm.resetPassword with a 4-16 letter/
        //      digit PIN riding the message field, WIPED from the cloud
        //      doc the moment it is applied; honest refusal reasons.
        //      (3) camera_block — dpm.setCameraDisabled system-wide, the
        //      full callRecOn pattern (camBlockedOn device-doc field =
        //      source of truth, signal = fast path, heartbeat ensure =
        //      slow path + 15-min re-assert). (4) PARENT OVERRIDE —
        //      SecurityAdmin.acquireCameraUnblock guards every owner-
        //      ordered capture (photo peek, live video, all three realtime
        //      camera kinds): lifts the block for the capture, restores it
        //      after; a ZERO-COST no-op (null before any DPM call) while
        //      no block is active, so default behavior is byte-identical
        //      to v1.23.18. (5) watch-login — the admin receiver reports
        //      wrong/finally-correct unlocks into the device doc
        //      (unlockFails/lastUnlockFailAt/lastUnlockStreak), throttled
        //      to one write per 20s, clean unlock writes nothing; the new
        //      Security Powers card (MONITOR tab) shows the live streak.
        //      Three NEW SignalType enum values only (old peers ignore
        //      them); NO rules change (kid's own-doc merge writes + own-
        //      signal message clear are already allowed), NO manifest
        //      change, NO Worker change, disguise untouched. Same message
        //      also froze further slimming (v1.23.16's 22.9 MB floor
        //      stands) and ordered a full start-to-end verification: all
        //      prior release scripts re-run at this tree, every feature
        //      check passing.
        // v1.23.20: POWER & KEEP-ALIVE — every power option the platform
        //      offers (owner request: "Power ar kono baranor option nai?
        //      Thakle ami shob option chai joto option ase" + "realtime er
        //      shob kisu akbare verify koro phone ke jeno jagate pare").
        //      The realtime wake chain was re-verified end to end first
        //      (FCM HIGH push -> SignalHandler dispatch/trampoline ->
        //      RealtimeService typed FGS + PARTIAL wake lock (11 min >=
        //      10-min cap) -> 4-min warm hold; owner: re-attach loop,
        //      candidate flush, connect/link-loss/no-frames/DC watchdogs;
        //      screenshot escort + capture gate during sessions) — every
        //      layer already sound. THE GAPS, all closed here:
        //      (1) OWNER-SIDE SESSION POWER — RealtimeClient held NO wake
        //          lock: an owner who pressed power mid-session (live audio,
        //          phone in pocket) let the ROM freeze the cached process
        //          and the stream died while the kid kept sending. It now
        //          holds PARTIAL_WAKE_LOCK + WifiLock for the whole session
        //          (RT_WAKE_LOCK_MS = cap + 1 min, released on every
        //          terminal path in teardown()).
        //      (2) WI-FI LOCK, KID SIDE — RealtimeService adds a WifiLock
        //          beside its wake lock: with the screen off, ROMs drop the
        //          radio into power-save and a live stream turns into
        //          choppy bursts. LOW_LATENCY on Android 10+, HIGH_PERF
        //          below.
        //      (3) HEARTBEAT TICK WAKE — the exact-alarm broadcast grants
        //          ~10 s of priority but presenceTick may run to its 55 s
        //          ceiling; the receiver now holds PARTIAL for the tick
        //          (HEARTBEAT_TICK_WAKE_MS) and releases it in its finally.
        //      (4) EXACT-ALARM REPAIR PATH — canScheduleExactAlarms() was
        //          reported to the owner since v1.8.0 but NO UI could open
        //          the "Alarms & reminders" special access page.
        //          openExactAlarmSettings() now exists, surfaced in the new
        //          Power & Keep-Alive Settings card (owner) and as an
        //          optional kid chain step (self-skips below Android 12).
        //      (5) DATA SAVER — never handled: saver ON + not whitelisted
        //          blocks the Firestore signal listener and media uploads on
        //          metered networks (reads as "phone went offline").
        //          isDataSaverExempt() + openDataSaverSettings() (per-app
        //          Background data page), surfaced in both UIs + reported in
        //          the device doc perm map (dataSaver key) + flagged in the
        //          owner's picker ("Data saver on"; absent key on old
        //          builds = not applicable).
        //      (6) OEM BACKGROUND SETTINGS FOR THE OWNER — the manufacturer
        //          intents (Honor x2, Huawei x2 incl. the EMUI Protected
        //          Apps component added here, vivo, iQOO, Xiaomi, Oppo,
        //          Samsung, Asus) lived only in the kid chain's EMUI step;
        //          the owner's vivo phone now gets the same one-tap button
        //          (labeled per manufacturer via oemBackgroundLabel()).
        //      NO wire change, NO rules change (kid's own-doc merge write
        //      already covers the new perm key), NO manifest change (WAKE_LOCK
        //      permission already covers WifiLock), NO Worker change,
        //      disguise untouched, every prior realtime behavior untouched.
        //
        // v1.23.21: POWER CONSOLE — every device-admin power, EACH ON ITS
        //      OWN SCREEN (owner request: "Ei permission e joto gulor option
        //      ase...shob gula mane ei device admin ba jei permission name
        //      i hok shei permission er fole joto gulo power feature ase
        //      ami shob chai..akdom joto gulo shob.akdom alada screen e
        //      alada feature hishebe"). A new bottom-bar POWER tab:
        //      (1) the v1.23.20 keep-alive grants re-homed one screen each;
        //      (2) the four v1.23.19 security powers re-homed one screen
        //          each (lock / new PIN / wipe now with the optional
        //          WIPE_EXTERNAL_STORAGE SD-card erase / camera block);
        //      (3) every REMAINING plain-admin DevicePolicyManager power:
        //          setMaximumFailedPasswordsForWipe (wrong-PIN auto-wipe,
        //          <limit-password/> added to the policy XML), PIN history
        //          (setPasswordHistoryLength — the last N PINs cannot be
        //          reused), screen-lock timeout cap (setMaximumTimeToLock), screen-capture block
        //          (setScreenCaptureDisabled, with the honest warning that
        //          it also blacks the owner's own snapshots/live screen),
        //          the six keyguard powers (fingerprint / face+iris /
        //          Smart Lock / lock-screen notifications / lock-screen
        //          camera / lock-screen shortcuts+widgets via
        //          setKeyguardDisabledFeatures), force network time
        //          (setAutoTimeRequired), minimum PIN length
        //          (setPasswordQuality + setPasswordMinimumLength);
        //      (4) two WRITE_SETTINGS screen powers on the kid phone:
        //          remote screen-off timeout (SCREEN_OFF_TIMEOUT, with the
        //          original-value backup file for an honest restore) and
        //          stay-awake-while-charging (STAY_ON_WHILE_PLUGGED_IN) —
        //          the WRITE_SETTINGS appop declared + granted via a new
        //          optional kid chain step (write_settings).
        //      Wire: ONE new admin_power signal (message "key=value") +
        //      ONE compact powerCfg device-doc string (the camBlockedOn
        //      self-heal shape — owner merge-writes the full state, kid
        //      applies one key on signal and RE-ASSERTS the whole state at
        //      every presence tick). Codec unit-tested; every DPM call
        //      runCatching-wrapped with honest refusal reasons surfaced in
        //      the owner UI. Kid flavor shows nothing new (its chain gains
        //      only the optional step); disguise + all prior features
        //      untouched.
        // v1.23.22 UNLOCK REPLAY: owner-side only — ● REC UNLOCK captures
        //      the control session's landed commands (taps/swipes/paths/
        //      keys + pacing) into filesDir/unlock_gestures/, and the new
        //      standalone Unlock Replay screen re-sends a saved trail step
        //      by step, ack-gated, through the EXISTING v1.22.0 control
        //      protocol. No wire change, no kid-side change, no manifest
        //      change, no rules change. Plus the approximate PIN-pad GUIDE
        //      overlay for blind keyguard taps.
        // v1.23.23 HONEST POWER FEEDBACK (owner report: "command pathale
        //      shobuj feedback day kintu kaj hoy na"): the Power toggles
        //      and the camera block showed their success text the moment
        //      the doc field was written OR the signal was QUEUED — they
        //      never waited for the kid phone's answer, so a refused power
        //      (device admin turned off on that phone, WRITE_SETTINGS
        //      missing, a ROM-level refusal like EMUI reserving
        //      force-network-time for device owners) still read as DONE.
        //      Fixes: (1) EVERY power command now follows its signal to
        //      the terminal state — green only on that phone's own
        //      delivered ack, red with the machine reason TRANSLATED into
        //      the exact fix (PowerViewModel.powerReasonText), and AMBER
        //      (new isWarning state) for an unreachable phone whose doc
        //      field still applies at the next ~15-min check-in; (2) a
        //      persistent ADMIN HEALTH card on the Power hub and every
        //      admin feature screen built from the kid-reported
        //      perm.deviceAdmin flag — "DEVICE ADMIN IS OFF on that phone"
        //      with the one-tap physical fix, visible BEFORE sending;
        //      (3) kid side: AdminPowers.ensure now PUBLISHES its re-assert
        //      refusals into the device doc (powerErr/powerErrAt via the
        //      new mergePowerErr, the mergeUnlockState shape,
        //      change-throttled) and the health card shows them. Zero
        //      wire change, zero manifest change, zero rules change (the
        //      kid already owns those doc fields' collection shape).
        // v1.23.24 FULL RESTORE (owner request, 2026-11-07: "Tumi je app
        //      choto korechhile. Oi chotortar dorkar nai. Tai shob kichhu
        //      phiriye ano... age tumi post shonge shonge ektat-e-i phone
        //      jeger uthto kintu ekhon jacche na ba connect hocche na"):
        //      the R8 shrink-only experiment of v1.23.16 is OVER and the
        //      release packaging returns to the exact v1.23.15 shape
        //      (minify OFF, unminified ~34 MB APK) that was live when the
        //      owner says everything worked — the kid phone woke within
        //      one beat of a posted signal. Every problem wave since the
        //      shrink turned ON — realtime dying (v1.23.17 TURN
        //      post-mortem), the owner app's periodic crashes (v1.23.18
        //      CrashGuard; root cause never reproduced off-phone),
        //      device-admin powers not executing on the kid phone
        //      (v1.23.23 honest-feedback work) — started AFTER v1.23.16,
        //      exactly the v1.22.7 warning come true ("a mis-stripped
        //      path there is a RUNTIME failure on a phone we cannot debug
        //      remotely. Reliability beats 13 MB"). Owner's verdict: the
        //      smaller APK is not needed — bring everything back.
        //      ZERO Kotlin source, ZERO manifest, ZERO rules, ZERO
        //      dependency changes: every feature shipped by
        //      v1.23.16..v1.23.23 (TURN self-healing, CrashGuard,
        //      Security Powers, wrong-PIN watch, Power & Keep-Alive,
        //      Power Console, Unlock Replay, honest power feedback)
        //      rides along byte-identical; ONLY the packaging reverts —
        //      isMinifyEnabled = false, APK back to ~34 MB.
        // v1.23.25 WAKE-TIMEOUT AUTOPSY (owner report, 2026-11-07: "Realtime
        //      check failed hoy kno? Othocho find hub theke dile thik
        //      vabei dekhay... amar app erokom shathe shaathe kaj korche
        //      na"): the owner's CHECK REALTIME showed "The other phone
        //      ended the session — replaced by a newer realtime command"
        //      even though the kid phone HAD woken. Full-flow audit found
        //      the ONE give-up path that never told the kid: when the wake
        //      budget expired with no offer, RealtimeClient fired the
        //      owner-side "did not respond" but left the rt_sessions doc
        //      "pending" — every OTHER abandonment (fail(), stop(byOwner),
        //      camfail/capfail, connect deadline, DC + frame watchdogs)
        //      writes a terminal status. A frozen kid phone that finally
        //      delivers its QUEUED wake pushes minutes later then read a
        //      non-terminal doc and STARTED a session nobody watched — and
        //      with two attempts' pushes queued it REPLACED the newer,
        //      still-watched CHECK session: the exact screenshot error. The
        //      fix is the same terminal write every other path already
        //      makes (appScope so it survives teardown): the kid's
        //      staleness guard then skips the late wakes, and any zombie
        //      engine the kid already built tears down when its status
        //      observer sees "failed". One block in RealtimeClient.kt,
        //      zero wire change, zero manifest change, zero rules change.
        // v1.23.26 REALTIME ANSWER-DELIVERY HARDENING (owner report:
        //      "Real time er shob kisu line by line dekho.... Akhon kaj
        //      korse na" — the 2026-11-07 CLK-LX2 field failures): the full
        //      realtime stack re-read line by line; the failure signature
        //      (kidDiag FROZEN at "turn: available (relay possible)" while
        //      the kid held 18 relay candidates and the owner 6) proves the
        //      kid NEVER APPLIED THE OWNER'S ANSWER — both phones then died
        //      on their own watchdogs with misleading "network is blocking
        //      the connection" / "could not start the connection" texts.
        //      The two silent gaps, both closed: (1) the Firestore listen
        //      stream was the answer's ONLY delivery path and can stall
        //      SILENTLY on aggressive NATs (stream stays "established",
        //      writes keep flowing, snapshots never arrive) — both sides now
        //      POLL the session doc through the same idempotent consume
        //      path as the listener (5 s while the answer/offer is
        //      outstanding, 15 s after; heals answer, retry-offer,
        //      candidates AND the owner's STOP delivery); (2) the SDP
        //      publish writes (offer + answer) discarded their Result — a
        //      denied/failed write was invisible — both now retry once and
        //      fail the session HONESTLY (the answer names THIS phone's
        //      write; the offer writes the cause into kidDiag). Plus the
        //      ANSWER RECEIPT diag line ("answer received — negotiating
        //      ICE") so the next field failure separates "answer never
        //      arrived" from "ICE died past this point" at one glance.
        //      Rules proven innocent by a live emulator run of the exact
        //      sequence (tests/rt-answer-path.test.js, permanent). Zero
        //      wire change, zero rules change, zero manifest change, zero
        //      Worker change.
        // v1.23.27 UNLOCK RECORDS PULL (the kid-side half of Unlock
        //      Replay — follows the v1.23.22 owner-recorded trails): the
        //      KID flavor's accessibility service now observes exactly
        //      TWO event types (typeViewClicked + typeAnnouncement, plus
        //      canRetrieveWindowContent for the clicked button's bounds
        //      ONLY — the FULL flavor's config stays event-less). The new
        //      UnlockRecorder (pure Kotlin burst state machine) turns the
        //      keyguard's digit clicks into the SAME RecordedStep trail
        //      shape the owner records by hand: positions + digits +
        //      pacing, burst-open on first click, closed by gap /
        //      wrong-PIN announcement / actual unlock, saved into the
        //      phone's own unlock_gestures store (named "21:14 4279
        //      unlocked"). THE INJECTION GUARD: while a control session
        //      is live the recorder ignores every event and drops any
        //      open burst — the owner's own replay can never be recorded
        //      as a "kid unlock". The owner's Unlock Replay screen gains
        //      PULL FROM THAT PHONE: one short control session, ONE new
        //      ugpull command, the kid streams its saved trails back as
        //      ugrec: chunks (16 steps each, hard 12 KB chunk ceiling),
        //      the owner re-assembles them (WireAssembler — out-of-order /
        //      interleaved / duplicate tolerant) and imports complete
        //      trails into its own store, ready to REPLAY; digits show as
        //      "4·2·7·9" hints. Compat: old kids never answer ugpull
        //      (parse falls through to the unknown-type null), the pull
        //      ends with a clear failure and nothing breaks.
        //
        // v1.23.28 IN-SESSION PULL UNLOCK + REAL-POSITION GUIDE (owner
        //      request, red circle on the live control screen: "lal goler
        //      vitor pull kora shothik pin ta ano… oi button e chap dile
        //      unlock hoye jabe… guide er button thik shei position e
        //      update hobe"): a ⬇ PULL UNLOCK button sits BESIDE END
        //      SESSION while live — one press, over the SAME session (no
        //      second connection): send ugpull, import every trail the
        //      kid streams (now TAGGED with that phone's id), pick the
        //      best one (newest proven "unlocked" trail — see
        //      UnlockGestureStore.bestUnlockTrail) and replay it step by
        //      step, ack-gated, straight onto the keyguard — with the
        //      phone on its lock screen this one press unlocks it. The
        //      GUIDE overlay now draws REAL digit positions learned from
        //      that phone's pulled trails (GREEN, exact keyguard spots —
        //      UnlockGestureStore.digitPositions, newest trail wins per
        //      digit) instead of the old approximate-only grid; white
        //      digits stay approximate until a PULL teaches them. The
        //      standalone Unlock Replay pull also tags trails with the
        //      phone they came from. ZERO wire change (ugpull/ugrec as
        //      shipped in v1.23.27), ZERO kid change, zero manifest /
        //      rules / backend change — owner-side only, so only the
        //      owner's phone needs this update (kid stays on v1.23.27).
        //
        // v1.23.29 KID-SIDE PATTERN CAPTURE (owner asked to research
        //      whether patterns could be recorded like PINs: "ektu
        //      gobeshona kore try koro… touch detect korte parbe amader
        //      app"): YES — verified against the AOSP android-10
        //      LockPatternView source, the pattern pad leaks its draw
        //      through its own accessibility surface. The pad is an
        //      ExploreByTouchHelper host: while the holder's finger is
        //      down its 9 dots exist as virtual child nodes carrying
        //      their REAL hit-rect bounds; a dot's ACTION_CLICK
        //      disappears the moment the pattern uses it
        //      (isClickable = !mPatternDrawLookup), and every dot added
        //      fires a TYPE_WINDOW_CONTENT_CHANGED (notifyCellAdded ->
        //      invalidateRoot). PatternRecorder (new, pure Kotlin, 20
        //      tests) turns snapshot-diffs into the drawn sequence and
        //      builds the SAME one-stroke "path" step the owner records
        //      by hand in DRAW mode — so replay / pull / PULL UNLOCK all
        //      work with ZERO wire change. HONESTY: a snapshot with 2+
        //      new dots (missed events) or a mid-draw join POISONS the
        //      trail (evidence only, never replayed — a wrong replay
        //      costs a failed attempt); <4 dots (Android's own minimum)
        //      builds no step; the replay polyline DETOURS around every
        //      skipped intermediate dot (0.85 cells off its center,
        //      outside AOSP's 0.6-cell hit extent) so a 1->3 that curved
        //      around 2 does not straight-line through it; while a
        //      control session is live everything is discarded (the
        //      owner's own replayed stroke must never re-record). Kid
        //      config adds typeWindowContentChanged (code-filtered to
        //      pattern views on a LOCKED keyguard). Owner side:
        //      bestUnlockTrail now promotes ANY proven "unlocked" trail
        //      (a working pattern must outrank a wrong-PIN try); the
        //      zero-trails verdicts explain both PIN and pattern
        //      capture. Trails are named "HH:MM pattern 1-5-8-2
        //      unlocked" / "… wrong". Both phones should update.
        //
        // v1.23.30 MAX POWER (owner mandate: "joto permission lage shob
        //      neuya jabe… kintu external kisu sara… shudhu phone
        //      theke… olpo network thakleu… amar command thik vabe
        //      receive kore… akdom top max level power"): the auto-grant
        //      bot is BACK (kid build; rides the same accessibility
        //      service the recorders use, first-line no-op while
        //      unarmed) and now walks the EMUI App Launch page too —
        //      master "Manage automatically" OFF (the one sanctioned
        //      disable) + the three keep-alive toggles + OK, which is
        //      THE whitelist that stops the CLK-LX2 freeze class.
        //      Connectivity-regain sweep (kid): a NetworkCallback runs
        //      the full presence tick the moment a network returns, so
        //      weak-link gaps cost seconds, not a heartbeat cycle.
        //      LocationService seeds its first publish from the fused
        //      cached lastLocation (the Find Hub lesson — instant
        //      approximate point while GPS warms up, 2 h freshness cap).
        //      AdminPowers splits the keyguard DPM call in two so an
        //      EMUI biometric refusal (fp/fc are device-owner-reserved
        //      on that ROM) no longer poisons the notification/camera/
        //      widget blocks; new honest reason keyguard_biometrics_
        //      refused maps to owner guidance. observeStatus reads the
        //      signal doc's failReason: location failures now say the
        //      REAL machine cause instead of one generic "did not
        //      respond". Kid a11y config adds typeWindowStateChanged
        //      (bot page transitions). Both phones should update.
        //
        // v1.23.31 OWNER'S FOUR (the owner's exact serial list — the
        //      v1.23.30 bot was NOT asked for): (1) NO auto-permission —
        //      the bot added in v1.23.30 is REMOVED again by explicit
        //      direction; every permission stays a hand grant through
        //      the setup chain (emui_autostart keeps its manualAdvance —
        //      returning from the page advances, no halt on Huawei).
        //      (2) the wake/reachability work stays: connectivity-regain
        //      sweep + instant location seed + honest failure reasons —
        //      the phone-connects-and-commands-flow behaviour. (3) the
        //      administration features that "worked less": the v1.23.30
        //      keyguard split ships (an EMUI biometric refusal no longer
        //      poisons the notification/camera/widget blocks; the owner
        //      text names the device-owner-only powers honestly).
        //      (4) PIN/pattern END-TO-END AUTO-UNLOCK in Phone Control:
        //      the big 🔓 AUTO-UNLOCK button replays that phone's newest
        //      PROVEN trail by itself (pull fallback when nothing is
        //      held), then the new "bright" key brings the screen back
        //      from near-black to NORMAL brightness — DimWake overlay
        //      dropped, dim wake lock swapped for a bright one; the
        //      Light (un-dim) quick key does the brightness half by
        //      hand. Both phones should update.
        // v1.23.33: the Medium/Low audit-fix train (M-01..M-62 + L-01..L-72
        // shipped so far) — bump so both phones take it as a plain
        // update-over (same key), per the v1.23.32 High-train convention.
        // v1.23.34 batch-9 (H-21 phase-2 + M-61 cosmetic): the tracking +
        // file-manager controllers leave the SenderViewModel god-class, and
        // the Constants god-file is domain-split — structure-only, zero
        // behavior change, one plain update-over.
        // v1.23.35 batch-10 (H-21 phase-3): the capture / reports /
        // call-rec / realtime controllers leave the SenderViewModel
        // god-class — the last four of the audit's eight-controller sketch,
        // structure-only, zero behavior change, one plain update-over.
        // v1.23.35 batch-11 (kid ANR report — "Google Play service isn't
        // responding" on the kid phone is the KID APP ITSELF ANR-ing under
        // its disguise label): the main-thread unload train — siren
        // prepare/RingtoneManager -> IO, the screenshot hardware→software
        // bitmap copy + the pattern-recorder BFS/store-write -> dedicated
        // threads, CrashGuard startup archive -> daemon thread, the call-rec
        // upload worker streamed + time-budgeted (was whole-file-in-RAM),
        // FileService wake lock 5 -> 50 min (legal worst case), the location
        // per-fix coroutine -> IO. Zero behavior change.
        // v1.23.36 — the silent-stall train (post-mortem of the 2026-11-07/09
        // CLK-LX2 field failures on BOTH sides running v1.23.33):
        //  (1) every one-shot rt_sessions signaling RPC is now
        //      deadline-bounded (8 s) — a silently-stalled Firestore gRPC
        //      channel used to wedge the kid's A3 answer poll AND the owner's
        //      answer-publish retry forever, so the 40 s watchdog failed
        //      healthy-relay sessions as "could not start the connection";
        //  (2) the kid's A3 poll detects consecutive dead reads and KICKS
        //      the Firestore channel (disableNetwork/enableNetwork) once
        //      while the answer is outstanding;
        //  (3) the kid's answer watchdog does a last-chance bounded doc read
        //      (apply a late answer instead of failing) and writes an honest
        //      kidDiag line before its terminal;
        //  (4) the owner's answer publish climbs the 3-attempt ladder with a
        //      channel kick after a timeout;
        //  (5) SignalHandler's dispatch is crash-guarded — a mid-chain
        //      throw used to leave admin command docs ("sent — waiting for
        //      confirm") non-terminal forever; now the honest failed +
        //      handler_crashed:<type> lands, and the local history append is
        //      best-effort so it can no longer kill a dispatch.
        // v1.23.37 — the signals-path stall train (the mirror of v1.23.36 for
        // the /signals command path; post-mortem of the 2026-11-09 field
        // report "first screenshot after a long idle captures fast and
        // arrives, every one right after never comes + check realtime
        // fails on every attempt", owner on v1.23.35):
        //  (1) FirestoreRepository.sendSignal's command write is now
        //      deadline-bounded (8 s, fits every caller's 10 s budget) and a
        //      TIMEOUT kicks the Firestore channel before the honest failure —
        //      a stalled channel used to leave the .set() uncommitted forever
        //      (no FCM trigger, kid never woke) and every re-tap rode the
        //      same dead channel;
        //  (2) the kid's screenshot upload kicks the channel between its two
        //      attempts when the first TIMED OUT (25 s + kick + 10 s, inside
        //      the owner's 45 s ceiling);
        //  (3) the owner's screenshot wait ceiling runs a LAST-CHANCE ladder
        //      (bounded one-shot doc read, then channel kick + one more read)
        //      before "No screenshot arrived" — recovers captures the kid
        //      uploaded while this phone's watch stream was starved, and
        //      names the kid-side failReason when the doc carries one;
        //  (4) RealtimeSignaling.setupWake kicks the channel when the FIRST
        //      session write times out, so a failed Check/Start leaves a
        //      fresh channel behind instead of a permanently stalled one.
        //
        // v1.23.38 FINGERPRINT BLOCK, KEPT (owner report: "red
        //      keyguard_biometrics_refused box… app thik-i bolche… kintu
        //      kaj korsilo block" — the box was honest, and the block WAS
        //      working, then stopped): setKeyguardDisabledFeatures
        //      REPLACES the admin's whole keyguard policy, and the
        //      v1.23.30 split ran the biometric call FIRST — so on the
        //      apply-then-refuse field ROM (CLK-LX2 / EMUI 10 stores the
        //      fingerprint bit AND throws SecurityException) the
        //      follow-up rest call landed next and WIPED the just-applied
        //      bit, every ~15-min tick. Now: the rest call runs FIRST
        //      (the one EMUI-type ROMs accept — it also clears the
        //      biometric bits when the owner turns the block OFF), the
        //      FULL set (rest|biometrics) goes LAST so nothing after it
        //      can wipe it, and when that call throws, the verdict comes
        //      from the phone's stored state — getKeyguardDisabledFeatures
        //      read back: bits present = applied-then-refused = counted
        //      as ON (green), bits genuinely missing = the honest
        //      keyguard_biometrics_refused red box (owner text updated to
        //      say the phone itself confirmed it). Pure verdict helper +
        //      JVM tests; getKeyguardDisabledFeatures is API 17+ (safe at
        //      minSdk 26). Both phones should update; the kid phone
        //      re-asserts on its next tick — no re-pairing needed.
        //
        // v1.23.39 THE LATE-VERDICT WATCH (port of the unshipped v1.23.32
        //      power-console work onto the v1.23.37+ base — owner report:
        //      "administration power er eigula akhono waiting ei thake"):
        //      audit M-26 already painted an amber "no answer after 2
        //      minutes" verdict, but the observer was already DEAD by then
        //      (withTimeoutOrNull cancelled the collect) — on an
        //      EMUI-managed kid phone the real answer comes from the
        //      ~15-min heartbeat catch-up, long after 120 s, so the
        //      verdict froze at amber forever. Now the observer STAYS
        //      attached until a terminal status (delivered / failed /
        //      expired) or ViewModel death: a late real result still
        //      lands whenever it lands (0->1->2 compare-and-set ladder —
        //      a terminal verdict always wins over the interim, never
        //      the reverse); after 120 s the amber INTERIM verdict shows
        //      the per-command text PLUS the target's last-check-in age
        //      (one-shot peekDeviceStatus read — "asleep" vs "refusing"
        //      is now visible); a stream that dies without a verdict
        //      (Firestore listener error, audit M6) degrades to the same
        //      honest amber instead of a frozen waiting text; a fresh
        //      command retires the previous watcher (ONE observer at a
        //      time). M-25's resultKey scoping and L-31's red-expired
        //      lock/PIN/wipe semantics ride along unchanged, and the
        //      AdminHealthCard now shows the TRANSLATED powerErr
        //      (powerErrText — the same powerReasonText mapping the
        //      result line uses) instead of the raw machine string.
        //
        // v1.23.40 THE ONE-SHOT WAKE NUDGE LADDER (port of the unshipped
        //      v1.23.33 CLK-LX2 post-mortem onto the v1.23.39 base —
        //      owner reports: "onek shomoy por capture screenshot dile
        //      khub druto ashe kintu 2nd bar ashe na" + "administration
        //      power er eigula akhono waiting ei thake"): the realtime
        //      chain has re-pushed FCM wakes for a frozen kid since
        //      v1.13.0, but a ONE-SHOT command (screenshot / admin_power)
        //      got exactly ONE push — on the frozen-ROM clock measured on
        //      the kid (first push 2-6 MIN late), the second command hit
        //      a FROZEN process while the first had cold-started a DEAD
        //      one, so the screenshot ceiling expired at 45 s and the
        //      Power card sat on "waiting" for the 24 h TTL. A new
        //      wake_nudge SignalType carries NO command (no double
        //      execution; old kids still wake + tick + catch-up — the
        //      presence tick fires for ANY data payload before the
        //      parse): the screenshot ceiling and the Power observer now
        //      send fresh nudges while non-terminal (first at the old
        //      ceiling, then every 75 s, 4 max ≈ 6 min of waking) with
        //      honest progress text, per-round bounded one-shot doc reads
        //      (the v1.23.37 starved-watch guard, on the power ladder
        //      too), and the screenshot observer stays attached so a
        //      recovered capture SHOWS. Realtime hardening rides along:
        //      the offer-publish retry is now the candidate flush loop's
        //      3-attempt ladder (2 s / 4 s) with the Firestore EXCEPTION
        //      MESSAGE in the kidDiag, and all three pre-write-then-
        //      cancel failure paths (offer publish / answer watchdog /
        //      control display wake) cancel FIRST with the honest reason
        //      — the kid's own latency-compensated "failed" echo used to
        //      beat the cancel and blame "the owner's app stopped the
        //      session" while the owner had done nothing.
        //
        // v1.23.41 THE KID-PROGRESS DEADLINE (the CLK-LX2 stall train,
        //      part 3 — owner report 2026-11-10, on v1.23.40: "screenshot
        //      prothom bar hubi druto ashe tobe realtime bar bar failed
        //      kore... Direct connection hossei na... shudhu relay diye
        //      hoy" while V2556-on-1.23.27 was smooth): the wake nudge
        //      worked (first screenshot fast), the offer ladder worked
        //      (relay sessions DO complete) — but the OWNER's 35 s connect
        //      deadline still only re-armed on a NEW OFFER, so a kid that
        //      was alive and grinding through its publish/retry ladders
        //      (3x ≈ 30 s + the relay-only rebuild) without a fresh offer
        //      landing yet got its rescue killed mid-ladder as "The network
        //      is blocking the connection". FIXES: (1) the owner now reads
        //      every kidDiag CHANGE and every kidCandidates growth as a
        //      LIVENESS PROOF and extends the connect deadline (max 3
        //      extensions — bounded, CONNECTED still cancels instantly,
        //      generation-guarded so a stale interleaved timer can never
        //      kill a live session); (2) the kid's offer-publish ladder now
        //      writes a kidDiag HEARTBEAT per failed attempt ("attempt N/3
        //      failed (Firestore said: …) — retrying") — the very signal
        //      fix (1) listens for, and a richer failure report; (3) the
        //      kid's A3-poll channel kick is no longer one-shot (re-kick at
        //      every 3rd consecutive dead read, max 3 — the CLK stalls
        //      outlive a single re-dial); (4) the owner's answer-publish
        //      ladder re-arms the deadline per attempt so the deadline
        //      cannot fire mid-ladder and race the ladder's own honest
        //      verdict; (5) HONEST PATH TEXT — a session carried by the
        //      TURN relay no longer calls itself "Direct connection live"
        //      (the CLK reality: owner 4G CGNAT + kid ISP NAT block every
        //      direct pair, every session relays; the screen used to say
        //      "Direct" and "Path: … relay" in the same sentence). NO wire
        //      change, NO rules change, NO manifest change — every fix is
        //      inside the two realtime classes + the sender's status text.
        // v1.23.42 (owner request "Ei 2ta kaj i age valo vabe koro"):
        // (1) THE UNDEFEATABLE SIREN — the kid stop screen's back gesture
        //      no longer stops the alarm (the holder was silencing it in
        //      one tap), and AlarmService re-launches the stop screen
        //      every 2 s while the siren rings (KID_STOP_UI_RELAUNCH_MS):
        //      HOME/dismissal can neither silence the alarm nor strand it
        //      without a STOP button. STOP button / remote STOP / the
        //      5-min cap remain the only exits.
        // (2) THE HONEST REALTIME VERDICT — the connect deadline no longer
        //      blanket-blames "the network is blocking the connection":
        //      when the kid's latched diag never carried "answer received"
        //      (the 2026-11-10 CLK-LX2 stall signature — candidates
        //      flowing, reads dead), the report now says the kid's CLOUD
        //      LINK stalled and drops the wrong "try mobile data" advice;
        //      a refused retry-offer publish gets its own line too.
        //      Relay-vs-direct itself is unchanged (relay remains a
        //      fully working path, just honest-labeled since v1.23.41).
        // NO wire change, NO rules change, NO manifest change.
        // v1.23.45 — the REALTIME REPORT-ONLY NINE, completed (the v1.23.43
        //      audit's deferred items): ownerIce publish ladder (R-1),
        //      old-kid answer-receipt fallback markers (R-2), terminal-doc
        //      snapshot race — kid grace + owner Missing-detection belt
        //      (R-3), control command seq dedupe kid-side + ack dedupe
        //      owner-side (R-4), screen-session uplink telemetry (R-5),
        //      clock-skew-safe 24 h TTL on every delivery path (R-6), the
        //      two-phase in-progress/confirmed dedupe — a mid-dispatch
        //      process death now re-fires in ~90 s instead of losing the
        //      command for 30 min (R-7), the FcmService dead main-thread
        //      singleton touch removed (R-8), and the realtime teardown
        //      LIVE-active audio-route mirror guard (R-9).
        // v1.23.46 — the FULL-PROJECT AUDIT'S TWELVE HIGH FINDINGS, every
        //      one verified against this tree and fixed: F-08 callrec stop
        //      order, F-07 teardown CAS, F-09 peek chunk ceiling +
        //      settle-order, F-11 alarm prepare-race generation, F-05 the
        //      placebo settings removed, F-12 CI refuses the account-wide
        //      CF token, F-10 device-switch state reset, F-03 gesture store
        //      Keystore-sealed, F-04/F-25 PIN RSA-sealed + scrubbed on
        //      every terminal, F-06 location + breadcrumbs sealed, F-01
        //      enc1 window closed by awaitRealKey + loud logcat, F-15
        //      PBKDF2 600k + pre600 twins + Keystore-sealed DataStore keys
        //      + complete signOut clear, F-02 kid-role send rejection.
        //
        //      v1.23.47 (the full-project audit's MEDIUM train — "Full all
        //      complete kore fix koro"): every remaining P1 finding,
        //      verified one by one against this tree and fixed — F-13 the
        //      six unbounded Firestore RPCs bounded, F-14 the dead
        //      retryPendingDelivered re-queue made live (Result inspected),
        //      F-16 the account-link key memory-only on wrap failure (no
        //      plaintext PKCS#8), F-17 observeDoc supervised re-attach +
        //      loud drop logging, F-19 the RealtimeService generation bump
        //      moved BEFORE the lock acquire, F-20 the pong watchdog
        //      epoch-guarded + teardown retires the pc generation, F-21
        //      stopControl completes("cancelled") (the L-28 port), F-22 the
        //      unlock-replay setupWake + session-token ports, F-23 the TURN
        //      cache sealed at rest, F-24 the 4th stats walker consolidated
        //      into SelectedPairStats + the owner flush settle pause, F-26
        //      the pending-audio/callrec-meta drop+loud-log policy, F-27
        //      the call-rec .amr sealed at rest (chunked GCM), F-28 the
        //      FileService acquire-before-capture lock fix + AudioService
        //      lock held through the upload tail, F-29 GPS request 3s->10s,
        //      F-30 onCleared orphan stops (tracking + live), F-31 the
        //      fresh-LIVE frame reset, F-32 the observeStatus 10-min
        //      give-up + last-chance read, F-33 the photo drain-window
        //      read-before-wipe, F-35 the permission chain bounded to the
        //      owner-arm window + the App-Info wedge exit, F-36 the chain
        //      state rememberSaveable, F-37 KidStatusScreen full-build
        //      only, F-38 the red FAB long-press gate, F-39 the qibla
        //      declination, F-40 the Vercel /api/health probe + CI smoke,
        //      F-41 the Vercel opaque 500 + doc-createdAt ts, F-42 the
        //      README/FIREBASE_SETUP/BUILD_RELEASE documentation pass, F-43
        //      the vercel-backend exact pin + lockfile (the Android BOM
        //      refresh rides its own train — no local SDK here, a Compose
        //      bump must be compile-gated alone), F-44 the debug-sign
        //      fallback opt-in (-PallowDebugSignedRelease). LOW: a signal
        //      doc without createdAt now reads expired.
        //
        //      v1.23.48 (owner field report): F-38 REVERTED — the red
        //      shield FAB is ONE-TAP again (v1.23.2's owner spec). The
        //      v1.23.47 long-press gate was the audit's call, not the
        //      owner's, and it broke the setup flow twice over: the tap
        //      no longer opened the Setup screen, and with no
        //      requestOwnerArm() from the tap, F-35's 10-minute arm
        //      window never opened so the permission chain stopped
        //      asking entirely ("Abar kono permission chasse na").
        //      F-35/F-36/F-37 themselves stay — the arm window still
        //      bounds the every-entry auto-fire (the arm now comes from
        //      the working tap), and KidStatusScreen stays full-build
        //      only.
        // v1.23.49 (audit round 2): F-18's four small concurrency/leak
        //      items (the one P1 the v1.23.47 train missed), the F-41
        //      remainder (Vercel App Check port), the F-13 leftover trio
        //      (dead getSignalPayload deleted; deleteSignal /
        //      clearSignalPayload / clearSignalMessageField bounded), and
        //      the F-05 string-resource stragglers.
        // v1.23.50 (snapshot full-flow audit): SN-N1 the push trigger now
        //      attaches X-Firebase-AppCheck (the ENFORCE_APP_CHECK flip
        //      would have 403'd every push); SN-N3 the capture privacy
        //      sweeps bounded + moved off the observer-attach critical
        //      path (snapshot / screenshot / audio); SN-N2 the 30 s
        //      second-photo grace -> 60 s + a bounded last-chance doc read
        //      before finalizing (slow-link back photo no longer orphaned).
        //
        // v1.23.52 (realtime full-flow audit — 34 of 35 findings fixed,
        //      LV-5 verified NOT a bug and skipped with reasoning): the
        //      three HIGHs — LV-2 LiveStreamService wake locks are taken
        //      FRESH every stream (R-LOCK pattern) + a Wi-Fi lock, so a
        //      replacing stream can no longer ride a 9-minutes-spent CPU
        //      deadline into doze; LV-4 a straggler chunk after STOP LIVE
        //      can no longer build a leaked AudioTrack / re-grab the audio
        //      route (engine stop-latch + epoch-guarded delayed stop that
        //      also lets the reorder-flush tail actually play — LV-11);
        //      UG-1 replay refuses trails recorded on a DIFFERENT phone
        //      (positions do not transfer, wrong-PIN burn) + the list
        //      marks them. The MEDIUMs: LV-1 stop/start window zombie
        //      (stop-generation latch), LV-3 cameraGate finally covers the
        //      bind ladder, LV-6 stale-stop guard on SignalClock, LV-7 LIVE
        //      chunk listener re-attach ladder, LV-8 give-up session
        //      auto-closes after 60 s, LV-9 refused/zero-silence mic fails
        //      honestly, LV-13 coalescing window covers the full 7x25 s
        //      wake burst, UG-2 pre-replay keyguard query (lockq), UG-3
        //      adaptive ugrec chunking under the old 12 KB cap, UG-4
        //      assembled-steps cap, UG-5 pull quiescence ladder in BOTH
        //      screens (autoUnlock's inline pull had it too), UG-6 the
        //      kid announces its trail count -> honest incomplete verdict,
        //      UG-9 injected unlocks can't poison trails (the PatternRecorder
        //      M-37 guard, ported), UG-10 unique tmp files (concurrent
        //      writers), UG-12 structured proven flag outranks the
        //      kid-controlled name, UG-14 store_corrupt is an honest
        //      failure not "no trails", CT-1 'cancelled' counted as
        //      aborted, CT-2 session-frozen target. The LOWs: LV-10 decode
        //      streak + doc delete, LV-12 mid-session sample-rate change
        //      recreates the track, LV-14 chunk docs carry expiresAt (the
        //      30-min TTL cron bounds orphans to ~35 min instead of 26 h),
        //      LV-15 generation-tagged chunk counter, RT-1 seven owner-side
        //      failure paths mark their terminal doc so stop() cannot
        //      overwrite the autopsy, RT-2 offer-snapshot candidates are
        //      buffered while the pc builds, RT-3 kid-aware-9 rules bound
        //      every rt_sessions kid-writable field, UG-8 three-consecutive-
        //      failure replay abort, UG-11 stale tmp sweep, UG-13 chunk
        //      provenance first-wins + mismatch drop, UG-15 digit-storm
        //      poison. Tests: +9 JVM (protocol/store/recorder) +6 rules
        //      emulator suites.
        // v1.23.58 CONSECUTIVE-COMMAND FIX (owner report: "screenshot
        //      ashar shathe shathe abar pathale ar ashe na — photo
        //      ashtese na, bolche phone deep sleep e ache"): a command
        //      sent seconds after a successful one was still being lost
        //      on the warm kid phone. The v1.23.40 wake-nudge design was
        //      sound but its recovery leg (presenceTick -> catchUp) was
        //      THROTTLED OUT by the 4-min catch-up window exactly when it
        //      mattered — command A's FCM wake burned the slot, and the
        //      nudge that landed minutes later caught up NOTHING. KID-SIDE
        //      complement (owner nudge ladder untouched): catchUp(force)
        //      lane gated by FORCED_CATCHUP_MIN_GAP_MS=20 s instead of the
        //      4-min window (pure gate fn, JVM-tested); the wake-nudge
        //      handler itself now forces ONE bounded catch-up the moment
        //      the nudge lands; a post-signal sweep (10 s, coalesced,
        //      forced) runs after EVERY dispatched signal so a follow-up
        //      command written during the previous one's processing (or a
        //      watch-stream bounce under the upload burst) is re-read in
        //      seconds, not at the next 15-min heartbeat; listener
        //      reattach sweeps force too; listener-path deliveries refresh
        //      presence (honest lastSeen — CHECK CONNECTION stops crying
        //      "deeply asleep" about a phone that just worked). Both
        //      phones should update (the kid side carries the fix; the
        //      owner's existing nudge ladder finally gets a recovery leg).
        // v1.23.59 (RT-D — THE BRIDGE BECOMES THE LANE): the 2026-11-13
        //      field report on v1.23.58 closed the RT-C gap analysis —
        //      the kid could READ the session and REPORT its death over
        //      the HTTPS bridge, but publishOffer / addKidCandidates /
        //      setKidIce were DIRECT-ONLY, so a gRPC-dead session could
        //      never complete; the screenshot/photo/audio RESULT writes
        //      rode the dead channel into upload-timeout; catch-up's
        //      page-0 query had no HTTPS lane; and the heartbeat's
        //      lastSeen had NO lane at all when the paired doc 409s the
        //      pairing channel (the false "phone is deeply asleep").
        //      This release makes the bridge the lane everywhere:
        //      D1 offer/kidIce/candidate appends (atomic, kid-aware-9
        //      caps mirrored, rate limit 60->150), D2 the sig-bridge
        //      result writes (screenshot ladder 25+10 -> 20+8+bridge 12,
        //      photos, audio, honest failures, photo-set marker),
        //      D3 the sig-bridge/pending catch-up fallback, D4 the
        //      dev-bridge presence refresh (server-stamped lastSeen).
        //      BOTH phones must update: the kid carries the lanes, the
        //      owner's CHECK banner + wait cards read the honest state.
        // v1.23.60 (RT-E) — THE LAST DIRECT-ONLY KID WRITES GET THEIR
        // OUT-OF-BAND ESCAPE. The 2026-11-13/14 field pattern: RT-C/RT-D
        // cured signaling, results, recordings and presence, but three
        // write lanes still rode the shared gRPC channel that the BD
        // carrier NAT silently black-holes:
        //   E1 LIVE fallback chunks (audio / video / screen) + the file
        //      manager's chunked downloads — /api/live-bridge/write, a
        //      per-stream STICKY lane (direct 20 s once, then every later
        //      chunk rides plain HTTPS immediately; create-only + did
        //      match make retries idempotent; the exact v1.19.9 hybrid
        //      doc shape, every field server-stamped but the ciphertext);
        //      the download's done marker follows on the sig-bridge
        //      (updateSignalFileDoneResilient).
        //   E2 the tracking location write — the dev-bridge's locEnc lane
        //      (own rate bucket 60/5 min, locationUpdatedAt SERVER-stamped;
        //      LocationService's ceiling 15 -> 25 s so the ladder fits).
        //   E3 the pure delivered ack — markSignalDelivered now falls back
        //      to {status: delivered, deliveredAt: true} on the sig-bridge,
        //      where the Worker re-runs the SS-1 terminal gate on its own
        //      doc read (a pure ack can never resurrect a failed command)
        //      and stamps deliveredAt from its own clock.
        //      BOTH phones must update: the kid carries the lanes; the
        //      owner's LIVE card / map / report ages read the honest state.
        // v1.23.61 (audit round-07 execution — "banner bade shob gula"):
        //      the deep-audit fix train + strength ideas, banner excluded:
        //   DA-1 the screenshot kick-gate was DEAD CODE (runCatching
        //      swallowed the timeout inside withTimeoutOrNull, so the
        //      `res == null` discriminator never fired) — the repo's
        //      updateSignalScreenshotBounded makes the deadline a java
        //      TimeoutException failure isRpcTimeout discriminates on;
        //   DA-3 every bridge POST moved to ONE shared OkHttp transport
        //      (BridgeTransport) — HttpURLConnection has NO write timeout,
        //      so a stalled ~900 KB live-chunk/recording write parked its
        //      thread up to the kernel's ~15 min TCP ceiling, immune to
        //      coroutine cancellation; OkHttp's writeTimeout + callTimeout
        //      + enqueue-with-cancel wiring bounds the whole call;
        //   RT-F (idea 4) the OWNER's reads get the out-of-band lane at
        //      last: /api/read-bridge/get (signals | rt_sessions |
        //      devices, role/ownership-bound) backs the last-chance
        //      result reads, the realtime answer poll (readSession
        //      -> readSessionResilient), the CHECK device peek, and a
        //      starved-chunk POLLER inside observeLiveChunks (3 s cadence
        //      when the listener goes quiet, shared dedup gate);
        //   idea 2 channel telemetry: BridgeTelemetry counts stalls /
        //      bridge rescues / kicks per process, the heartbeat ships it
        //      as btel on the device doc, CHECK renders the receiver's
        //      cloud-link line (lastSeen alone cannot see a phone living
        //      on the rescue lane — the bridge keeps lastSeen fresh);
        //   idea 3 proactive self-heal: two consecutive heartbeat direct
        //      timeouts kick the Firestore channel between heartbeats;
        //   idea 5 the R2 media lane ships as worker routes + app client
        //      (staged: 503 r2_not_configured until the bucket binding
        //      exists); idea 7 App Check verdict counters + the
        //      owner-only /api/appcheck-stats readout; idea 8 the zombie
        //      device sweep (30-day-stale kid docs with no push token).
        //      Worker twin-fixes: DA-2 dev-bridge locEnc lane metering
        //      (the shared 30/5-min bucket was exhausted by a moving
        //      tracker's 10 s cadence — the "deeply asleep" lie again),
        //      DA-4 transactional candidate appends, DA-5 tighter
        //      live-parent cache.
        // v1.23.62 (RT-H) — THE R2 MEDIA LANE DOWNLOAD (the RT-G bucket
        //      went live 2026-11-16, deploy #79): the file manager's
        //      chunked downloads switch their PAYLOAD from Firestore chunk
        //      docs (1 MB doc cap → 512 KB chunks, 20 MB ceiling) to R2
        //      objects (8 MB chunks, 64 MB ceiling) with did-namespaced
        //      create-only keys "<did>/<signalId>/<seq>". Per-chunk TINY
        //      empty notification docs keep the owner's live progress UX
        //      + settle flow identical; the done marker stamps lane:"r2".
        //      LANE PICK: the owner appends "|r2=1" to the command path
        //      ONLY when the kid's device doc reports >= 1.23.62 (the
        //      peek "|pos=" pattern) — mixed-version pairs keep the old
        //      Firestore lane on BOTH sides, so any rollout order works.
        //      Idempotence: a retried put that hits the create-only 409
        //      already_exists counts as success. Owner settle re-pulls
        //      missing seqs from R2 (6-min budget); cleanup deletes the
        //      objects (best-effort; the Worker's 7-day cron is the
        //      backstop). Peek stays on Firestore (single ~200 KB chunk,
        //      latency-sensitive — no reason to move it).
        // v1.23.64 — THE OWNER'S THREE ASKS, one train:
        //      (1) BLACKOUT IS GONE. The whole v1.23.63 feature is
        //      reverted (package, manifest, signal type, device-doc
        //      field, settings key, boot re-arm, presence ensure, the
        //      "arm" key, the "ctlarm" line, both owner UIs). "Blackout
        //      feature er kono dorkar nai."
        //      (2) CONTROL GOES NORMAL-BY-DEFAULT: the kid's phone sees
        //      an ordinary, fully-usable display for the whole session
        //      ("na hole kono poriborton kid er pabe na") — the wake
        //      lock is SCREEN_BRIGHT|ACQUIRE_CAUSES_WAKEUP and the 1px
        //      DimWakeActivity holds BRIGHTNESS_OVERRIDE_NONE. The
        //      owner's new DIM button (the "dim" key / control screen
        //      toggle, the pair of "bright") drops it to the proven
        //      near-black stealth until LIGHT or session end — the
        //      DimWakeActivity collects RealtimeService's
        //      controlDisplayDim flow live, so flips are instant.
        //      (3) THE "captures still arrive (slower)" FIX, kid side,
        //      both halves of the path: a channel that stalled within
        //      the last 20 min (BridgeTelemetry.stalledRecently — the
        //      heartbeat keeps it fresh on a long-degraded BD-NAT phone)
        //      takes the FAST upload lane (6 s direct probe + kick +
        //      12 s bridge instead of 20 + 8 + 12), and
        //      SignalsListener's degraded watch polls the Worker's
        //      /api/sig-bridge/pending every 15 s while degraded
        //      (force-past the 60 s gate; ~20/5 min, inside the
        //      Worker's 60/5-min sigbridge bucket) so a capture COMMAND
        //      lands in <=~15 s even with the direct listener dead and
        //      FCM ROM-throttled. Result writes ride dispatchFromCatchUp
        //      (terminal/TTL/dedupe/rt gates all apply).
        //
        //      v1.23.65 (captures-faster round 2 — the 2026-11-16 field
        //      report "snapshot ar screenshot nite akhon onek shomoy
        //      lagse", taken ON v1.23.64): the kid channel line read
        //      "WEAK — 90 stalls, 622 bridge rescues, last stall 1 min
        //      ago" yet photos took MINUTES — the PHOTO lane never got
        //      the v1.23.64 fast lane (2 x 45 s direct stalls per lens,
        //      sequential lenses, no stamp, no kick: front ~91 s + back
        //      ~91 s before the bridge rescued each). THE FIX, one
        //      shared decision both lanes key on now
        //      (CaptureUploadPlanner, pure + JVM-pinned):
        //        stall minutes old  -> BRIDGE_NOW (no direct attempt);
        //        stall 3-20 min old -> 6 s probe + bridge;
        //        healthy/aged-out   -> bounded ladder (photos 45 + 20
        //                             with stamp+kick between, bridge
        //                             last) — a photo timeout now ALSO
        //                             stamps BridgeTelemetry (the photo
        //                             path used to contribute none).
        //      The photo bridge's inner call ceiling rises 15 s -> 40 s
        //      (PHOTO_CALL_TIMEOUT_MS — the DA-3 audio reasoning one
        //      size down; the old 15 s default killed big-photo bridge
        //      writes while the caller's 45 s outer budget still had
        //      room). Expected field latency on the degraded phone:
        //      photos ~3-4 MIN -> ~20-40 s; screenshots ~15-25 s ->
        //      ~6-14 s.
        // v1.23.66: the last-stall STAMP now survives process death
        //      (SharedPreferences-seeded fast lane — ROM battery savers
        //      kill the kid process several times a day, and every restart
        //      used to re-arm NOTHING, so the first capture of each new
        //      process re-paid the full 45 s + kick + 20 s direct ladder
        //      on the permanently-degraded BD-NAT channel). Expected
        //      field latency: the FIRST snapshot/screenshot after every
        //      process restart drops from ~60-70 s to ~6-14 s on the
        //      degraded phone; healthy phones are unchanged (the seed
        //      ages out through the planner's own 20-min window).
        // v1.23.67 (deep-review parity): the SCREENSHOT bridge lane gets
        //      the budget the photo lane received in v1.23.65 — the same
        //      ~440 KB enc3 envelope class was still riding a 12 s outer
        //      / 15 s inner bound, and on the permanently-BRIDGE_NOW
        //      field phone that bridge is the screenshot's ONLY attempt:
        //      a slow-but-alive uplink moment killed the write (owner saw
        //      screenshot_upload_timeout) while the owner's own nudge
        //      ladder would have kept reading the doc for ~5 more minutes.
        //      Inner ceiling SCREENSHOT_CALL_TIMEOUT_MS = 35 s, outer
        //      12 s -> 30 s. Expected field effect: screenshots stop
        //      dying on slow-uplink moments; healthy-channel latency
        //      unchanged (the bridge is still last-resort there).
        // v1.23.68 (the 2026-11-17 "83 s wait" field report, round 3):
        //      with every ladder fixed, the remaining latency is BYTES and
        //      the command blind window. (1) PAYLOAD DIET: photo raw cap
        //      330 K -> 240 K, screenshot 320 K -> 240 K (envelopes
        //      ~440 K -> ~320 K, -25..27% uplink time per capture — on
        //      the field kid's weak 4G uplink that is 10-20 s saved PER
        //      photo even on the BRIDGE_NOW fast lane). (2) ALWAYS-ON
        //      SLOW POLL: kid builds poll /api/sig-bridge/pending every
        //      ~45 s REGARDLESS of stall telemetry, closing the
        //      FCM-throttled + listener-black-holed + no-stamp-yet hole
        //      that used to wait for the 15-min heartbeat (worst-case
        //      command delay ~45 s). (3) HONEST VERSION LINE: the owner's
        //      CHECK card now shows the RECEIVER'S appVersion next to the
        //      channel line — a stale kid build (pre-v1.23.65: no photo
        //      fast lane) self-diagnoses in one screenshot instead of
        //      looking like the fix "not working". (4) First-lens settle
        //      400 ms -> 250 ms. Expected field latency on the degraded
        //      kid: first photo ~40-80 s -> ~15-35 s; screenshots
        //      ~25-40 s -> ~15-25 s; command blind window 15 min -> 45 s.
        // v1.23.69 (the stability round — "aro strong aro stable"): 20
        //      deep-review fixes, none of them latency work — all of them
        //      "the app must not die / must not lose data / must not burn
        //      battery". CRASH CLASS: AlarmService's sticky-restart branch
        //      satisfies the FGS contract before stopping (the
        //      whole-process RemoteServiceException on kid phones); the
        //      capture executor swallows post-shutdown framework
        //      deliveries instead of throwing RejectedExecutionException
        //      on the MAIN thread; the kid's relay-retry builds its
        //      replacement engine inside runCatching (EglBase.create()
        //      failures on the WebRTC native thread used to kill the
        //      monitored phone at the exact moment its link was dying);
        //      the engine's last unguarded enqueue (start) now rides the
        //      rejection-swallowing post(). ANR CLASS: the 2x600k PBKDF2
        //      account-key derivations leave the main thread (every first
        //      setup + re-sign-in blocked it for seconds); SettingsStore's
        //      Keystore envelope opens leave the collecting thread (the
        //      siren's critical path collected them on Main). DATA-LOSS
        //      CLASS: a marker-less v1.21.5-v1.22.12 queue envelope that
        //      fails its decrypt can no longer be read as "plaintext" and
        //      uploaded as the audio (ASCII plausibility gate — Corrupt
        //      instead, every caller already drops that honestly); a call
        //      recording whose audio hits a TRANSIENT open failure (fd
        //      exhaustion / EIO) is retried instead of deleted forever
        //      (3-day bound); the config-change recreation of the camera
        //      trampoline can no longer double-dispatch the command
        //      (camera_busy written over a working capture, double sirens).
        //      RELIABILITY CLASS: the upload wake lock covers the whole
        //      58 s worst-case ladder it was sized for in v1.23.15 (the
        //      45 s cap was releasing the CPU mid-bridge-POST);
        //      attempt-2 terminal paths cancel the session scope directly
        //      (no more 3-min hot mic on dead channels); the wifi lock
        //      generation is atomic (a stale timer can no longer release
        //      the live session's lock); dc.send()'s Boolean is honored
        //      (acks/ugrec chunks no longer silently vanish); the unlock
        //      pull is paced + aborts on a dead engine; a superseded
        //      snooze's PendingIntent is cancelled when a fresh alarm
        //      consumes it (no more re-ringing after STOP); the pending-
        //      audio queue honors the bridge's not_found verdict (no more
        //      infinite retry loops burning battery); callrec sync
        //      counters count only successful wipes, lying metas are
        //      evicted, and the trail-append RMW is serialized. Tests:
        //      +2 JVM suites (StabilityBudgetTest, PendingAudioLegacyGate
        //      Test) pinning the new budgets and the ASCII gate.
        // v1.23.71 (audit skip-list closure — "shob complete koro"): the
        //      two findings deliberately parked in v1.23.70 as by-design
        //      are now fixed too, because each hid a real dishonesty.
        //      (1) MediaKeyStore error-vs-empty: /api/key answering 5xx
        //      used to be flattened into "no keys", which made the OWNER's
        //      ensureAllKeys return TRUE on a refused Worker — the key
        //      ring looked ensured when it wasn't. Non-200 now throws, so
        //      every caller gets the honest Result.failure (same
        //      retry-next-tick behavior, truthful signal; the kid's
        //      enc2/enc1 launch fallback is untouched). (2) Worker push
        //      lane createdAt fallback: a signals doc with a missing or
        //      unparseable createdAt used to push ts=Date.now() — the FCM
        //      lane fabricated freshness for a doc the catch-up lane
        //      (v1.23.47: age-unknown = expired) would have refused. Both
        //      lanes now agree: ts=0, the app's expiry gate drops it.
        //      Legit docs never reach either arm (serverTimestamp since
        //      v1.23.51; the bridge lanes stamp nowIso). The rules
        //      hygiene edit (isKid/myDid Map.get) rides the same
        //      v1.23.71 test-gated deploy_rules=true pass.
        //      v1.23.72 (mic handover): LIVE↔realtime displacement now
        //      settles BOTH ways — a displaced realtime session releases
        //      WebRTC's audio module asynchronously, and the settle used to
        //      be one-shot-only, so a LIVE audio start right after the owner
        //      muted/stopped a realtime call raced the release and died
        //      instantly with live_audio_mic_failed. streamAudio gains a
        //      2-retry startRecording ladder (750 ms apart, AudioRecord
        //      recreated when the HAL de-initializes the refused instance);
        //      live_audio_mic_muted gets an owner-side text (used to leak
        //      the raw reason string into the dialog).
        //      v1.23.73 (field-audit round): 11 fixes from the user's audit
        //      list, each verified against this exact tree first:
        //      BE-01 = FALSE ALARM (the '[REDACTED:ssh_private_key]' in
        //      worker.js pemToBinary was a display-redaction artifact of the
        //      audit viewer — the real file greps REDACTED:0 / BEGIN:1 and
        //      production bridges/TURN/push demonstrably work);
        //      BE-02 + BE-03 = REAL, fixed (ownerEmailOk gate on
        //      read-bridge/get + media/get + media/delete — anonymous
        //      "non-kid" identities are no longer treated as the owner;
        //      negative tests added, all 15 worker suites green);
        //      UI-01 = REAL, fixed (guardOwnPhoneTarget on wipe/lock/PIN +
        //      camera-block row — the PowerViewModel v1.23.57 U-2 guard
        //      ported to the MONITOR tab);
        //      FR-01/SL-01/FB-03 = REAL, fixed (the six unbounded .await()
        //      functions bounded via boundedSignalWrite/withTimeout);
        //      AUD-01 = REAL, fixed (snooze persisted-id read BEFORE the
        //      pref clear); FR-03 = REAL, fixed (expiresAt from
        //      SignalClock, not the owner wall clock); STO-05 = REAL, fixed
        //      (real cached FCM token re-verified every pass — dead
        //      rotations no longer wait for a reboot); SND-01 = REAL, fixed
        //      (realtime wake-retry target bound at loop start, the LIVE
        //      fix ported); FB-01 = REAL, fixed (pair-poll backoff gate
        //      moved BEFORE the serving fetch); FB-02 = REAL, fixed
        //      (credential-doc delete under NonCancellable +
        //      CancellationException rethrown); APP-01 = REAL, fixed
        //      (com.hihonor.systemmanager <queries> entry); APP-02 = REAL,
        //      fixed (optional permission steps skip instead of halting the
        //      chain — denial branch AND return-check branch).
        //      P2 batch (STO-01/03, AUD-03, BE-04, SND-05, MED-01, FR-12,
        //      UI-02) intentionally deferred to the next round.
        //
        // v1.23.74 (fix #1 of the P2 round — the "network full but photos
        //      won't upload" field fix, 2026-11-19 06:24 screenshot):
        //      the photo bridge tail is a real ladder now — attempt 1 at a
        //      RAISED 60 s whole-call ceiling (a ~440 KB enc3 envelope on a
        //      congested BD 4G uplink legitimately needs 35-60 s of pure
        //      transfer; the old 40 s ceiling killed the write mid-transfer
        //      while "full bars" said nothing about uplink THROUGHPUT),
        //      then on TIMEOUT a shrunk (~150 KB raw) retry at 45 s, on
        //      FAST REJECT a same-bytes retry after a 3 s settle. Honest
        //      reasons end to end: photo_upload_timeout (kid marker +
        //      per-lens front/back_upload_timeout + the owner's banner and
        //      missing-photo tails now say "internet too slow" truthfully)
        //      vs photo_upload_failed (relay refused). Pure ladder logic
        //      pinned by PhotoUploadPlannerTest.
        //
        // v1.23.75 (P2 fixes #2-#7, one release, separate commits):
        //      BE-04 = REAL, fixed (liveness stamps are SERVER time —
        //      pingDevice/registration lastSeen+updatedAt+createdAt now
        //      FieldValue.serverTimestamp(); the worker clamps future-
        //      dated lastSeen in the pairing rebind guard (the permanent
        //      device_linked 409) and the silence watchdog gained a
        //      future-clock pass that alerts "clock set ahead" kid docs);
        //      STO-03 = REAL, fixed (AtomicWrite.writeBytesVerified —
        //      OwnerMediaStore/OwnerCallRecStore stop trusting presence+
        //      size, the same-size CBR false-positive that wiped the only
        //      copy; AtomicWriteTest pins the trap);
        //      STO-01 = REAL, fixed (fsync'd tmp write before every rename
        //      + best-effort parent-dir sync in AtomicWrite);
        //      SND-05 = REAL, fixed (the five plain LIVE-lane collections
        //      are concurrent now — CopyOnWrite x3 + newKeySet +
        //      ConcurrentHashMap; STOP LIVE can no longer CME);
        //      AUD-03 = REAL, fixed (call-rec finalize snapshots
        //      currentSource BEFORE the slow CallLog match — a rapid
        //      redial can no longer write call B's source into call A's
        //      meta or pin the wrong source);
        //      MED-01 = REAL, fixed (MediaLaneClient.put folds the
        //      create-only 409 already_exists into SUCCESS via the
        //      JVM-tested parsePutAccepted; FileService's private string-
        //      sniff retired).
        //      FR-12 + UI-02: STILL DEFERRED — the audit line text was
        //      lost from the session history; they need the owner to
        //      paste the original findings before touching code.
        //
        // v1.23.76 (the reconstruction round — the report's remaining
        //      REAL items, verified against the tree before fixing):
        //      FR-12 RECONSTRUCTED = the LAST unbounded kid-dispatch
        //      report write (updateSignalFileList: bare .await(), no
        //      bridge twin — a BD-NAT stall parked the browse forever:
        //      no listing, no honest failure, FileService's finally
        //      never ran). Now boundedSignalWrite(20 s) +
        //      updateSignalFileListViaBridge + the Resilient wrapper
        //      (the fileDone RT-E shape); RecBridge.mergeStateResilient
        //      bounds its direct leg (the badge-merge bridge escalation
        //      was unreachable on the exact channel it exists for);
        //      markSignalDelivered's SS-1 gate is a TRANSACTION now
        //      (read-then-write was not atomic; the Worker bridge twin
        //      always was); the eight clear*Field privacy wipes +
        //      setDeviceOwnerLabel/deleteDevice/pingFirestore are
        //      bounded (F-3); the dead unbounded
        //      updateSignalImages/Photo/Screenshot trio deleted.
        //      UI-02 RECONSTRUCTED = the unfinished picker-switch class:
        //      handleTargetSwitch on capture/reports/fileManager (S-1
        //      had it for tracking only) + the requesting flags in the
        //      F-10 clear + frozen request targets in the report send
        //      windows + stored report gates (one live observer per
        //      feature) + observeStatus's ownsBar arbitration (a
        //      superseded observer can no longer overwrite the bar) +
        //      the reports success branches speak only while their
        //      feature owns the bar.
        //      BACKEND: Vercel send.js ts=0 parity with the Worker
        //      (missing createdAt no longer fabricates Date.now()
        //      freshness — the two backends agree on exactly the docs
        //      the app's own catch-up lane refuses); media/put is a
        //      CONDITIONAL R2 write (If-None-Match '*' — the head-then-
        //      put race's loser gets an honest 409 instead of clobbering
        //      the winner's bytes, with a disambiguating head so a
        //      refused-over-absent write is a loud 500, never a silent
        //      capture loss); /api/health (Worker + Vercel) returns a
        //      generic class to anonymous probers (the honest OAuth
        //      reason stays in the log — L-76); CI: push-ts-lane.mjs in
        //      the deploy unit-test gate + the KV fail-open strip
        //      deletes ONLY the kv_namespaces block (the old sed-to-EOF
        //      took the R2 binding with it -> silent media 503s).
        //
        // v1.23.77 (the deep-audit completion round — every remaining
        //      open finding from the fresh-pull audit, fixed and
        //      self-reviewed):
        //      KID-PHONE SLOWNESS (the user's field report): the v1.23.68
        //      always-on sig-bridge poll now backs off 45s -> 90s -> 180s
        //      after 5 empty polls (reset on any result or stall; the 15s
        //      degraded lane unchanged); the presence tick is de-duped
        //      across its FOUR drivers (PresenceTickGate, 10-min window —
        //      alarm + worker + FCM no longer triple-run the same 8-10
        //      RPC tick); the kid a11y notificationTimeout 100 -> 300 ms
        //      (system-wide content-change IPC pressure); the FCM
        //      real-token re-verify throttled to 6 h (was every pass —
        //      GMS-poor phones stretched every tick toward its 10 s
        //      ceiling).
        //      SECURITY: pair/register unlinked-pending takeover gets a
        //      temporal gate (holder liveness < 10 min -> 409) + a 30-min
        //      rebind cooldown (env-tunable, negative tests added; 14/14
        //      worker suites green); the plaintext-PIN fallback's doc now
        //      carries a 15-min expiresAt (was 26 h at the TTL cron's
        //      mercy); MediaKeyStore no longer persists the whole key
        //      ring plaintext when the Keystore is broken (in-memory
        //      only; /api/key re-fetches).
        //      DATA LOSS / HONESTY: call-rec finalize is guarded against
        //      the second-stop cancellation (finalizeInFlight — the meta
        //      write can no longer be cancelled mid-flight into
        //      sweepOrphans' delete); a stop()-threw 3GP is no longer
        //      uploaded as playable audio; the live-screen pump locks the
        //      display back off ~15 s after the last frame (the beacon);
        //      a permanently undecodable call-rec chunk is blacklisted
        //      after 3 passes (was re-downloaded forever); ugrec chunks
        //      are sized PER CHUNK (a tap-heavy opening no longer blows
        //      the wire target on the fat path chunks old owners drop);
        //      a missing swipe/path "d" rejects as bad_message.
        //      RACES: LiveStreamService ghost displacement (currentKind
        //      cleared at stream end + stop latched at call time with a
        //      generation re-check — a warm-hold corpse can no longer
        //      cancel a just-started successor); RealtimeService
        //      runningKind cleared at session end + eScope cancelled at
        //      takeover + takeControlDisplayLock synchronized + the
        //      E-path engine build runCatching-guarded; RealtimeClient DC
        //      observers epoch-guarded (native UAF window) +
        //      appliedCandidates locked (a rebuild can no longer strand a
        //      consumed candidate) + observerLosses reset on healthy
        //      re-attach; RealtimeEngine senders check nativesFreed before
        //      native calls; the owner's rt read ladder skips the
        //      guaranteed-403 kid-bridge hop (AppMode.KID branch).
        //      UI: capture send windows freeze their target (the reports
        //      requestTarget port — a picker switch mid-send can no
        //      longer attach the OLD phone's observers under the NEW
        //      selection; nudge ladders bound at arm time);
        //      applyDevices/linkAccount/watchLinkOutcome atomic _ui.update;
        //      tracking pickup watchdog (10 min); the mute in-flight text
        //      no longer renders as resolved green; the LIVE card's
        //      delivered watchdog now also fires when chunks arrived but
        //      NONE decoded; still images decode with inSampleSize (was
        //      full-sensor ~12.6 MB each); formatFileSize decimal units;
        //      download/peek timeout ceilings cancel their gates; dead
        //      saveDownloadedFile + the auto-pass guard wired.
        //      INFRA: boundedSignalWrite rethrows CancellationException
        //      (the R-4 rule; markSignalStopped same); the six
        //      withTimeoutOrNull{runCatching{}} sites in the presence
        //      chain rethrow (a timeout now actually aborts the block);
        //      Breadcrumbs' two mutex-held RPCs bounded (8 s);
        //      listCallRecMetas queries metas only (callAt >= 0 — chunk
        //      bodies never download); clearPrevious* sweeps .limit(30);
        //      PendingAudioWorker KEEP-when-RUNNING (the v1.23.70 callrec
        //      fix ported); AdminPowers degraded reads skip keyguard
        //      keys (a broken read can no longer wipe the sibling
        //      keyguard blocks); ProcessedSignalsStore on
        //      elapsedRealtime + format v2 (NTP-jump-proof dedup);
        //      SignalHandler STOP scope + ambient duration parse
        //      structured-first (prose heuristics demoted to legacy
        //      fallback); PayloadCrypto awaitRealKey ceiling 2.5 -> 10 s
        //      (fewer permanent enc1 writes); audio wake margin 60 ->
        //      150 s (the bridge tail no longer outlives the lock);
        //      getDevices .limit(200); NotificationHelper id spacing
        //      collision-free; DimWakeActivity instance-counted isUp;
        //      CameraService replacement-stop no longer races the upload
        //      verdict; screenshot postDelayed dead-service re-check;
        //      rtStop clears the frame; the old-kid detector is
        //      session-bound.
        //
        // v1.23.78 (the "full network tarporo eita bole" field round —
        //      the photo upload refused on a perfect network):
        //      HONEST CLASSIFICATION: SignalBridgeClient now splits the
        //      two failure classes the old single IOException blurred —
        //      a BridgeRefusalException (the worker ANSWERED with an
        //      error body: rate_limited / not_found / bad_field /
        //      app_check_failed / unauthorized) vs a transport death (no
        //      HTTP answer: connect fail, the 30 s write gap, the
        //      callTimeout). The photo ladder's old elapsed-time
        //      classify() read a 30 s write-gap death — a LINK failure —
        //      as "the relay REFUSED the upload": the exact lie the
        //      owner field-reported with full bars. A no-answer failure
        //      now lands on the honest slow/broken-link verdict
        //      whatever its elapsed time.
        //      HONEST REASONS: the relay's refusal token rides the
        //      per-lens and set reasons (front_upload_failed_rate_limited
        //      … photo_upload_failed_gone — all under the 64-char wire
        //      cap) and the owner's banner maps each to its truthful,
        //      actionable text (wait out the rate window / cloud copy
        //      was cleaned / update the app / reopen the app).
        //      REASON-AWARE RETRY: rate_limited / gone / too_large are
        //      deterministic — the ladder skips the pointless 3 s
        //      settle retry, saving a rate bucket slot and an owner-side
        //      wait; transient classes keep the settle retry.
        //      WORKER: sig-bridge writes and pending polls get SEPARATE
        //      rate buckets (90/5-min writes, 60/5-min polls) — a
        //      bridge-resident kid's ~20 polls / 5 min no longer starve
        //      its own photo-ladder result writes into 429 (the
        //      "relay refused the upload on a full network" shape);
        //      discriminating worker tests added (27/28/29), 15/15
        //      suites green.
        //
        // v1.23.79 (the "Realtime, screenshot, Snapshot — ei 3 tar ei
        //      problem gula valo vabe thik koro" round): the three field
        //      reports of 2026-11-19/20 (22:01 CHECK REALTIME "network
        //      blocks the connection" with relay candidates on BOTH
        //      sides; 04:02 a photo refusal and a screenshot upload
        //      failure 11 s apart on a perfect network), each fixed at
        //      its root:
        //      REALTIME: the owner's connect deadline 35 s -> 50 s and
        //      the check's wake budget 45 s -> 60 s (RealtimeConstants) —
        //      the kid's whole relay-retry chain (late answer apply on a
        //      stalled read, watchdog E at +15 s, the relay-only rebuild,
        //      the owner re-answering) legitimately spans 35-60 s and the
        //      old 35 s shot sessions whose rescue was still in flight.
        //      The R-EXT extension budget 3 -> 5 (RealtimeClient) — the
        //      early marks (answer diag + first flushes) burned the whole
        //      budget before the retry's diag lines arrived. The verdict
        //      gains a 4th honest branch: kidDiag carrying "attempt 2"
        //      means the relay-only path WAS tried and this network
        //      refused it on every path — the banner now says the one
        //      field-proven fix (one phone on mobile data) instead of
        //      blaming the same-WiFi router.
        //      SCREENSHOT: the bridge tail is now the photo lane's full
        //      LADDER (attempt 1 at 60/65 s, on timeout a ~150 KB shrink
        //      retry at 45/50 s, on refusal a settle retry — honest
        //      "screenshot_upload_refused_<token>" reasons, deterministic
        //      tokens skip the doomed retry); UPLOAD_WAKE_CAP_MS 65 s ->
        //      150 s so the CPU lock covers the grown ladder (pinned by
        //      StabilityBudgetTest's new math).
        //      PHOTO (round 2): the Worker's three unmapped error strings
        //      now map to tokens — internal_error -> worker_error (the
        //      relay's OWN storage write failed; transient, retried),
        //      nothing_to_write -> empty, "Invalid JSON body" ->
        //      bad_payload — an unmapped refusal used to fold into the
        //      OLD combined "too slow or the relay refused" banner, which
        //      guessed between a network problem and a relay problem and
        //      named neither.
        // v1.23.80 (field report "emni i ektu por por alarm baje"): the
        // STALE-RING GUARD — an alarm/both command older than 10 min (the
        // owner's own give-up point) never rings again. Kills both field
        // shapes: the hours-late one-shot ring of a never-picked-up doc on
        // a stalled channel, and the ~30-45 min re-ring LOOP of a doc whose
        // delivered-mark failed both lanes (dead Firestore channel + a
        // refused bridge write — the same broken-session disease as the
        // "full network but the relay refused the upload" report). A stale
        // BOTH still shows its message notification; the hardened delivered
        // ladder lands the terminal that stops the safety nets re-serving
        // the doc. JVM-locked in StaleRingVerdictTest.
        // v1.23.81 (field report "Screenshot Snapshot 2 tar i upload
        // problem", proven LIVE with wrangler tail on the production
        // Worker): the ROOT CAUSE of the upload failures — and of the
        // delivered-mark failures behind the re-ring disease, and of the
        // owner's read ladders hammering — was ONE thing: the free
        // Firebase plan's 50K DAILY READ quota was exhausted, so EVERY
        // Firestore op through the Worker answered 429 "Quota exceeded."
        // while the banners blamed slow networks and storage hiccups.
        // THE QUOTA ROUND, both ends:
        //   Worker — every fs-backed lane answers a Firestore 429 with the
        //   honest 429 {error:'quota_exhausted'} instead of a generic 500;
        //   the pending poll gains a `since` watermark: a poll whose
        //   watermark covers the newest doc is answered from a LIMIT-1
        //   probe (1 read instead of up to 50) — the always-on 15 s poll
        //   was the single biggest burner (up to 5,760 50-doc pulls/day).
        //   App — the poller carries the watermark, backs off 5 min on a
        //   quota refusal (and 1 min on other refusals) instead of
        //   hammering a dead database every 15 s, the fallback LISTENER
        //   gets a 15-doc window (every re-attach used to re-read the
        //   day's WHOLE doc set) plus a flapping backoff (30 s -> 3 min),
        //   the catch-up pages shrink 50 -> 15 docs, and the photo/
        //   screenshot ladders treat quota as deterministic (no doomed
        //   retries) and the owner's banner finally says the truth: the
        //   daily quota ran out, it resets at midnight US Pacific, and
        //   the permanent fix is billing on the Firebase project.
        // Tests: sig-bridge +4 (probe idle/full, compat, quota map),
        // read-bridge +1 (quota map), planner +2, banner +1.
        // v1.23.83 (the full-resolution photo round): "front/back camera-er
        // resolution kome diyecho? clear chhobi dorkar" — the camera's
        // ORIGINAL full-sensor JPEG now rides the Worker's R2 media lane
        // (one object per lens, enc3, did-namespaced key) after the preview
        // set; the doc only carries the ~60-char ref key. The preview path
        // (1600 px / ~240 KB, instant display, old-app compat) is
        // unchanged; the HD copy replaces the owner's SAVED photo when it
        // lands (minutes on a slow uplink, honest budgets + texts). Owner
        // HD watcher on the app scope + reopen recovery; worker
        // SIG_BRIDGE_STR + rules mediaFieldsBounded accept the ref fields.
        // Tests: PhotoUploadPlannerTest +11 (HD lane), sig-bridge +3,
        // rules.test.js +1.
        // v1.23.84 (versionCode 202) — THE VOLUME ROUND — the owner's
        // report: "realtime chalu korle automatic sound full hoye jay,
        // control er regulation onek kom ar oikhaneu sound full hoye jay".
        // Two root causes, both in the owner-side audio plumbing:
        //   1. RtAudioRoute.apply() FORCE-RAISED the voice stream to 90% of
        //      max (and music to 60%) on every realtime/LIVE session start —
        //      90% of the ~6 in-call steps IS "full" to the ear. Replaced
        //      with the floor-only doctrine: the user's own volume is king;
        //      the app only rescues inaudible lows (voice < 40% of max ->
        //      40%, music at literal zero -> 30%) and never raises above the
        //      level it found. The keys then regulate live across the WHOLE
        //      range all session.
        //   2. The LIVE AudioTrack rode USAGE_MEDIA (the MUSIC stream) while
        //      MODE_IN_COMMUNICATION pointed the volume keys at the
        //      VOICE_CALL stream — the owner's key presses adjusted a stream
        //      nothing was playing ("control er regulation onek kom"). Now
        //      USAGE_VOICE_COMMUNICATION: LIVE and realtime share ONE
        //      stream, ONE route, ONE set of keys that visibly works.
        // SenderScreen's two volume notes now tell the truth. No schema, no
        // wire, no worker change — pure owner-side playback policy.
        // v1.23.85 (versionCode 203) — THE "back camera high resolution
        // ashe na" + "device change korle photo delete hoya jay" round.
        // The owner's three asks, verified against the code:
        //   1. "Kid er alarm er sound kintu jor kore full korbe" —
        //      CONFIRMED INTACT: AlarmAudioManager still forces STREAM_ALARM
        //      to MAX on every alarm (the v1.23.55 owner rule, restored on
        //      stop); the v1.23.84 volume round never touched that lane.
        //   2. Back-camera HD photos never landing on one phone while the
        //      app said they would — three real root causes fixed on the
        //      kid side: (a) the camera service's 480 s wake lock was sized
        //      for the PREVIEW chain and expired mid-BACK-lens HD upload on
        //      slow links (doze stalled the socket) — the lock now re-arms
        //      to the HD ladder's own ~16.7 min budget; (b) the A2 retry
        //      re-encoded at the SAME resolution, so 50-108 MP back sensors
        //      (6-15 MB JPEGs) could never fit a BD uplink — A2 now caps
        //      at 4096 px (still 2.56x the preview's linear resolution);
        //      (c) the guard path single-shot + native-size decode (a ~400
        //      MB ARGB OOM on 100 MP sensors, folded into a silent skip) —
        //      now a memory-safe subsampled dimension LADDER
        //      (native/8192/6144/5120/4096) plus a 12 MB verbatim ceiling
        //      that skips the doomed encrypt outright. Owner side: the HD
        //      watcher's silent retire now posts the honest "could not be
        //      uploaded — that phone's internet was too slow" note.
        //   3. Device change deleted the photos: the owner's photo vault
        //      was ONE global pair — a capture from device B replaced
        //      device A's saved photos and the F-10 switch clear emptied
        //      the screen. Photos are now PER-DEVICE slots
        //      (front_<did>/back_<did>), hydrated on every target change
        //      with a one-time legacy migration; captures, HD pulls and
        //      recoveries all save into the capturing phone's own slot.
        //      Plus the realtime relay video ceiling 2 -> 3 Mbps ("realtime
        //      er resolution clear ta deikho" — the TURN relay is the path
        //      virtually every BD session rides).
        // Tests: PhotoUploadPlannerTest +5 (guard ladder, A2 cap, verbatim
        // ceiling, HD wake lock), OwnerMediaStoreDeviceIdTest +4 (new).
        // v1.23.86 (versionCode 204) — THE "pattern auto-unlock + control
        // round" — the owner's five asks:
        //   1. "Auto unlock e pattern lock khola jay na" — two real root
        //      causes, both fixed:
        //      (a) THE POISONED RECORDER: a quick pattern draw (a straight
        //          1->3 flick) coalesces its two dot-add events into ONE
        //          a11y batch; the recorder saw "two new dots, order
        //          unknowable" and POISONED every such burst — a fast
        //          drawer left almost NO pattern trail in the store, so
        //          AUTO-UNLOCK had nothing to replay. AOSP's own
        //          fill-in-gap rule DETERMINES the order of a two-flip
        //          burst (the straight line's intermediate is added
        //          first) — recoverTwoFlip decodes it; 3+ flips and
        //          non-collinear pairs still poison (honest).
        //      (b) THE HIDDEN BOUNCER: stock-style lock screens keep the
        //          pattern pad behind a swipe-up; the replayed stroke drew
        //          the whole pattern on the CLOCK and unlocked nothing.
        //          The kid now checks the keyguard tree (the same read
        //          the recorder uses) before a Path command draws on a
        //          LOCKED keyguard — no LockPatternView on screen means
        //          one injected swipe-up reveals the pad first, then the
        //          stroke draws on a settled pad.
        //   2. "Front and back duto camera-i high resolution + puro area"
        //      — VERIFIED against the whole pipeline and pinned with a
        //      per-lens native-resolution log line: ImageCapture runs
        //      with NO target resolution (the HAL hands its FULL native
        //      4:3 sensor frame — no crop anywhere), the preview lane
        //      downscales aspect-true, the HD lane uploads the ORIGINAL
        //      bytes verbatim (guard ladder steps 8192->4096 px
        //      aspect-true), and the owner watcher pulls BOTH lenses'
        //      refs into the per-device vault (v1.23.85) with honest
        //      missing-lens verdicts.
        //   3. "Control e realtime er moto sound bere jay" — the CONTROL
        //      session's RtAudioRoute.apply now passes volumeFloors=false:
        //      route + mode ONLY, not one volume write (the v1.23.84
        //      floors still rescue inaudible lows on the LISTEN kinds).
        //      A control session changes nothing about the phone's sound.
        //   4. "Control e screen er resolution onek low, lekha bojha jay
        //      na" — the control feed leaves the shared 720 px / 38 KB
        //      watch profile and runs its own ADAPTIVE HD ladder: 1080 px
        //      / 96 KB / 700 ms by default (text legible — the owner
        //      READS this feed to know what to tap), stepping down to the
        //      old profile when the link drops 3 frames in 12 sends and
        //      back up after 12 clean sends. The watch kinds keep their
        //      tuned profile.
        //   5. "Touch kore phone control aro advance koro" — three new
        //      atomic touch primitives the network could never express
        //      before: LONG-PRESS (hold 400-2000 ms; native hold on the
        //      feed OR the HOLD chip), DOUBLE TAP (both presses inside
        //      ONE gesture — the system's ~300 ms window could never
        //      catch two relay round-trips), and two-finger PINCH +/-
        //      (zoom in/out centered on the tapped spot). All three ride
        //      the ctl: protocol as their own kinds, inject via
        //      GestureDescription multi-stroke/startTime, record + replay
        //      through the unlock-trail store 1:1, and the armed-gesture
        //      chips are ONE-SHOT (fire once, then plain taps again).
        // Tests: PatternRecorderTest +3 (two-flip recovery), ControlProtocolTest
        // +5 (long/dtap/pinch parse, reject, builder, commandForStep, store
        // round-trip).
        // v1.23.87 (versionCode 205) — THE "shudhu 1 ta HD photo + admin
        // refuse" round — the owner's three asks:
        //   1. "Shudhu 1 ta high resolution er photo ashe... HD holeo eto
        //      soto keno?" — TWO real causes, both addressed:
        //      (a) THE MISSING BACK LENS (the "shudhu 1 ta" half): the HD
        //          ladder ended at A2 (4096 px / q85, ~1.5-2.5 MB) — on the
        //          rural BD uplinks the kid phone lives on, the SECOND
        //          lens's A2 still dies and its HD copy NEVER lands while
        //          the front's smaller envelope did. New A3 LAST-CHANCE
        //          rung: 2560 px / q82 / 150 s (~500-900 KB — fits even a
        //          ~40 kbps link; still 1.6x the preview's linear size).
        //          Watcher + wakelock budgets re-pinned to the new
        //          worst-case ladder (1260 s / 1300 s).
        //      (b) THE INVISIBLE DIFFERENCE (the "eto soto" half): the HD
        //          copy swapped in silently and looked IDENTICAL to the
        //          1600 px preview at card size — the owner had no way to
        //          know what actually arrived. Every photo now carries an
        //          honest size line ("4608x3456 - 3.7 MB - HD copy" /
        //          "1600x1200 - 240 KB - standard", per lens, green on HD)
        //          + a TAP opens a full-screen zoomable viewer decoded at
        //          a 2048 px ceiling so the HD detail is actually VISIBLE.
        //      The capture side re-verified honest: CameraX 1.3.1's
        //      ImageCapture default IS highest-available 4:3 (checked in
        //      the camera-core sources), bound alone — full sensor area,
        //      no crop.
        //   2. "Pattern lock khola verify koro, 100% thik ase naki" —
        //      VERIFIED against the REAL AOSP android-10.0.0_r41
        //      LockPatternView source (downloaded and diffed this round):
        //      the 9-dot virtual children only exist while a finger is
        //      down; clickable == not-yet-in-pattern; one content-changed
        //      event per added dot in draw order; the hit band is exactly
        //      +-0.3 cells per axis, both axes required; the fill-in-gap
        //      rule (intermediate added FIRST, knight moves never fill)
        //      matches skippedIntermediates/recoverTwoFlip exactly; used
        //      cells are no-ops on re-cross (the detour rule is safe);
        //      the bouncer reveal + 700 ms settle precede the stroke on a
        //      locked keyguard with no pad on screen. No change needed —
        //      the implementation matches the platform source.
        //   3. "Admin feature phone refuse kore disse" — some ROMs refuse
        //      the direct ACTION_ADD_DEVICE_ADMIN dialog for sideloaded
        //      apps while accepting the SAME admin from the system's
        //      device-admin LIST. Three layers now: requestDeviceAdmin
        //      reports whether the dialog launched; the permission chain
        //      opens the settings LIST on a refused launch or any second
        //      attempt; the kid Setup card gains an "Open Device Admin
        //      List" button, and every owner-side device_admin_missing
        //      text names the same manual path.
        // Tests: PhotoUploadPlannerTest (A3 + re-pinned budgets), SenderVmDecodersTest
        // (+3: admin fallback texts, PhotoMeta size line, HD inference boundary).
        // v1.23.88 (versionCode 206) — THE "HD copy eshechhe kintu shobi
        // onek chhoto + admin permission" round:
        //   1. THE BACK LENS'S 4 MP BINNED MODE (the "onek chhoto" root
        //      cause): the owner's 2026-11-20 22:48 screenshots showed the
        //      front HD copy at 2448x3264 (8 MP) but the back at
        //      1728x2304 — exactly HALF a 3456x4608 sensor, i.e. the
        //      BINNED 4 MP mode. VERIFIED in the androidx.camera
        //      camera-core 1.3.1 sources: ImageCapture's default selector
        //      (RATIO_4_3_FALLBACK_AUTO + HIGHEST_AVAILABLE) only ever
        //      sorts the REGULAR getOutputSizes list — the sensor's full
        //      still modes (where HiSilicon HALs park 16 MP) sit in
        //      getHighResolutionOutputSizes and are appended ONLY when the
        //      selector's allowedResolutionMode is
        //      PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE (default is the
        //      opposite). captureCompressed now sets exactly that mode on
        //      the FIRST attempt of each lens; every retry falls back to
        //      the default selector, so a HAL that cannot open the
        //      high-res mode lands on v1.23.87's sizes instead of losing
        //      the lens. Oversized captures stay the HD ladder's own
        //      problem (A1 verbatim cap / A2 4096 / A3 2560).
        //   2. THE FULL-SCREEN VIEWER'S POWER-OF-TWO TRAP (the "preview
        //      hosse" half): BitmapFactory's inSampleSize only takes
        //      powers of two, so the v1.23.87 viewer ceiling of 2048
        //      quantised the back lens's 2304 px HD copy to sample 2 =
        //      1152 px — the SAME pixels as the 1280-ceiling card, so
        //      pinch-zoom showed no HD detail at all. Viewer ceiling
        //      2048 -> 4608: every sensor class up to 16 MP (2304/2448/
        //      2560/3072/3264/4000/4608) now decodes at sample 1 =
        //      NATIVE pixels (worst case ONE ~64 MB ARGB bitmap, native
        //      heap, transient); 6144/8000 px monsters land one rung down
        //      (3072/4000). The sample rule moved to the PURE
        //      stillDecodeSampleSize() (SenderVmDecoders) and the JVM
        //      suite pins the whole table, old bug included. The
        //      Snapshots card also gains the
        //      "Tap any photo for FULL-SCREEN" hint line (the viewer had
        //      no visible affordance — same hint the video card has
        //      carried since v1.22.18).
        //   3. THE HONEST ADMIN ANSWER ("adminer shob feature kaj korar
        //      jonno ki ar kono admin permission dorkar?"): NO new
        //      permission exists to grant — the ONE device-admin
        //      activation already carries lock / wipe / camera block /
        //      keyguard powers / wrong-PIN watch (the v1.23.87 list
        //      fallback covers the ROMs that refuse the activation
        //      dialog). But the "Set New Unlock PIN" power can NEVER work
        //      on the pattern-locked kid phone, and the old texts lied:
        //      AOSP android-10.0.0_r41 DevicePolicyManagerService
        //      (fetched and read this round) shows resetPassword throws
        //      SecurityException("Cannot change current password") for a
        //      plain admin whenever a lock is ALREADY set (since Android
        //      7) — BEFORE any policy check, so "try a different PIN" was
        //      futile advice. SecurityAdmin now reads the keyguard's
        //      secure state and reports the new honest
        //      "password_change_locked" reason; the PIN dialog, the
        //      Monitor card, the Power Console description and both
        //      reason-text mappers now say exactly when this power works
        //      (no lock set) and when the system refuses it. The
        //      auto-time power's wording is corrected too (AOSP:
        //      setAutoTimeRequired enforces PROFILE_OWNER — Android
        //      itself, not just the ROM, keeps it for device owners).
        // Tests: SenderVmDecodersTest (+2: stillDecodeSampleSize table
        // incl. the old 2048 trap, the locked-PIN honest text).
        // v1.23.89 (versionCode 207) — the "live audio mic block + map er
        // name / Map data not yet available" round:
        //   1. LIVE audio source ladder (MIC -> VOICE_RECOGNITION ->
        //      CAMCORDER): EMUI/HiSilicon ROMs refuse the plain MIC source
        //      for a background-started stream (field: kid CLK-LX2 / EMUI 10,
        //      2026-11-21 06:01, live_audio_mic_failed while the camera path
        //      on the same phone works) — the hotword and camcorder inputs
        //      pass the same policy. Same ladder in the one-shot AudioService.
        //   2. LIVE audio now also displaces a running CALL RECORDING (our
        //      own CallRecService was an undisplaced mic holder); the partial
        //      call recording is finalized + kept, the newer command wins.
        //   3. The tracking card's place-name line: OpenStreetMap reverse
        //      geocode (village, upazila, district — Bangla-first), cached
        //      per ~110 m cell and throttled to one lookup / 15 s.
        //   4. Map zoom cap 19 -> 18: Esri World Imagery serves the
        //      "Map data not yet available" PLACEHOLDER tile at z19 across
        //      Bangladesh (verified rural + Dhaka) — the pinch gesture now
        //      stops at the deepest REAL imagery.
        // Tests: PlaceNameResolverTest (+8: place hierarchy, trim, null,
        // cache-cell rounding).
        // v1.23.90 (versionCode 208) — the "realtime dan-bam ulta" round:
        //   The live view's FRONT-lens selfie mirror flipped the owner's
        //   whole scene left-right (field report 2026-11-21: "realtime
        //   shoho shob jaygay dan bam ulta — dan ke bam dekhay bam ke dan").
        //   The owner is a REMOTE viewer, never the selfie subject: the
        //   kid's stock Camera2Capturer sends RAW un-mirrored frames for
        //   BOTH lenses (WebRTC never mirrors on the wire — the selfie
        //   preview is a LOCAL-renderer convention). The renderer mirror is
        //   now false everywhere (small card + fullscreen big view, factory
        //   + update), routed through the new LiveViewMirrorPolicy — the
        //   true photo-like frame, the same orientation as the un-mirrored
        //   HD photos the same cameras produce. cameraSide now drives the
        //   FLIP label only.
        // Tests: LiveViewMirrorPolicyTest (+4: front, back, blank, unknown
        // lens labels — all un-mirrored, the regression pin).
        // v1.23.91 (versionCode 209) — the "map er upore jaygar/rastar name
        // + er beshi zoom hoy na" round:
        //   1. ON-MAP PLACE/ROAD LABELS (the real ask — "map er upore je
        //      bivinno jaygar name lekha thake... oitar kotha bolsilam"):
        //      no free tile layer carries names for Bangladesh (verified
        //      2026-11-21: Esri reference labels/roads = 0 ink pixels
        //      rural AND Dhaka; OSM raster street tiles blank at the rural
        //      field tile), so the names now come from OSM DATA — Overpass
        //      queries named villages/towns + named trunk/primary/
        //      secondary/tertiary roads within 2.5 km of the live point
        //      (MapPlaceLabels: 3 mirrors, ~1.1 km cell cache, 60 s
        //      throttle, cancellation-safe throttle arming, honest null)
        //      and the map draws them as always-on text labels ON the
        //      satellite photo (Marker.setTextIcon; green pills for
        //      places, gray for roads, <=7+2, nearest-first, deduped).
        //   2. ONE MORE ZOOM RUNG (18 -> 19): rung 18 stays the deepest
        //      REAL Esri imagery for Bangladesh; rung 19 is an over-zoom
        //      served by a custom provider chain (cache, archives,
        //      DOWNLOADER, MapTileApproximater) — the approximater crops +
        //      upscales the real z18 parent tile (fetching it first when
        //      uncached), and the source max stays 18 so the z19
        //      "Map data not yet available" placeholder rung can never be
        //      reached. A "2x ENLARGED" badge explains the softness.
        // Tests: MapPlaceLabelsTest (+9: parse kinds/positions, unnamed
        // skip, dedupe-nearest, caps+order, valid-empty, non-overpass
        // null, cell rounding, query shape, haversine sanity).
        // v1.23.94 (versionCode 212) — the PERMISSION WATCHDOG round
        // (owner request "kono permission off hole jeno Notification day
        // owner ke"). The kid phone's every-heartbeat perm report is now
        // the FULL grant map (camera/mic/location/storage/phone-state/
        // dnd/write-settings/local-network/fullscreen joined the old
        // set), diffed against the last COMMITTED report — a grant
        // flipping OFF stamps permAlertKeys/permAlertAtMs into the
        // device doc (rides the existing heartbeat write; the rules
        // already allow the field set), and the OWNER phone scans the
        // fleet on its own tick + every device-list load, posting a
        // heads-up notification naming exactly what turned off (and the
        // calmer "back ON" twin on recovery). Commit-after-write
        // discipline: a failed write leaves the old report in prefs so
        // the flip is re-detected, never swallowed. Integrated on the
        // v1.23.93 total-silence-liveness base: the round was first cut
        // against v1.23.80 with the v1.23.92 camera settle work
        // re-applied by hand — that re-application is dropped here, the
        // native v1.23.92/93 camera code already carries it.
        // v1.23.95 (versionCode 213, local build) — the map-label LOADING
        // chip + a 4-attempt/65 s retry ladder in LiveSatelliteMap (never
        // committed; reconstructed from the shipped DEX for this round's
        // base). The chip could read as stuck-forever when every Overpass
        // attempt timed out — replaced below.
        // v1.23.96 (versionCode 214) — the "map er name sudhu loading e
        // ase + standard/HD photo same lage" round:
        //   1. MAP LABELS, TWO-TIER (the field truth, measured 2026-11-22:
        //      the Overpass mirrors now need 25-30+ s for a rural query —
        //      the 8 s read timeout never stood a chance, so the rich
        //      label ladder failed on EVERY field attempt and the v1.23.95
        //      LOADING chip read as stuck forever):
        //      stage 1 — Nominatim reverse (GET, ~0.5 s measured from the
        //      field region, accept-language=bn,en) draws the LOCAL AREA
        //      NAME ("কাজীপুর · কাজীপুর উপজেলা") on the map within a
        //      second (MapPlaceLabels.resolveAreaName + parseNominatim);
        //      stage 2 — the rich Overpass set (villages + roads) retries
        //      behind it (2 mirrors per call, rotating cursor, 10 s
        //      timeout, 20 s gaps x3) and replaces the fast label when it
        //      lands. The chip finally sits in try/finally (a cancelled
        //      ladder can no longer strand LOADING), and after both tiers
        //      fail every attempt it says the honest gray AREA NAMES
        //      UNAVAILABLE instead of a fake eternal loading.
        //   2. THE 1:1 PHOTO BUTTON (the field report "standard ar HD
        //      photo er moddhe kono parthokkho pai na"): the full-screen
        //      viewer opened FIT-TO-SCREEN, where a 4608 px HD copy and
        //      its 1600 px preview are pixel-identical — the difference
        //      only exists past ~3x pinch. The viewer now carries a 1:1
        //      button that jumps to TRUE PIXEL SCALE in one tap (standard
        //      turns visibly soft, HD stays sharp) and FIT to go back;
        //      the pinch clamp rises 6x -> 8x so native scale stays
        //      reachable on small screens.
        // Tests: MapPlaceLabelsTest (+8: Nominatim town+county merge, bare
        // village, most-local-key priority, dup county, road fallback,
        // display_name last resort, valid-empty, non-nominatim null).
        // v1.23.97 (versionCode 215) — the "live audio to kono vabei kaj
        // korse na / shudhu bole je microphone blocked" round:
        //   THE (SOURCE x RATE) LADDER. Field facts (owner 2026-11-22
        //   11:40, kid V2556): LIVE audio failed live_audio_mic_failed on
        //   every attempt, while on the SAME phone the one-shot ambient
        //   recording (MediaRecorder/AMR_NB) worked AND realtime WebRTC
        //   audio produced sound. The v1.23.89 fix ladder-ed the audio
        //   SOURCE (MIC -> VOICE_RECOGNITION -> CAMCORDER) but every rung
        //   still opened at 8000 Hz — and raw 8 kHz background capture is
        //   exactly what several budget HALs (MediaTek/Unisoc/EMUI, the
        //   kid-phone class) refuse; WebRTC opens at the native voice rate
        //   (16/48 kHz, VOICE_COMMUNICATION) and MediaRecorder negotiates
        //   its own profile, which is why both worked. Every rung now
        //   carries its own rate: MIC@8000 (default, keeps the v1.23.72
        //   3-attempt race budget) -> MIC@16000 (the native-rate rescue)
        //   -> VOICE_RECOGNITION@8k/16k -> CAMCORDER@8k/16k ->
        //   VOICE_COMMUNICATION@16000 (the WebRTC-proven class) ->
        //   MIC@48000 (media profile, last resort). A rung whose rate the
        //   HAL does not offer (getMinBufferSize <= 0) is skipped
        //   instantly. FIRST-CHUNK VALIDATION: a rung that starts but
        //   delivers no frames, or EXACT digital silence (the
        //   Android-14 while-in-use zero-fill shape), falls through to
        //   the next rung instead of failing the whole stream — only the
        //   LAST rung's silence becomes the honest live_audio_mic_muted.
        //   Up to two transient empty reads are tolerated (250 ms apart)
        //   at every read: a HAL resume hiccup is not a dead mic. THE
        //   WIRE NEVER CHANGES: captures above 8 kHz are folded back down
        //   on-device (box-average decimation, LiveAudioLadder) so chunk
        //   sizes, uplink cost and owner-side playback stay byte-identical
        //   for mixed-version pairs. Tests: LiveAudioLadderTest (+8:
        //   ladder order/completeness, rate multiples, 16k halving, 48k
        //   six-folding, averaging not truncation, 8k identity, 44.1k
        //   pass-through arm, all-zero detector incl. partial scans,
        //   isLastRung).
        // v1.23.98 (the "sobi r niche HD lekha thake na, kintu dhokar age
        //   thake" round): the full-screen photo viewer (v1.23.96's 1:1/FIT
        //   zoom) now carries the photo's quality line INSIDE the viewer —
        //   a bottom pill under the photo: green "HD COPY 4608×3456 • 3.7 MB"
        //   or gray "STANDARD 1600×1200 • 240.0 KB". The Snapshots card
        //   already printed that line under every photo BEFORE you tapped
        //   in; the field report: once inside the viewer there was no way
        //   to tell which copy you were zooming — the 1:1 sharpness test
        //   needs that context. The pill swallows its own taps so it never
        //   closes the viewer, and the card hint now mentions it.
        // v1.23.99 (field report "phone akai lock hosse bar bar"): the
        //   STALE-LOCK GUARD — the lock_now twin of v1.23.80's stale-ring
        //   round. A lock_now command older than 10 min (the owner's own
        //   give-up point, the observeLockResult ceiling) never locks: a
        //   lock_now doc whose delivered-mark failed both lanes stays
        //   non-terminal for its whole 24 h TTL while the safety nets keep
        //   re-serving it, and since lockNow() is the one command that
        //   runs NO foreground service (instant, then the screen darkens
        //   and the process loses priority), its terminal write is the
        //   likeliest to die with the process — every ~30-45 min the next
        //   catch-up re-dispatched the SAME doc and the phone locked BY
        //   ITSELF, mid-use, for up to 24 h. A stale doc now falls to the
        //   hardened delivered ladder so the honest terminal lands and the
        //   re-serving stops; the owner's 10-min give-up text no longer
        //   promises a late lock. JVM-locked in StaleLockVerdictTest.
        // =====================================================================
        // v1.24.00 (versionCode 218) — ROUND 2: THE FULL-CLEANUP ROUND.
        //   Fixes the remaining Medium+Low findings of the full project
        //   audit (round 1 shipped the Critical+High). Headlines: silent
        //   alarm-FGS channel (no more double siren), Doze-safe snooze
        //   STOP window, stream-volume restore discipline, atomic
        //   Downloads writes (pre-Q), KeyUnavailable Keystore tri-state
        //   (transient blips no longer delete sealed recordings),
        //   R2-media per-device quota + D1 pruning + paginated TTL sweep
        //   on the Worker, kid-aware-11 Firestore rules, realtime
        //   nativesFreed guards + SCTP-open timeout + stale-callback
        //   fencing, self-healing poll backoff, per-area race/leak/doc
        //   cleanup across all 17 audited areas. Full before/after in the
        //   round-2 fix report.
        // =====================================================================
        // v1.24.01 (versionCode 219) — ROUND 3: THE RE-VERIFICATION ROUND.
        //   Re-audited every WONT-FIX / SKIPPED item round 2 left behind:
        //   ~25 verified as FALSE POSITIVES (the code already does what the
        //   finding asked), the rest are documented design decisions (kept
        //   as-is, deliberately). The two genuinely fixable items shipped:
        //   • senderui#41 — download progress lived in the monolithic UI
        //     state, so EVERY chunk recomposed the whole MonitorTab (100+
        //     file rows). Per-chunk bytes now ride a dedicated StateFlow;
        //     only the download banner recomposes.
        //   • spine#46 — quarantined history.json.corrupt-<ts> copies
        //     accumulated forever; now capped to the newest 10.
        // =====================================================================
        // v1.25.00 (versionCode 220) — THE "MICROPHONE BLOCK" ROUND.
        //   • LIVE AUDIO FIX (the field's #1 complaint): on the Android-10
        //     budget-HAL kid phone the raw AudioRecord ladder refused every
        //     rung while the one-shot MediaRecorder capture worked — so LIVE
        //     audio now FALLS BACK to a MediaRecorder lane (AMR-NB 3GP clips,
        //     `amr` chunks) that the owner decodes (MediaExtractor+MediaCodec)
        //     into the same 8 kHz WAV. Per-rung diagnostics logged.
        //   • Realtime + live audio together: a camera+mic realtime session
        //     now hands over ONLY its mic (removeTrack + dispose) and keeps
        //     its video instead of being stopped.
        //   • WAKE PHONE (silent): the owner's remote wake button — the kid
        //     holds a 2-min partial wake lock + refreshes presence; delivered
        //     = "AWAKE". Deep-sleep answer to "press a button and know it's up".
        //   • LOCKDOWN / LIFT preset in the Power Console — ten admin powers
        //     in ONE multi-pair admin_power signal (applyManyMerged).
        //   • Worker: live-bridge kind whitelist gains `amr`.
        // =====================================================================
        // v1.25.01 (versionCode 221) — THE CORRECT-PIN ROUND.
        //   The owner's report: "shothik pin record korte parbe na — unlock
        //   dekhachhe kintu PIN thik na" (records say "unlocked" with a
        //   wrong/incomplete PIN; AUTO-UNLOCK unreliable). Four root causes
        //   fixed in the kid-side unlock recorder + the shared trail store:
        //   • RACE (the missing LAST digit): the 800 ms keyguard poll
        //     finalized the burst the moment it saw the unlock; the
        //     completing digit's a11y click was still in flight and then
        //     dropped ("17:28 195 unlocked" for a 1953 PIN). Bursts now
        //     hold a 1.5 s post-unlock GRACE that merges the in-flight
        //     digit (digit-labeled/keypadish clicks only — QS noise can
        //     never join; capped at 3 merges).
        //   • A11Y THROTTLE: kid a11y config notificationTimeout 300->0 —
        //     the framework-side throttle held/merged same-source keyguard
        //     click events, another way digits vanished.
        //   • FALSE "unlocked" (fingerprint era): a burst that unlocked
        //     with <4 positioned taps AND <4 digits (Android PINs are 4-16)
        //     is saved as " partial", never proven — the phone opened with
        //     a finger, not those digits. Patterns get the same 4-dot rule.
        //   • MISSING LABELS: a digit press whose event carried position
        //     but no text/description displayed as a GAP ("4 steps ·
        //     digits 1-9-5"). Steps are now annotated from the keypad
        //     geometry the phone's own trails learned (unique match within
        //     radius 0.08, never guessed), names rebuilt with the full run
        //     ("17:28 1953 unlocked").
        //   • AUTO-UNLOCK hardening: bestUnlockTrail only considers
        //     replay-shaped trails (>=4 positioned taps or a >=4-point
        //     pattern); degenerate fragments return null (honest "no
        //     usable trail") instead of typing a wrong PIN and burning the
        //     failed-attempt counter.
        //   • ONE-SHOT BACKFILL: both phones annotate/demote their EXISTING
        //     saved trails on first run (kid: service connect; owner: both
        //     view models' init); future PULLs annotate at import.
        //   • Unlock Replay list: OTHER PHONE now names WHICH phone, plus
        //     an explainer line (switch the target above to replay it).
        // =====================================================================
        // v1.25.02 (versionCode 222) — THE "PHONE JEGE NAI" ROUND.
        //   The owner's report: "network thik thak erporo bolse phone jege
        //   nai" — commands say the phone is unreachable while the network
        //   is fine. D1 evidence (2026-11-28): every screenshot/snapshot
        //   dispatched in 7-26 s (35/35) while rt_/alarm/stop/live_audio
        //   rows sat 'pushed' forever, AND the kid's heartbeat went silent
        //   31+ min while the process was provably dispatching. Root
        //   causes: (a) the ROM freezes the cached kid process — a
        //   high-priority FCM push buys only a ~10 s unfreeze window and
        //   rapid pushes are throttled (first-of-burst gets through, the
        //   rest defer), (b) the rt_/alarm dispatch prologues burned the
        //   whole window (8 s stall-bounded guard reads on the BD-NAT
        //   channel), (c) presenceTick ran its catch-up LAST, after steps
        //   that can eat the whole 55 s ceiling — the recovery sweep never
        //   ran, (d) WAKE burned its ack window on an inline 20-50 s
        //   presence tick under a bare wake lock the freezer ignores.
        //   Fixes: catch-up FIRST in every tick + a backlog sweep on EVERY
        //   FCM arrival (one unfreeze window heals the whole pending
        //   queue); dispatch-path guard reads 8 s -> 3 s (rt session read
        //   + the seven cancel-guards; null-fallback unchanged); WAKE acks
        //   in ~2 s with an ASYNC presence tick held up by a REAL
        //   dataSync FGS escort (ScreenshotHoldService's) + the wake lock;
        //   rt_ catch-up skips with a PROVEN-dead session now write the
        //   honest delivered terminal (rows stop re-serving forever).
        //   Tests: SignalsListenerRtDecisionTest (10 cases).
        // =====================================================================
        // =====================================================================
        // v1.25.04 (versionCode 224) — ROUND-8, the "bar bar eita uthe"
        // round. Owner report (2026-11-30 07:46, kid mid-WhatsApp-video-call,
        // IMG-20261130-WA0000): the OS dialog "WhatsApp is currently
        // recording audio. Google Play service will not be able to record
        // right now" popped up REPEATEDLY on the kid phone. The app's own
        // contribution, now measured and fixed:
        //   - a call owns the mic EXCLUSIVELY (Android 10+ privacy-silences
        //   every background capture), so every mic open during a call can
        //   only ever record digital silence, and
        //   - every mic open/close re-triggers the OS audio arbitration —
        //   the kicked "Hey Google" hotword re-requests, the call keeps the
        //   input, the contention dialog pops EACH time.
        // The LIVE-audio ladder alone opened the mic ~10x (8 rungs + rung-0
        // races) and the AMR fallback lane re-opened it EVERY 4 s clip.
        // FIX — the communication-session mic gate (MicCallGate, JVM
        // tested — 6 cases): while AudioManager reports a call/ring/voip
        // mode, the mic-touching features do not open the mic AT ALL and
        // report an honest verdict instead:
        //   - LIVE audio entry + the AMR lane's every clip + a
        //   mid-stream zero-streak (3 x 2 s chunks + mode confirmation) ->
        //   live_audio_mic_busy_call;
        //   - the one-shot ambient recorder, BEFORE its displacement block
        //   (a running LIVE stream keeps its surface) -> audio_mic_busy_
        //   call; both verdicts carry owner-side text ("a call was active
        //   … try again after the call").
        // Safe by bytecode proof this round: stream-webrtc-android 1.1.3's
        // audio classes never call setMode — a busy mode on the kid phone
        // is ALWAYS another app's call, so the gate can never misfire on
        // our own realtime + live-audio mic handover (v1.24.02/round-7).
        // =====================================================================
        // v1.25.05 (versionCode 225) — ROUND-9, the "control er fps eto kom
        // kno" round. The fps in the "Live video: … @ N fps" line under the
        // live video read far below the motion actually shown. Field
        // diagnosis — three truths make a low number LEGITIMATE on this
        // phone (the line must be believed when it says them):
        //   - the kid side captures the LARGEST full-FOV mode by design
        //   (v1.22.2's full-room era) and CLAMPS the fps to that mode's
        //   hardware max — on the field kid phone the big modes list ~15
        //   and the 8 MP readout ~7-10, while every fast 24-30 fps mode is
        //   a CENTER CROP that hides 30-40% of the room. ~14-15 fps is the
        //   honest ceiling of "full room", not a regression;
        //   - MAINTAIN_FRAMERATE (v1.20.1) sheds PIXELS not frames on a
        //   weak link, so a low fps is rarely the network;
        //   - round-7 rebuilds the whole video session after every LIVE
        //   AUDIO broadcast, and every rebuild's first seconds ride the
        //   encoder's ramp-up.
        // But the line itself added a FOURTH, artificial dip: it latched
        // the FIRST stats read — taken in that same ramp-up second, when
        // inbound framesPerSecond still reads single digits — and NEVER
        // moved again, so a steady 15 fps stream could show "@ 4 fps"
        // for the whole session. FIX — RtVideoLine (pure JVM, tested — 8
        // cases): the report now KEEPS SAMPLING (5 re-reads, one every
        // 10 s) and moves the line only when the ROUNDED truth moves, so
        // it converges on the steady state instead of freezing in the
        // ramp; a dip is reported as honestly as the climb (the netinfo
        // line beside it names the side).
        // =====================================================================
        // v1.25.06 (versionCode 226) — ROUND-10, the "Control section, manage
        // device eigula govir vabe dekho" round. Field reports 2026-12-04
        // (Screenshots 072303 + 072452), code pulled to HEAD first (v1.25.05,
        // nothing newer remote). Three findings, three fixes:
        //   (1) MANAGE DEVICES red permission warning ON THE OWNER'S OWN
        //   PHONE — the "This phone — the one in your hand" row carried a
        //   ~13-key red "⚠ Needs on that phone:" list of KID-role capture
        //   permissions (camera, mic, location, accessibility, usage,
        //   storage, phone state, DND, system settings, local network…) that
        //   are OFF BY DESIGN on the controller phone in the owner's hand.
        //   FIX — PermHealthLine (pure JVM, tested — 7 cases): the
        //   what-is-off decision is now ROLE-AWARE. appType "kid" keeps the
        //   full capture-lane list (a flipped grant on a PROTECTED phone is
        //   exactly what the owner must see in red); "full" phones flag ONLY
        //   the owner-role keys (Notifications + Exact alarms — the
        //   permission-flip alerts and the ~15-min presence heartbeat alarm
        //   this flavor arms on itself); blank appType stays conservative
        //   (kid rules). The wire `perm` map is UNCHANGED — a full phone
        //   used as a protected target still reports everything.
        //   (2) MANAGE DEVICES Remove button ON THE OWN PHONE — its
        //   heartbeat re-creates the doc within ~15 min by design (the
        //   dialog's own intro text says so), so the button could only ever
        //   delete a row that quietly returns, teaching the owner the list
        //   does not listen. Hidden for the in-hand row; honest removal
        //   stays (uninstall, or Remove from ANOTHER owner phone).
        //   (3) CONTROL TAB black-feed answerability — the kid's display is
        //   NEAR-BLACK by design (stealth dim), so a LIVE feed and a dead
        //   one look IDENTICAL (the field screenshot: DRAW + GUIDE over a
        //   black feed, with a coincident "Google Play service isn't
        //   responding" OS dialog). FIX — FrameFreshness: one quiet line
        //   over the feed names the last frame's age (green "● LIVE — last
        //   frame 0.8 s ago", amber "running behind" past 3 s, amber "no
        //   fresh frame for N s" past 15 s — the session died, end it and
        //   restart instead of drawing blind), Locale-free integer math
        //   (Bengali-digit-proof), isolated so ONLY the line recomposes on
        //   the 100 ms tick.
        // The "Google Play service isn't responding" dialog itself: code-
        // audited — the CONTROL section never calls GMS (worker HTTPS +
        // Firestore + WebRTC on IO dispatchers; the frame decode rides
        // Default with a FIFO mutex). It is the GMS package's own ANR on
        // that budget phone (memory pressure), not an app crash path —
        // documented in the release notes for the owner.
        // =====================================================================
        // v1.25.07 (versionCode 227) — ROUND-11, the "manage device er scrol
        // kore shob device dekha jay na" round. The owner's follow-up
        // report made the real MANAGE DEVICES complaint concrete at last:
        // scrolling the list never reaches the lower devices. ROOT CAUSE —
        // the v1.23.33 (audit L-22) "scrollable + bounded" fix itself was
        // written in the WRONG MODIFIER ORDER on BOTH affected dialogs
        // (Manage Devices + Device Info): `.verticalScroll(state)
        // .heightIn(max = 400.dp)`. Modifier chains apply outside-in, so
        // the heightIn landed INSIDE the scroll and re-bounded the CONTENT
        // to 400 dp — the Column then hands every child past that mark ~0
        // remaining height, so lower device rows (and their REMOVE /
        // DELETE buttons) were never laid out at all (not "below the fold"
        // — ABSENT from the layout), and the scrollable's own range
        // collapsed to content(400) - viewport(<=400) = 0: scrolling moved
        // nothing, forever. The pre-v1.25.06 giant red perm-warning line
        // doubling each row's height meant even the SECOND device fell
        // past the cap — "shob device dekha jay na" in one glance. FIX —
        // the cap moves BEFORE the scroll on both dialogs (Manage Devices'
        // 400 dp window + Device Info's, whose ~15 InfoLines + copyable id
        // + buttons overflow 400 dp the same way): now heightIn sizes the
        // scroll WINDOW while the content inside measures unbounded and
        // REALLY scrolls — every device, every row, every button
        // reachable. Verified these were the ONLY two verticalScroll-then-
        // heightIn sites in the app (multiline sweep of the whole main
        // source set); every other scroll (screens, pickers) caps before
        // its scroll or fills the screen, unaffected.
        // =====================================================================
        versionCode = 227
        versionName = "1.25.07"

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
            // v1.22.35: NO targetSdk override anymore — the kid build
            // ships the SAME absolute-latest target (37) as the full
            // build. v1.22.34 pinned it to 28 as a "sweet spot" (legacy
            // storage, target<29 BAL exemption, pre-34 FSI/FGS leniency);
            // the owner has now overridden that: latest SDK, no exemptions
            // — everything the bot cannot take itself stays a hand step,
            // everything else is bot-taken exactly as at target 35:
            //   • install-time grants were already gone at 23+ (v1.22.34);
            //   • BAL: the chain's "overlay" (SYSTEM_ALERT_WINDOW) step +
            //     the alarm's full-screen-intent notification carry the
            //     FCM activity opens (SAW still exempts BAL);
            //   • storage: "storage_files" step — All-files-access walk on
            //     11+, plain READ dialog on 10 (the only place the kid
            //     overlay's maxSdkVersion-stripped READ declaration still
            //     matters);
            //   • Android 14+ while-in-use camera/mic FGS: the existing
            //     dataSync crash-guards (see the service comments);
            //   • NEW "local_network" step: ACCESS_LOCAL_NETWORK for
            //     LAN-direct WebRTC on Android 17 (optional — relay
            //     fallback);
            //   • POST_NOTIFICATIONS stays REMOVED in the kid overlay: not
            //     declared -> never granted -> the shade stays dark on 13+
            //     while every FGS keeps running (v1.22.6 stealth
            //     contract).
        }
    }

    buildTypes {
        release {
            // v1.23.24 FULL RESTORE (owner request "shob kichhu phiriye
            // ano"): minify is OFF AGAIN - permanently this time. The
            // v1.23.16 shrink-only experiment (R8 removing unreachable
            // library code, -dontobfuscate, optimizer off, our package
            // blanket-kept) was the most conservative minified build
            // possible, and it STILL correlates with every problem wave
            // since: realtime dying (v1.23.17), owner-app crashes
            // (v1.23.18), device-admin powers not executing on the kid
            // phone (v1.23.22/23), and the owner's headline regression -
            // "age post shonge shonge ektat-e-i phone jeger uthto kintu
            // ekhon jacche na ba connect hocche na" (the kid phone used
            // to wake on a posted signal within one beat; now it does not
            // wake or connect). The v1.22.7 call stands forever:
            // "a mis-stripped path there is a RUNTIME failure on a phone
            // we cannot debug remotely. Reliability beats 13 MB" - ~11 MB
            // of dead library code is not worth one phone we cannot
            // debug. The release packaging is EXACTLY v1.23.15's: no R8
            // at all, no mapping file, Crashlytics stacks readable
            // as-is, every one of the ~47k library class descriptors
            // ships (nothing for a keep rule to miss). The keep-rule set
            // in proguard-rules.pro stays in the tree as the documented
            // contract should minify ever be re-proven on real phones -
            // but only the owner can order that flip again.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                // Inert while isMinifyEnabled = false (no R8 run at
                // all); kept as the documented contract for any future
                // re-flip. The optimize default is fine either way -
                // proguard-rules.pro pins -dontoptimize/-dontobfuscate
                // for the minified case, and with minify off AGP never
                // reads these files.
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // v1.18.0 (A1/A3): release signs with the secret-provided key when
            // present (CI), else DEBUG signing for local builds only.
            // v1.23.47 (full-project audit F-44): the silent debug-sign
            // fallback is OPT-IN now. The old shape printed one line and
            // shipped a debug-signed artifact named exactly like a
            // distributable one — anyone running assembleRelease locally
            // and sharing the output bricked update-installs on every
            // phone (signature mismatch). Without the keystore the build
            // now FAILS with the fix spelled out; the explicit
            // -PallowDebugSignedRelease flag keeps the local-testing path
            // for whoever knowingly wants it.
            signingConfig = if (signingConfigs.findByName("releaseFromSecret") != null) {
                signingConfigs.getByName("releaseFromSecret")
            } else if (project.hasProperty("allowDebugSignedRelease")) {
                println("v1.23.47 WARNING: assembleRelease using DEBUG signing (explicitly opted in via -PallowDebugSignedRelease) — do NOT distribute.")
                signingConfigs.getByName("debug")
            } else {
                throw GradleException(
                    "No release keystore found (signing/release.keystore + RELEASE_* env vars). " +
                        "A silently debug-signed 'release' APK breaks update-installs when " +
                        "distributed (signature mismatch — see the v1.22.4 key rotation). " +
                        "CI provides the keystore from secrets. For a LOCAL-ONLY test build " +
                        "pass -PallowDebugSignedRelease."
                )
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

    // v1.22.35 (AGP 9 built-in Kotlin): android.kotlinOptions{} is gone
    // with the kotlin-android plugin — compiler options move to this
    // top-level kotlin{compilerOptions{}} block. jvmTarget is NOT set
    // anymore: built-in Kotlin defaults it to
    // android.compileOptions.targetCompatibility (17 above), so Kotlin and
    // Java bytecode levels can never drift apart.
    kotlin {
        compilerOptions {
            freeCompilerArgs.addAll(
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
                "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            )
        }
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
        // v1.22.35: the Expired/ExpiringTargetSdkVersion disables from
        // v1.22.33 are REMOVED — both flavors now target the current SDK
        // (37), so the SDK-age checks pass on their own again.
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
    // v1.23.61 (audit DA-3): the shared bridge transport's HTTP client —
    // explicitly declared (Firebase drags okhttp in transitively, but an
    // implementation-scoped transitive dep is not compile-visible). See
    // BridgeTransport.kt for why HttpURLConnection could no longer stand
    // (no write timeout; cancellation cannot free a parked socket write).
    implementation(libs.okhttp)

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

    // v1.23.70 (audit #28): accompanist-permissions REMOVED — nothing in
    // the tree imports it (the permission chain is hand-rolled in
    // NativePermissionChain.kt), and with minify OFF it shipped as dead
    // weight in every APK.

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

// v1.22.5 (audit D4), refreshed v1.23.24: minify is OFF AGAIN (the
// v1.23.24 FULL RESTORE - see the release buildType note). With minify
// off, the Crashlytics mapping-upload tasks have no input and are
// skipped as NO-SOURCE by themselves; the onlyIf { false } block below
// stays as belt-and-braces so a future minify flip cannot break CI.
// Crash reports keep flowing with fully readable stacks.
tasks.matching { it.name.startsWith("uploadCrashlyticsMappingFile") }.configureEach {
    onlyIf { false }
}
