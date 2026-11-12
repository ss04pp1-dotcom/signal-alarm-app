# Changelog

Every release's full notes live here, newest first. The README keeps
only the durable project documentation.

## v1.23.57 — the full-project line-by-line audit: 40 fixes across app, Worker and rules (versionCode 175)

The owner's order: "Akhon full project er every file er every line audit
kore dekho kono lukiye thaka bug ase kina... thakle dhore fix koro."
Eight parallel audit passes covered 100% of the 62K-line Kotlin tree, the
2.7K-line Worker, the Firestore rules, both manifests and the CI
workflows; every finding below was hand-verified against the cited lines
before fixing. Highest-impact first:

NATIVE-CRASH / RELIABILITY (realtime core)
- R-1 RealtimeEngine.stop() now NULLS every native field (pc, channels,
  factory, sources, capturer) in the same executor turn that disposes
  them — the unlock-records pull loop (appScope, survives teardown) and
  the a11y gesture acks kept calling sendControlText for seconds after a
  stop, and a state()/send() on freed native memory is a SIGSEGV no
  runCatching can catch (the RealtimeClient H-06 pattern, applied to the
  engine).
- R-2 the owner's SDP answer is only LATCHED as applied when the engine
  actually took it (onRemoteAnswer now returns Boolean; a retry-path
  answer landing in the buildEngine->set->start window used to read as
  "applied", retire the 40 s answer watchdog and leave capture hot until
  the 5-minute orphan belt).
- R-3 the screen-frames watchdog was the one failure path that never set
  terminalDocStatus (an owner leaving the failed screen rewrote the doc
  to "stop", destroying the autopsy cause); all three owner-side
  watchdog writes now ride appScope so they survive teardown+cancel.
- R-4 bridgePost gained the ensureActive() gate its own comment promised
  (a cancelled caller fired an auth-less HTTPS request for up to 8 s);
  runBounded/readBounded rethrow caller cancellation.
- R-5/R-6/R-7 routedAudio, sessionJob and the three power-lock fields
  are @Volatile (cross-thread reads could skip RtAudioRoute.restore or
  drop a remote STOP); onTrack/onAddTrack re-check the epoch before
  adding remote audio tracks (no disposed native reachable for a late
  mute toggle).

WRONG-PHONE / WRONG-DATA (owner UI)
- S-1 a picker switch mid-tracking now stops the OLD phone's session and
  drops its listener (handleTargetSwitch) — the still-attached GPS
  collector used to refill the cleared map with the OLD phone's live
  position presented as the NEWLY picked child's location; the onCleared
  orphan stop targets trackingDeviceId, not the picker.
- S-4 the LIVE session records the device it started on (liveDeviceId) —
  STOP LIVE, the wake retries and the onCleared orphan stop used to
  re-read the picker and could silence the WRONG phone while the real
  one's mic burned to its cap.
- S-2 the four 10-minute give-up texts (LOCK / MUTE / PIN / WIPE) were
  dead code (the flag they checked was always false by then) — an
  unreachable kid left "waiting..." forever; every terminal branch now
  cancels the gate and the watchdog writes the honest text, gated so a
  newer command's verdict is never clobbered (S-8).
- S-5 the BIG VIEW fullscreen re-sinks on a mid-session track rebuild
  (relay-retry swaps used to leave it permanently black); S-6/S-7 the
  still-image and LIVE-frame decodes keep the last GOOD frame through a
  corrupt payload.
- U-1/U-4 PULL FROM THAT PHONE freezes its own target (a stale replay's
  targetDeviceId used to tag imported trails with the WRONG phone —
  wrong-phone replay against the wrong keyguard, or the UG-1 refusal on
  the right one) and resets pullExpectedTotal (no fabricated "trails
  lost" warnings).
- U-2 the Power Console can no longer fire admin powers (including
  FACTORY RESET) at the OWNER'S OWN phone — selectedDevice() refuses the
  own device for all five actions; the old guard only caught the
  no-device case and the default target IS the own phone.
- U-3 the GUIDE overlay is a real toggle again (was one-way: once on,
  permanently disabled) and resets per session; U-5 a mid-replay END
  SESSION no longer regresses the phase to "live" with instructions
  pointing at a gone feed; U-6 the onboarding-done write rides the app
  scope (navigation used to cancel the DataStore commit, leaving the
  permission watchdog suppressed forever); U-7 control/replay feed
  frames decode in arrival order (fair mutex).

KID-SIDE SERVICES
- A-1 LiveStreamService bumps its generation at the very TOP of
  onStartCommand — a remote STOP interleaving the old teardown window
  recorded the OLD generation and the just-launched stream survived as a
  mic/camera zombie (the LV-1 residual).
- A-2 the alarm's MediaPlayer error listener is generation-guarded — an
  error event queued past stop() used to resurrect an unstoppable ~1 s
  beep loop on STREAM_ALARM from a dead service; A-3 a STOP racing a
  START can no longer leave STREAM_ALARM stuck at MAX forever
  (generation-tagged restore).
- A-4 CameraService.onDestroy salvages an honest camera_service_killed
  failure write when the OS kills the FGS mid-capture (the AudioService
  B9 pattern — the owner's card used to wait for its ceiling).
- K-1 a rapid redial no longer kills the NEXT call's recording: the
  finalize coroutine gates releaseWakeLock/stopSelf on !isRecording and
  snapshots the audio file (the old shared-field read could promote the
  new call's file as the old one's); K-2 caller cancellation propagates
  (no more false "ROM muted the mic" badges from a pure race); K-3 the
  FGS contract is entered synchronously in onStartCommand.
- K-4 a SecurityException in the location start now fails the signal and
  stops the service (a stranded forever-foreground "tracking" service
  was the old behavior); K-5 the message-notification id math no longer
  walks into the alarm/test/permission id ranges (0x7FFD > 0x7003);
  K-6 the orphan sweep also reaps *.amr.enc.tmp seal temps (~32 MB
  ciphertext leaks per crash); K-7 BootReceiver re-arms the
  exact-alarm heartbeat BEFORE the network work (the M12 lesson).

CLOUD LAYER
- F-1 the presence path is fully deadline-bounded now (registerDevice's
  write, the registration pre-read, the catch-up query) — one
  silently-stalled gRPC channel used to park startup/heartbeat/catch-up
  behind the startup mutex until process death ("permanently Offline");
  F-3 eight more interactive reads/writes got the same 8 s bound
  (set-PIN pre-read, markSignalFailed, readFailReason, listHistory,
  call-rec metas/chunks, pingDevice, getOwnerLabel).
- F-2 pair-link expiry is skew-safe server-side (expiresAt still rides
  the owner's wall clock; an owner >= 24 h behind made every fresh link
  look expired and pairing silently never worked — the server-stamped
  createdAt is now the tie-breaker in /api/pair/poll).
- F-4/F-5/F-6/F-7/F-8/F-9 the media-key cold-start persist merges under
  the cache mutex; a caller-timeout no longer removes an in-flight link
  apply (no double service / racing sign-ins); AtomicWrite keeps a .bak
  of the last good file instead of delete-first (disk-full mid-ladder
  used to lose EVERYTHING); findRecentReportSignal walks the window for
  a payload-bearing doc; AccountLinker's RSA cast is null-safe; two HTTP
  response-body readers close.
- B-1 /api/rec-bridge is CREATE-ONLY (commit with
  currentDocument{exists:false}) — the old create-or-replace PATCH
  re-opened evidence tampering the rules reserve to the owner: a
  compromised kid could overwrite its uploaded chunks with junk / forge
  meta before the owner downloaded, and a crafted recId could clobber
  ANOTHER device's docs (retries stay idempotent-200, foreign docs 403).
- B-2 EMPTY number/name are legal on the bridge (a nameless call on a
  black-holed channel was hard-400'd — the exact case the bridge exists
  for); B-4 appType 'full' is reserved for the OWNER EMAIL (any
  attacker-created account used to register as an owner and receive the
  watchdog's kid-silence alerts); B-6 unknown POST paths 404 instead of
  falling into the /api/send flow; B-7 the watchdog logs when its caps
  truncate an alert pass; B-5 the per-isolate pair-serve counter is
  documented as a known limit (KV would be just as approximate).
- B-3 (rules, kid-aware-10) mediaFieldsBounded() now also bounds
  callsReport / notifReport / fileList / fileDone — the report +
  file-transfer payloads were missing from the SNR-5c list.

KID DECOY UI
- I-1 the permission chain's arm collector only resets on a GENUINELY
  NEW arm (the StateFlow re-emission after every re-composition used to
  wipe the saveable recovery state — the F-36 fix was dead code in every
  real recovery path); I-2 the next-prayer highlight rolls to tomorrow's
  Fajr after Isha (was simply gone every evening); I-3 a dhikr reset
  during a tap burst no longer resurrects the old count; I-4 the Profile
  checks, the Hijri today-card and the greeting/ayah/hadith cards roll
  at midnight; I-5 one dua reference loses its stray ")".

Tests: rec-bridge.mjs gained the create-only/idempotency/foreign-doc/
empty-name pins (all pass locally, 16/16); smoke.mjs pins the new
exact-match routing; every other Worker suite (ttl, watchdog, mint,
media-key-race, pair-rebind, pair-report, rt-bridge) passes locally
unchanged; the rules emulator suite (83 tests) runs in CI on the
kid-aware-10 deploy.

## v1.23.56 — the mute, CORRECTED: local playback mute during the live session (versionCode 174)

The owner's 2026-11-12 clarification, verbatim: "Ami bolesilam realtim
video chola kalin jodi chai kono shobdo dhunbo na shudhu dekhbo tokhon
jeno mute hoy sheita… Ar control ta akbar ektu deikho kono shomosha
ase naki." What v1.23.55 shipped as "REMOTE MUTE" silenced the KID
phone's ringer — a misread. What the owner asked for is the OPPOSITE
direction: while watching the realtime video, silence THIS (owner)
phone and just watch. Two changes, exactly that:

**1 — SOUND ON/OFF DURING THE LIVE SESSION (the corrected mute).** A
full-width toggle on every live sound-carrying realtime session
(AUDIO / VIDEO CALL / SCREEN CAST), right under the SPEAKER/EARPIECE
row: "MUTE SOUND — watch without hearing" flips to red
"SOUND: MUTED — tap to hear again". Only THIS phone's playback goes
silent — the video keeps rendering, the session keeps running, the
other phone keeps sending, and the speaker/earpiece choice survives an
unmute. In FULLSCREEN the same toggle is a small SOUND ON / SOUND
MUTED chip on the bottom-right corner (its tap is consumed, so it
never triggers tap-anywhere-to-exit). Implementation: every inbound
WebRTC AudioTrack is captured at arrival and disabled + volume-zeroed
(the belt-and-braces pair); the state is remembered in the client so a
relay-retry rebuild that swaps the track mid-session re-applies the
mute at arrival instead of blasting sound through it. Every NEW
session starts audible.

**2 — the CONTROL screen gets the same SOUND toggle** (the "control ta
deikho" review's finding): the Screen Control session also plays the
other phone's microphone, but had NO way to silence this phone — a
SOUND: ON/OFF button now sits in the TOUCH/DRAW/GUIDE row. Inert
against a pre-v1.22.16 kid (no audio track exists); harmless.

**THE REVIEW ITSELF** ("kono shomosha ase naki") — the LIVE VIEW and
Control control surfaces were re-read end to end. Findings: the
v1.23.55 "MUTE PHONE" button was the misread above (REMOVED — the
owner UI for the kid-side phone-mute is retired; the `mute_toggle`
wire, the kid-side handler and `toggleMutePhone()` stay for compat,
same pattern as the removed camera buttons); SPEAKER/EARPIECE
enabled-states, the FLIP/WIDE buttons, the control screen's
TOUCH/DRAW/GUIDE/REC/keys/AUTO-UNLOCK/PULL/END flow and the
tap/drag/draw gesture plumbing were all checked and are sound; no
other defect found.

## v1.23.55 — THE OWNER'S FOUR: fewer realtime buttons, REMOTE MUTE, alarm-only-full-volume, and the stuck-recordings cure (versionCode 173)

The owner's 2026-11-12 19:22/19:25 field reports, verbatim: "Realtime e
hudai eto feature er dorkar nai… 2 camera option bad deu akbare
remove… bad diye mute option jog koro… ar shudhu matro alarm er sound
jor kore full hobe ar kono sound full hobe na… recording e dekho akhono
pending ase." Four changes, exactly that.

**1 — CAMERA (RT) and BACK CAM (RT) REMOVED from the LIVE VIEW card.**
The two camera-only realtime buttons are gone ("remove akbare"). No
capability was lost: VIDEO CALL still carries the front camera, and its
FLIP CAMERA control reaches the back lens mid-call; the kid's
`KIND_CAMERA` / `KIND_BACK_CAMERA` engine branches and the
`rt_camera` / `rt_back_camera` wire types stay for old-owner compat.

**2 — REMOTE MUTE (in their place).** A new `mute_toggle` signal (the
callrec_toggle shape: message "on"/"off", device-doc field `phoneMuted`
as the slow-path source of truth, presence-tick ensure + re-assert so a
missed signal or a raised volume heals within ~15 min) zeroes the kid
phone's MUSIC / RING / NOTIFICATION streams. The ALARM stream is never
touched, and in-call volume is untouched — the holder can still hear
their calls. The button lives exactly where the camera buttons were,
shows live state from the device doc ("PHONE MUTED — UNMUTE" in red
when active), and rides the lockNow command/ack machinery with a
dedicated 10-min observer.

**3 — ONLY THE ALERT ALARM PLAYS AT FULL VOLUME.**
`AlarmAudioManager.applyAlarmStreamVolume` now forces STREAM_ALARM to
max on every alarm (pre-alarm level saved and restored on stop — the
v1.22.25 plumbing). This reverses v1.23.33's M-49 "lift a silenced
stream to 1/3" policy by explicit owner order; LIMITATIONS §9
rewritten. On the other side of the rule, `RtAudioRoute.apply` no
longer forces STREAM_VOICE_CALL + STREAM_MUSIC to MAX in speaker mode
— both routes now cap at voice 90% / music 60% (the earpiece ratios),
and the two "MAIN SPEAKER at full volume" UI texts now say "(volume
capped)". Kid-side Quran playback, recording playback and notification
sounds never forced volume and stay as they were.

**4 — THE STUCK-RECORDINGS CURE: /api/rec-bridge (RT-C's cure, applied
to the call-recording queue).** The 19:25 report's "2 recordings still
on that phone, waiting for network" was the realtime disease in a
different organ: every chunk / meta / badge write rides the SAME
Firestore gRPC channel that dies silently on the BD carrier NAT, so a
stuck recording burned every 60 s attempt forever, WorkManager's
CONNECTED constraint never re-armed (the carrier link is up), and the
honest badge write died with the channel — the owner's line stayed
stale even after a fix. v1.23.55 gives the queue the out-of-band
escape v1.23.54 gave realtime: `RecBridge` (kid side) tries the direct
write first (healthy path pays nothing, 30 s bound) and escalates to
one plain-HTTPS call to the Worker's new `/api/rec-bridge/write`
(`op=chunk|meta|state`). The Worker re-implements the rules because the
service account bypasses them: kid role + did claim required, the did
stamped from the TOKEN (a forged body did is ignored), chunk doc ids
pinned to `^{recId}__c{seq}$`, data < 900k, every meta field capped
exactly like `recMetaForKid()`, `status` pinned to 'ready' server-side,
and `op=state` can only patch `callRecPending`/`callRecMuted` on the
caller's OWN device doc. 300 req/5 min per did + App Check + the route
ceiling. Kid-side wiring: the upload worker's chunk/meta writes and the
badge merges are all direct-then-bridge now; `CallRecController.ensure`
enqueues the upload worker FIRST (a stalled device-doc read can no
longer starve the re-arm) and bounds its flag read at 8 s; the worker
refreshes the badge after every pass. Owner side: a manual SYNC NOW
with something waiting fires a `wake_nudge` push (FCM high priority ->
presence tick -> upload re-arm, bridge handles the dead channel) and
then re-pulls in a bounded loop (5 passes x 30 s) so the owner does not
have to hammer the button. The 2 stuck CLK-LX2 recordings drain on the
kid app's next wake after both phones update.

Tests: +13 worker (rec-bridge.mjs: role gate, token did-stamping vs
forged body did, chunk/meta/state caps + shapes, pinned status, own-doc
state patch, same-shape 404) +5 JVM (RecBridgeBodyTest: wire contracts
and the client-side caps mirroring the rules); rec-bridge added to the
CI deploy gate.

Also shipped: the SYNC NOW button no longer lies about a stale badge
(badge writes are resilient), and the LIVE fallback audio rides the
same capped route as realtime (one `RtAudioRoute` change covers both).

## v1.23.54 — RT-C: the HTTPS signaling bridge (versionCode 172)

The 17:32 field report closed the loop on v1.23.53: the SAME "never
received this phone's connection answer" verdict with kidDiag frozen at
its first line while 27 relay candidates were WRITTEN — the kid's
Firestore gRPC channel died mid-handshake on the BD carrier NAT, and
every cure (kick ladder, honest diag, terminal status) rode the same
dead transport. RT-C adds the out-of-band path: two plain-HTTPS Worker
endpoints (`/api/rt-bridge/session` reads the session doc with the same
did-binding as the rules; `/api/rt-bridge/write` accepts ONLY the
kid's kidDiag / status / stopReason at the kid-aware-9 caps) and five
resilient wrappers on the kid side (`readSessionResilient`,
`getOwnerIceResilient`, `setKidDiagResilient`, `setStatusResilient`,
`endSessionResilient`) — direct Firestore first, ONE bridge call on
failure, all 20 RealtimeService call sites switched. Full rationale in
the v1.23.54 commit message.

## v1.23.53 — RT-A + RT-B: the field root cause and the 10-minute cap

Two changes the owner's 2026-11-12 field reports demanded directly, on
top of v1.23.52's 34-fix train: "realtime thik i hosse na" (why is
realtime still failing?) and "10 minute por automatic off hoye jay —
eita bondho koro" (stop the 10-minute auto-off).

**RT-A — the stale-cache lie that defeated the entire stall train
(HIGH, THE field root cause).** Every one-shot signaling read
(`readSession`, `readSessionDocStatus`, `getOwnerIce`) used a
default-source `get()`. Firestore's DEFAULT source serves the LOCAL
CACHE whenever the SDK believes it is offline — and the kid's cache
always holds the session doc (its own latency-compensated offer /
candidate / diag writes) WITHOUT the owner's `answerSdp`. So exactly
when the v1.23.26 A3 poll existed to catch a stalled listen stream —
SDK offline, radio flapping on the BD carrier NAT — the poll's `get()`
came back "successful" with the stale cached doc: `readStreak` reset
to 0, the v1.23.34/41 kick ladder never armed, kidDiag froze at its
first line, and the 40 s watchdog's last-chance reads lied the same
way. The session died as "no answer read / cloud stalled" while the
answer sat committed on the server — the exact signature of every
2026-11-12 owner screenshot (kid host=6 srflx=7 relay=36, offer +
candidates SEEN, answer never "read"; the owner's verdict blaming the
kid's cloud link was honest-but-wrong). A cache-served failure cannot
be told apart from success by the caller, so the only correct fix is
to never ask the cache: all three reads are now WIRE-ONLY
(`Source.SERVER`) — the SERVER's doc (answer present) or a failed Task
(offline → null → readStreak++ → the kick ladder finally runs on
every stall). Cost: a SERVER-source get always bills one read; the
A3 poll's cadence (5 s / 15 s) is unchanged in order.

**RT-B — the 10-minute cap is GONE (the owner's explicit order).**
`RT_SESSION_MAX_MS` (kid-side `delay(10 min) → cancel`) is deleted.
A direct session now runs as long as the LINK lives:

- **Kid-side orphan guard** (`RtOrphanGuard`, pure + JVM-tested, 7
  tests): the engine now surfaces DISCONNECTED (it used to sink into
  `else -> Unit`), and the guard ends a session only when the pc has
  been down continuously for `RT_ORPHAN_GRACE_MS` (3 min — nothing
  that could still heal or rebuild is cut: a relay-retry rebuild is
  ~15 s + 35 s, ICE consent expiry surfaces at ~30 s) or when a
  never-connected session outlives its 5-min belt (the setup
  watchdogs normally end those at ~45-95 s). Verdicts are honest and
  owner-facing ("the direct link stayed dead for 3 minutes…");
  old-kid "session cap reached" stopReasons still translate (mixed
  version pairs).
- **Power renewal on BOTH sides**: the once-per-session 11-min kid /
  14.25-min owner wake+wifi windows would now expire under a long
  stream (the LV-2 failure class reborn). Both sides re-take the CPU
  window and push the generation-guarded wifi release forward every
  `RT_LOCK_RENEW_MS` (4 min, window 5 min) while the session lives;
  a crashed process still loses each lock within one window.
- **CONTROL display locks**: the dim/bright screen locks ride the
  same renewal (single taker `takeControlDisplayLock` +
  `controlDisplayBright` mode flag), and DimWakeActivity's control
  cap went 10.5 min → 60 min (the real exit stays the
  `controlDimAwake` flow).
- **LIVE audio cap 10 min → 30 min** (`LIVE_AUDIO_MAX_CHUNKS`
  300 → 900): the same "auto off" complaint, the cloud-chunk sibling.
  It stays a CAP — unlike realtime — because every 2-s chunk is a
  Firestore write+delete; an uncapped forgotten stream would eat the
  daily quota and take signaling down with it. Help text updated.
  The owner-side mid-stream bounds (link-loss grace 45 s, honest
  verdicts) are unchanged — they key on real link death, not clocks.

**Compatibility:** wire-format unchanged (no new fields; the orphan
guard is kid-internal). Old owners show the new stopReasons verbatim;
old kids' "session cap reached" still translates. Tests: 269/269 per
flavor locally (262 + 7 new RtOrphanGuardTest).

## v1.23.52 — THE REALTIME TRAIN: the full-flow audit's 34 fixes (kid-aware-9)

The realtime family's line-by-line audit (35 findings: 3 HIGH, 14 MEDIUM,
18 LOW) against v1.23.50. Every finding was re-verified against the current
tree before touching anything — one (LV-5) was found NOT to be a bug in the
current code and is skipped with reasoning; the other 34 are fixed, plus two
extra bugs the fresh pass itself found (the AUTO-UNLOCK inline pull never had
the L-26 import-quiescence ladder, and the pull verdict counted its imports
before waiting for them).

**The three HIGHs.**

- **LV-2** — `LiveStreamService.acquireWakeLock` still had the exact
  `if (wakeLock?.isHeld == true) return` anti-pattern the v1.23.43 R-LOCK fix
  removed from RealtimeService: a REPLACING stream inherited the old stream's
  11-minute CPU deadline (9 minutes spent → ~2 left → doze froze the live
  feed mid-stream, status still "live"). Locks are now taken FRESH every
  stream (release + acquire, the R-LOCK pattern) plus the Wi-Fi
  FULL_LOW_LATENCY lock RealtimeService has held since v1.23.20 — with the
  screen off, ROM power-save radio was chopping LIVE chunk uploads into
  bursts.
- **LV-4** — a straggler chunk that passed the `live.active` guard just
  before STOP LIVE could land its `offerWav` after the engine's `stop()`
  released the AudioTrack and restored the route: `pumpPlayback` built a
  brand-new track NOTHING would ever release (leak) and re-applied
  `RtAudioRoute` + `liveSessionActive=true` after the restore — the exact
  R-9 mirror damage, and MODE_IN_COMMUNICATION stuck app-wide. The engine now
  carries a stop-latch (`stop()` sets it, `beginSession()` clears it) making
  "no pump after stop" an engine-level invariant instead of a caller-ordering
  hope. The stop itself is now epoch-guarded-delayed ~2 s (LV-11) so the
  reorder-flush tail (v1.21.5 N3 "plays what it can") actually plays instead
  of being cleared 20 lines later.
- **UG-1** — replaying a trail recorded on phone A against phone B typed the
  wrong digits in the wrong places (keyguard layouts differ per model) and
  burned B's failed-attempt counter — some ROMs escalate to lockout/wipe.
  The Replay screen marks other-phone trails ("OTHER PHONE") and disables
  the button; the ViewModel refuses a target mismatch with an honest
  explanation. Blank target (pre-v1.23.28 owner-recorded trails) passes.

**The LIVE chunk-streaming MEDIUMs (LV-1/3/6/7/8/9/13):** a STOP delivered
inside onStartCommand's assignment window killed the old job and left the
just-launched stream as a zombie (stop-generation latch + post-assignment
re-check); the cameraGate's try/finally started ~55 lines after the acquire —
an owner STOP mid-bind-ladder leaked the camera unblock for its whole TTL
(gate now closed by a finally that starts at the acquire); the stale-stop
guard's fallback clock is server-anchored SignalClock, not the local wall
clock (a skewed kid clock made every STOP look hours off); the LIVE chunk
listener's `onError = { }` is now the F-17 re-attach ladder (5 s / 30 s) —
a hard listener loss used to sit silent while the 45 s idle watchdog blamed
"the phone stopped sending"; the honest 7-push give-up used to leave
`live.active=true` forever (startLiveStream's early-return blocked every new
session) — one more grace minute, then a terminal close; `startRecording()`'s
return is checked (a refused start fell into the read loop, where some ROMs
deliver exact-zero frames forever — writes succeed, the owner listens to
nothing) and 4 consecutive all-zero chunks at stream start fail honestly as
`live_audio_mic_muted`; the duplicate-wake coalescing window is 185 s so it
covers the FULL 7×25 s wake burst (duplicates 4-7 each did a full stop +
camera rebind — the rebind storm the window existed to prevent).

**The unlock-gesture chain (UG-2/3/4/5/6/9/12/13/14/15):** a pre-replay
`lockq` query fails the replay when the kid's keyguard is ALREADY unlocked
(old kids answer bad_message, timeouts proceed — typing a PIN trail on an
unlocked phone lands its digits in whatever app is open); ugrec chunking is
ADAPTIVE (a legal 64×64-point path trail was ~40 KB per fixed chunk —
unparseable at the owner, the pull "succeeded" with zero gestures; chunks
now halve until under the old 12 KB cap, so new kid → old owner still
works); the assembler bounds the assembled TOTAL step count (`total` bounds
chunks — 64×16 = 1024 steps was legal); the pull quiescence ladder now
exists in BOTH screens (autoUnlock's inline pull never had it — the fresh
trails missed the re-list and AUTO-UNLOCK said "NO recorded unlock trail"
on a phone full of them); the kid announces its trail count (`ugtotal:`)
before streaming so the verdict can say "4 trails were on that phone but
only 3 arrived — PULL AGAIN" instead of green-over-loss; an unlock observed
while a control session is live DISCARDS the open burst (the PatternRecorder
has had this M-37 guard since v1.23.33 — a poisoned half-typed trail in
AUTO-UNLOCK burns wrong attempts); the structured `provenUnlocked` flag (set
only by the kid's own keyguard observation, riding the wire and the at-rest
JSON) outranks the kid-controlled "unlocked" NAME in bestUnlockTrail — with
no flag anywhere the old name heuristic still applies (old-kid compat);
chunk provenance is first-landed-chunk-wins with mismatch-drop; a Keystore-
lost store (factory reset / credential clear) answers `store_corrupt` — an
honest data-loss failure instead of "no recorded unlock trails yet"; and a
keyguard click storm no longer builds an unbounded digit string (cap above
the legit 64-step ceiling, poison + drop).

**The WebRTC core (RT-1/RT-2):** seven owner-side failure paths (wake
timeout, camfail, capfail, ctrlerr, ping-echo, no-frames, dc-open watchdog)
now mark `terminalDocStatus` before writing their honest "failed" — the
owner leaving the failed screen (`stop(byOwner=true)`) used to overwrite the
autopsy with "stop" (and `stop()`'s write is finally runCatching'd); an
offer arriving with its first candidates in the SAME snapshot while
`createPcAndAnswer` was still queued on the executor silently DROPPED them
(they came back only on the next doc write — usually our own answerSdp, but
a quiet channel made it 15 s+ of ICE pairing delay against the 35 s
deadline) — they now queue through the executor exactly like pre-answer
candidates and drain on the answer's onSetSuccess flush.

**Owner UI / control session (CT-1/CT-2/UG-7/UG-8):** 'cancelled' acks are
counted as ABORTED, never as ok (the owner's own stop force-completes
pending acks with that word and nothing landed — a mid-replay stop used to
read as a flawless finish); every import/pick/AUTO-UNLOCK decision uses the
SESSION-frozen target instead of the picker's current value (a mid-pull
switch tagged phone-A's trails as phone-B's — the GUIDE overlay and one-press
unlock then replayed B's positions onto A's keyguard); three consecutive
failed/unanswered replay steps abort with an honest note instead of
grinding the remaining steps (up to 5.5 minutes of "replaying" over
failures).

**The LOWs that still mattered:** undecodable chunks are counted and their
docs deleted (a garbage-only feed kept the session green forever — the idle
watchdog re-arms on every landing chunk); a mid-session sample-rate change
recreates the AudioTrack (8 kHz PCM into a 16 kHz track was 2×-speed
chipmunk); chunk docs carry `expiresAt` +35 min so the worker's 30-minute
TTL cron bounds orphans to ~35 min even when the app-side sweep dies with
the process (they sat the full 26 h before); the kid's chunk counter is
generation-tagged (a cancelled lane's stale write clobbered the replacing
stream's count); AtomicWrite uses unique tmp names (two concurrent writers
of one store interleaved into one corrupt envelope — silent trail loss) and
stale tmps are swept.

**Rules (kid-aware-9, RT-3):** the rt_sessions kid-update branch bounds
EVERY kid-writable field — kidDiag < 2000 (app writes ≤1800), stopReason <
600 (app writes ≤500), offerSdp < 24000 (real offers 4-14 KB), kidIce <
4000, kidCandidates < 128 entries. The status bound was the only one — a
compromised kid could grow its session doc toward the 1 MiB cap per update
(a monitoring-evasion storage bomb). Six new emulator suites prove both
sides (honest shapes pass, every oversize denies); 83/83 rules tests pass.

**Verified NOT a bug (LV-5):** the audit claimed the permission/a11y
early-bails neither report failure nor stop a running stream — the current
code already reports an honest failure on every early-bail path, and the
service teardown (`stopSelfClean` → `onDestroy` → `stopStreamInternally`)
stops the old stream; stopping it the way the audit proposed would have
killed UNRELATED streams (an audio stream when SCREEN's a11y check fails).
Skipped with this reasoning rather than "fixed" into a regression.

**Tests:** +9 JVM (protocol: lockq/ugtotal round-trips, adaptive chunking
under the old cap, normal cadence unchanged; store: assembled-steps cap,
provenance first-wins + mismatch drop, proven-flag wire round-trip + the
best-trail promotion/compat; recorder: injected-unlock discard, digit-storm
poison) and +6 rules emulator suites. Both flavors: 262 tests green.
Compatibility: every wire addition (`ugtotal`, `lockq`, the `ok` flag) is
additive — old owners ignore the new lines, old kids just don't send them.

## v1.23.51 — THE SNR TRAIN: honest photo verdicts, the full retry window, and reopen recovery

The post-v1.23.50 SNR audit of the snapshot full-flow found the owner's
photo experience lying in the single most common real-world failure
shape: when the kid's BACK lens fails (the documented Vivo / Oppo /
Realme HAL rebind class), the owner saw the front photo — and then,
1-2 s later, the FALSE "Photos received but could not be decoded — try
again". The capture contract ("kid captures, saves to cloud with retry,
owner receives, cloud copy deletes") is now enforced end to end: no
mock step fails, late photos within the retry window deliver, and
payloads that land while nobody is watching get recovered on reopen.

* **SNR-1 (HIGH) — deliverPhotos re-entry no longer fakes a decode
  failure.** The decode/save/display body is shared by four call sites
  (live images listener, completion-marker drain, grace last-chance
  read, 90 s ceiling / nudge ladder), and every doc change re-emits the
  whole images map — the kid's photoSetComplete marker write re-emits
  (front, null) right after the front photo latched. The old body folded
  "nothing new arrived" into the same else branch as "junk payload",
  finalizing with error=true, wipe=false and CANCELLING the gate before
  the honest per-lens verdict (back_capture_failed) could land — the
  honest branches were dead code. Nothing-new is now a silent no-op
  (hasNewPhotoLens, pinned by unit tests); every ladder call site falls
  through to its own honest verdict; the ceiling's final message is
  state-aware ("No photos arrived" is reserved for a kid that truly
  stayed silent); observeSignalImages value-dedups the marker
  re-emission churn.
* **SNR-2 (MEDIUM) — the old-kid grace covers the full 91 s back-upload
  retry window.** The kid's upload ladder is 2 × 45 s attempts + 1 s
  delay, and the back upload starts when the front lands here — so a
  back photo whose attempt-1 timed out on a slow link landed at 61-91 s,
  after the 60 s grace had already finalized "missing" + wiped. Grace is
  now 100 s (derived); the marker path still finishes healthy sets in
  ~3 s, so only old kids (≤ v1.19.6) feel the wait — and they get the
  photo instead of a false verdict.
* **SNR-3 (MEDIUM) — reopen recovery for pending capture payloads.** A
  snapshot / screenshot / ambient audio that landed while the Sender
  screen was closed sat unconsumed until the next capture's privacy
  sweep deleted it — "functionally lost" though the kid did its job.
  Call recordings had CallRecSync.syncOnce and reports had
  findRecentReportSignal; captures now have the same contract: on every
  target change (init restore or device switch) one bounded pass looks
  up the newest unconsumed payload doc, decodes + CHECKED-saves it
  locally and only then wipes the cloud fields.
* **SNR-4 (LOW) — createdAt is server-stamped.** The owner-written
  Timestamp.now() rode the owner's wall clock: an owner phone >24 h
  behind made every signal look expired to the kid and the whole command
  stream silently dropped. Both sendSignal and sendAccountLinkSignal now
  write FieldValue.serverTimestamp() (the RealtimeSignaling precedent),
  so every expiry comparison — FCM sentTime, SignalClock anchor, the
  Worker's 26 h TTL cron — runs on infrastructure clocks.
* **SNR-5 (LOW) — hardening trio.** SignalClock's anchor is monotonic
  (a push held in Doze for hours can no longer drag nowMs backward);
  observeDoc's re-attach ladder counts attempts with an AtomicInteger
  (listener thread vs coroutine); the Firestore rules kid-update branch
  bounds its media payload fields (frontImageBase64 / backImageBase64 /
  screenshotBase64 / audioBase64 / usageReport < 900 000 chars, the
  chunk-data bound, plus 64-char per-lens error words) — the status
  bound from I-20 left them unbounded. Rules tests pin all of it.

## v1.23.45 — THE REPORT-ONLY NINE: every deferred realtime audit item, fixed

The v1.23.43 all-situations audit fixed 9 of its 19 findings and deferred
nine as report-only. This release implements all nine — the owner's fresh
2026-11-11 screenshot (CHECK REALTIME: "network is blocking the
connection", kid host=6 srflx=5 relay=18 vs owner host=3 srflx=2 relay=5)
is exactly the failure class several of them target: two phones holding
healthy TURN allocations that still never paired, with a verdict that
could not tell WHICH half of the link died.

* **R-1 — the ownerIce publish ladder (RealtimeClient).** The owner's
  TURN-credential share (`ownerIce`) was ONE fire-and-forget write; when
  it silently failed and the kid's own fetch also failed, the kid gathered
  ZERO relay candidates and the session died as "network is blocking"
  while the fix never landed on the doc. The share now runs OFF the
  answer's critical path (the kid only reads ownerIce when its own fetch
  already failed) with the 3-attempt 2 s/4 s backoff + channel KICK the
  candidate flush loop has had since v1.23.33.
* **R-2 — old-kid answer-receipt fallback (RealtimeClient).** The
  v1.23.42 honest verdict latched on the "answer received" diag line —
  written only since v1.23.26. A healthy OLD kid (≤v1.23.25) that took
  the answer and then genuinely failed ICE was misread as "never received
  the answer" and blamed for a cloud-link stall. The latch now also
  accepts the post-answer diag lines every kid since v1.15.0 writes
  ("…after the answer…", "attempt 2 started", "selected pair").
* **R-3 — the terminal-doc snapshot race, BOTH sides.** The kid's teardown
  deleted the session doc immediately after the terminal write; a
  snapshot listener could coalesce write-then-delete into one "vanished"
  event and the owner's card hung on "live". The kid now holds the doc
  1.5 s (`RT_TERMINAL_SNAPSHOT_GRACE_MS`) so the terminal snapshot
  delivers; the owner's 5/15 s poll gained the tri-state belt — a
  CONFIRMED missing doc (read OK, doc gone) after we had seen it once now
  ends the session honestly instead of waiting for the pc watchdogs.
* **R-4 — control commands are exactly-once (kid + owner).** The kid's
  gesture dispatch had no seq memory: the same `ctl:` message delivered
  twice would inject the same tap / PIN digit TWICE. A bounded per-session
  seq→ack memory now re-acks a duplicate with its stored outcome verbatim
  and never injects it again (ugrec chunks were already deduped by the
  assembler since v1.23.33). The owner side symmetrically drops duplicate
  acks (seq 0 exempt) so no consumer ever sees one seq twice.
* **R-5 — screen-session uplink telemetry.** Camera sessions get
  sent/dropped/bytes stats from WebRTC for free; the data-channel screen
  pump reported NOTHING — a frozen feed could not tell "the kid's uplink
  died" from "my downlink died". The pump now counts frames sent /
  dropped-for-backpressure / bytes and writes an `uplink: N frames sent
  (X KB), M dropped` kidDiag line every 15 s, so the session autopsy
  names the right half of the link.
* **R-6 — the 24 h TTL no longer trusts the kid's clock.** Every delivery
  path compared the owner-written `createdAt` against the KID's wall
  clock: a kid clock >24 h ahead silently dropped its ENTIRE command
  stream as "expired". The FCM path now compares `createdAt` against the
  FCM server's `sentTime` — both ends of that comparison are server-side
  clocks. The doc paths (fallback listener + catch-up sweep) compare
  against the new `SignalClock`: the newest FCM server-time sample
  extrapolated on the monotonic clock, which IS the plain local clock
  before the first sample (healthy phones behave exactly as before).
  (The realtime wake path went clock-free in v1.19.3; signals now match.)
* **R-7 — a mid-dispatch process death no longer loses the command for
  30 min.** `markProcessed` durably consumed the signalId BEFORE the
  dispatch ran: a process death mid-dispatch (OOM kill, force-stop, power
  loss — no catch executes, no failed write lands) left the cloud doc
  non-terminal while the dedupe ring blocked every re-delivery for 30
  min; the command was lost, then re-fired half an hour late by the next
  catch-up pass. The ring's entries are now two-phase:
  `markInProgress` writes a 90 s in-progress entry — a re-delivery past
  that grace re-dispatches (the one-shot ladders re-read every ~75 s, so
  a crashed command re-fires within ~2–3 min, not 30) — and
  `confirmProcessed` latches the full 30 min window on every dispatch
  exit (delivered, failed, or crash-guarded terminal write). Only a
  mid-run coroutine CANCELLATION deliberately stays unconfirmed, so its
  re-fire is timely too. Old ring files parse as confirmed (field
  default) and old APKs ignore the new field — compatible both ways.
* **R-8 — the FcmService main-thread "singleton touch" removed.** The
  `app.alarmEngine // touch singletons early (init on the main thread)`
  line was a dead field read (every singleton is constructed in
  Application.onCreate) whose comment implied init work happens in the
  FCM window. Gone.
* **R-9 — the realtime teardown LIVE-active audio-route mirror guard.**
  The LIVE audio teardown has guarded against a still-live realtime
  session since v1.14.0 (`realtimeOwnsRoute()`); the mirror was missing —
  ending a realtime session put the phone back to MODE_NORMAL + original
  volumes while a LIVE stream was still playing, silencing it
  mid-listen. `RtAudioRoute.liveSessionActive` is set for exactly the
  LIVE track's lifetime and the realtime teardown now defers restore()
  while it is up; the last session out restores.

NO wire change, NO rules change, NO manifest change, NO Worker change —
every fix is inside the two realtime classes, the sender's live-audio
engine, the two delivery listeners, the dedupe store + signal handler,
and RtAudioRoute. Old owner + new kid and new owner + old kid both keep
working (R-2's fallback markers only LOOSEN a verdict; R-3's owner belt
only adds a terminal path; R-4's dedupe is invisible to a well-behaved
peer; R-7's in-progress entries are invisible to an old APK).

`scripts/verify_v1_23_45.py` — structural checks. versionCode 163 — a
plain update-over for both phones (same pinned key).

## v1.23.44 — THE TRIO AUDIT: alarm / snapshot / screenshot line-by-line + the twice-approved kid chain finally executed

The first feature-by-feature deep audit (owner direction: "akta akta kore
feature audit korbo akdom line by line deeply"). Eleven findings across the
alarm / snapshot / screenshot trio, all fixed — plus K-1~K-4, the kid-chain
fixes that were approved twice in earlier sessions and never executed.

**AL-1 (HIGH) — the pending-stop latch ate the NEXT alarm.**
`AlarmEngine.stop()` armed `notePendingStop()` unconditionally — with nothing
ringing and no START in flight it armed a NULL-target latch, and
`consumePendingStop()` reads a null target as "the startup race", so the next
real ALARM within 10 s was silently swallowed and acked "delivered". That is
the "alarm májhé májhé bajé na" shape: a failed IDENTIFY's auto-stop, an
untagged teardown STOP, then an ALARM within 10 s of it. The latch now arms
only when a stop can actually land on something: a ringing alarm, or a START
dispatched within the last ~15 s (`noteStartDispatch()` stamped by every
START funnel — engine, receiver re-fire, receiver test).

**AL-2 — the orphaned startJob: an unstoppable siren.** A replacement
START(B) overwrote the startJob field while job(A) was still suspended on the
cold settings read; the later STOP cancelled only B, A resumed past the
teardown and fired `audio.start()` into a dead service — no notification, no
auto-stop, no kid UI, until process death. Cancel-before-relaunch plus a
`_running` re-check after every suspension window.

**AL-3 — a snoozed TEST alarm re-fired REAL** (M-48 defeated one hop later):
the receiver's `forwardToService` copied only STRING extras, so the TEST
marker died there. Now copied.

**AL-4 — the fallback "siren" was ~1 blip per 25 s** (TONE_PROP_BEEP is
inherently short; the 30 s duration only capped it). Now a 600 ms burst
re-fired every 1 s — a genuine beep-beep cadence. Needs an on-device listen
check by the owner; CI can only prove it compiles.

**AL-5 — a cold-service snooze re-fired a generic empty-id "ALARM"** (the
screen outlived the service; the fresh instance had currentSignal==null and
a stale TEST marker). The alarm payload now rides the snooze intent through
to the re-fire PI (`signalFromSnoozeExtras`).

**AL-6 — the kid stop button is Bengali** ("■ অ্যালার্ম বন্ধ করুন"); the owner
build keeps its label.

**SS-1 — delivered-vs-failed write race (systemic).** `markSignalDelivered`
was a blind `update()`: a failed capture's `markSignalFailed` could land
while the delivered write (backoff tail, up to ~20 s) was still winding
down; the delivered write then landed LAST and flipped the doc back, and
the owner waited forever for photos that had already failed honestly. Now
read-first: a doc already terminal (failed / stopped / expired / delivered)
or unreadable is never overwritten. One fix covers every command that
shares this writer.

**SS-2 — live-frame failure paths forgot to reset `dimWakeActive`** (the
one-shot path resets it in every branch); a stream ending on a failed frame
left DimWakeActivity up to its 12 s cap.

**SN-1 — the photo (90 s) and audio ceilings got the screenshot
last-chance ladder.** The frozen-ROM kid (CLK-LX2 clock: pushes 2-6 MINUTES
late) had the 90 s verdict fire while it was still waking — the kid then
captured and uploaded, but the listener had retired, and the NEXT
snapshot's `clearPreviousImages` sweep deleted those photos (privacy
design). The owner saw "failed" while the kid had actually worked. Both
ceilings now: bounded one-shot read → Firestore channel kick + re-read →
wake_nudge rounds; the live observers stay attached. `SignalResultOnce`
extended with the photo / audio / photoSetComplete fields;
`deliverPhotos` / `deliverAudio` extracted so the ladder and the listener
share one body.

**SN-2 — two noise-heavy photos could kill BOTH** (quality-25 floor was the
end of the ladder; 2 × >440 KB base64 blew Firestore's 1 MiB doc limit and
the write — both photos — was rejected). Now a bounded 0.85×-dimension
re-encode ladder past the floor: the payload is guaranteed under the cap.

**CS-1 — camera wake lock 300 s → 480 s** (the worst-case lens + upload
chain is ~290 s: nearly zero margin; the tail could doze on EMUI-class
ROMs).

**K-1/K-3 (kid chain, approved twice, executed here at last)** — a denial
on a step the SYSTEM silently denies (Android 11+ background-location
dialog blocked by the platform; Android 13+ READ_EXTERNAL_STORAGE
auto-denied with no dialog at all) was read as the human refusing and
HALTED the whole chain for the session on the Home screen. In popup-only
mode such steps are now SKIPPED — the Setup screen's run takes them
through their fallback Settings walks.

**K-2 — optional steps moved after the critical ones**: storage /
local-network used to sit BEFORE battery / device-admin, so an optional
refusal (or silent deny → the old halt) made the CRITICAL dialogs
unreachable — the "chain stuck forever" field shape.

**K-4 — the watchdog dialog is Bengali** ("পারমিশন বন্ধ আছে" / "চালু
করুন" / "পরে"; permission names translated).

## v1.23.43 — THE ALL-SITUATIONS REALTIME AUDIT (backfilled v1.23.44; the notes had lived only in the commit message — M-70/M-71 doc-honesty)

19 findings, 9 fixed in this release: R-EXT (P0 live-session killer —
deadline re-arm on a CONNECTED session), R-EXT-2 (kidProgressMark race),
R-LOCK (wake lock inheritance), R-LOCKW (owner lock 11 min → 855 s), R-TRAMP
(Android 14+ plain-screen trampoline — the YouTube stealth leak), R-STALL
(unbounded readSignalStatus → 8 s), R-STOP (double native teardown →
SIGSEGV-grade), R-STOPDOC (failed doc "stop" overwrite), R-AFFINITY
(HiddenCameraActivity taskAffinity). The other 10 stayed open as the
documented "next batch" (see the v1.23.44 worklog).

## v1.23.42 — THE UNDEFEATABLE SIREN + THE HONEST REALTIME VERDICT (backfilled v1.23.44)

Owner report: *"stop button kete gele alarm o bondho hoye jabe — stop
button na thakle kokhono kono vabei alarm bajbe na"*. The kid stop-UI
back-gesture no longer stops the siren (back is swallowed); AlarmService
re-launches the stop screen every ~2 s while it rings. Plus the honest
realtime verdict: a cloud-stalled signaling write is reported as a cloud
stall, not blamed on the router.

## v1.23.41 — THE KID-PROGRESS DEADLINE (backfilled v1.23.44)

The owner now waits for a kid it can SEE working: kid-progress deadline
extension (max 3), ladder heartbeat, repeatable A3 kick, generation guard,
relay-vs-direct honest path text.

## v1.23.40 — THE ONE-SHOT WAKE NUDGE LADDER (backfilled v1.23.44)

Port of the unshipped v1.23.33 CLK-LX2 post-mortem onto the v1.23.39 base:
the deaf one-shot wake fix (fresh wake pushes while a frozen-ROM kid holds
the first push for minutes), the offer-publish 3-attempt ladder, and the
cancel-first reason-race fix.

## v1.23.39 — THE LATE-VERDICT WATCH: the power screen's answer now lands whenever the phone answers

Owner report: *"administration power er eigula akhono waiting ei thake"*
— both Power screens sat on "Sent — waiting…" for hours. The v1.23.33
audit M-26 already painted an amber "no answer after 2 minutes" verdict,
but the observer was already dead by then: `withTimeoutOrNull` cancelled
the Firestore collect at 120 s, and on an aggressively-managed kid phone
(EMUI-type ROMs) the real answer comes from the ~15-min heartbeat
catch-up — long after the watcher had quit. The verdict froze forever
even though the phone DID eventually apply (or refuse) the power.

This release ports the unshipped v1.23.32 power-console work onto the
v1.23.38 base, merged with the audit trains' semantics (M-25 resultKey
scoping, L-31 red-expired lock/PIN/wipe, M-26's amber as the interim):

* **The observer outlives the 120 s** — it stays attached until a
  terminal status (delivered / failed / expired) or ViewModel death, so
  the real result lands whenever it lands. A 0 → 1 → 2 compare-and-set
  ladder keeps a terminal verdict always winning over the interim one,
  never the reverse.
* **The interim verdict is informative** — after 120 s of silence each
  command shows its own amber text (setting saved / command queued) PLUS
  the target's last-check-in age (one one-shot `peekDeviceStatus` read):
  "asleep" becomes distinguishable from "refusing".
* **A dying stream no longer lies** — when the Firestore listener closes
  without a verdict (audit M6's normal-close error path), the amber
  interim replaces the frozen waiting text instead of omitting it.
* **One observer at a time** — a fresh command retires the previous
  watcher, whose result text it has already superseded.
* **The AdminHealthCard speaks human** — the picked phone's last
  kid-reported `powerErr` is now translated through the same
  `powerReasonText` mapping the result line uses (`powerErrText`), so
  "keyguard_biometrics_refused" reads as the sentence that says what
  that ROM refuses and what to do, not a raw machine string.

`scripts/verify_v1_23_39.py` — structural checks, ALL PASS. versionCode
157. Plain update-over for both phones (same pinned key).

## v1.23.38 — FINGERPRINT BLOCK, KEPT: the red box was honest, the phone was right, the ORDER was the bug

Owner report (the field, kid CLK-LX2 / EMUI 10): *"red
keyguard_biometrics_refused box — eta actually app thik-i bolche… kintu
kaj korsilo block"* — the red box told the truth (EMUI really does throw
`SecurityException` for `setKeyguardDisabledFeatures` biometric bits from
a plain, non-device-owner admin), and the fingerprint block really WAS
working at the same time. Both facts together name the bug:

1. **The ROM applies, then refuses.** EMUI's hardened framework writes
   the biometric bits into the keyguard policy AND throws — which is how
   the block "worked" while every red box said it didn't.
2. **`setKeyguardDisabledFeatures` is a setter, not an OR.** Each call
   REPLACES the admin's whole keyguard policy. The v1.23.30 split ran
   the biometric call FIRST and the rest call SECOND — so every apply
   (and every ~15-min re-assert) ended with the rest call landing last
   and WIPING the fingerprint bit the ROM had just applied. The block
   that used to stick silently stopped sticking, tick after tick.

The fix (AdminPowers, `applyAll` keyguard section):

* **REST FIRST** — the call EMUI-type ROMs accept (no biometric bits)
  runs first, so a biometric refusal still cannot poison the
  notification / camera / widget blocks (the v1.23.30 goal, kept). The
  same call carries the "biometrics back ON" transition: when the owner
  turns fp/fc OFF, a no-biometric-bits call sets the rest AND clears the
  block in the one call the ROM accepts.
* **FULL SET LAST** — the biometric call goes last and carries the whole
  desired policy (`restFlags or bioFlags`), so nothing after it can wipe
  what it set. On an AOSP-type ROM it simply succeeds.
* **READ-BACK VERDICT** — when that call throws, the app no longer
  trusts the exception: it reads the phone's own stored state
  (`getKeyguardDisabledFeatures`, API 17+ — safe at minSdk 26). Bits
  present = the OEM applied-then-refused = **counted as ON, green**.
  Bits genuinely missing = the honest `keyguard_biometrics_refused` red
  box — and the owner text now says the phone ITSELF confirmed the
  switch did not stick, instead of blaming the error alone.

Pure verdict helper `biometricsAppliedDespiteRefusal` + 4 new JVM tests
in `AdminPowerCfgTest` (all-bits-present, any-bit-missing, read-failed,
zero-demanded). Wire format, signals, doc fields, manifest: zero change.
`scripts/verify_v1_23_38.py` — structural checks, ALL PASS. versionCode
156. Both phones should update; the kid phone re-asserts the whole
powerCfg on its next presence tick — the fingerprint block comes back
(and finally shows green) without re-pairing or re-granting anything.

## v1.23.27 — UNLOCK RECORDS PULL: the kid phone records its own unlock, the owner pulls it


The v1.23.22 Unlock Replay had one honest weakness: the owner recorded the
unlock trail BLIND (drawing the PIN on a black feed against an approximate
GUIDE overlay). This release closes the loop from the other side — the kid
phone's own lock screen records the holder's REAL unlock as it happens, and
the owner fetches it with one press. versionCode 143.

* **Kid-side unlock recorder** (`UnlockRecorder`, pure Kotlin) — the kid
  flavor's accessibility service config now requests exactly TWO event
  types (`typeViewClicked` + `typeAnnouncement`) plus
  `canRetrieveWindowContent` (the FULL flavor's config stays event-less —
  no behavior change on the owner's own phone). Every keyguard PIN digit
  press arrives as a VIEW_CLICKED with its label ("5", "৫"…) and its
  on-screen bounds; the recorder turns a burst of them into the SAME
  `RecordedStep` trail the owner records by hand — positions + digits +
  pacing. A burst closes on a quiet gap, a wrong-PIN announcement (named
  "… wrong") or the actual unlock (named "21:14 4279 unlocked"), and
  lands in the phone's own private `unlock_gestures/` store.
* **The injection guard** — while a control session is live (the owner
  driving or replaying), the recorder ignores every event and drops any
  open burst: the owner's own injected taps are not the holder's fingers
  and can never be recorded as a "kid unlock". Set by `RealtimeService`
  for the whole session lifetime, cleared under the same ownership guard
  as the dim wake lock.
* **`ugpull` / `ugrec` protocol** — ONE new owner→kid command and ONE new
  kid→owner message on the existing control channel: the owner asks, the
  kid streams its saved trails back as `ugrec:` chunks (16 steps each,
  hard 12 KB chunk ceiling, ids + totals validated), then acks `ctl_ok`.
  The owner re-assembles chunks with the `WireAssembler` (out-of-order,
  interleaved and duplicate chunks tolerated; a gesture fires exactly
  once, when complete). Old kids simply never answer `ugpull` — the pull
  ends with a clear failure, nothing breaks.
* **PULL FROM THAT PHONE** — the Unlock Replay screen's new button: one
  short control session (the same wake + cold-retry pipeline as REPLAY),
  one command, live-import of every complete trail into the owner's own
  store (already-held ids skipped, so re-pulling is a cheap delta), then
  the session ends itself. Trails show their digits as a "4·2·7·9" hint
  when the kid's keyguard exposed them. Zero = nothing recorded on that
  phone yet — an honest empty answer, not an error.

## v1.23.25 — WAKE-TIMEOUT AUTOPSY: the check that failed on a phone that HAD woken


Owner report (2026-11-07): "Realtime check failed hoy kno? Othocho find
hub theke dile thik vabei dekhay… amar app erokom shathe shaathe kaj
korche na" — CHECK REALTIME failed with "The other phone ended the
session — Reason: replaced by a newer realtime command" while Find Hub
saw the phone fine and WhatsApp calls rang instantly. versionCode 141.

**What the full-flow audit found:** that error message is an autopsy
WRITTEN BY THE KID PHONE — it only appears when the kid received a NEWER
realtime command while a session was already running. So the kid phone
HAD woken and WAS executing — the check failed on session bookkeeping,
not on reachability. The one real bug: when the owner's wake budget
expired with no offer ("The other phone did not respond"), RealtimeClient
fired the failure but left the `rt_sessions` doc at `pending` — it was
the ONE give-up path with no terminal write (fail(), stop(byOwner),
camfail/capfail, the connect deadline and the DC/frame watchdogs all
write one). On a frozen ROM the queued wake pushes deliver MINUTES late;
the kid's staleness guard reads that still-pending doc, decides the
session is wanted, and STARTS it — nobody is watching anymore. With two
attempts' pushes queued the late start of the OLD session then REPLACED
the NEWER check the owner was still watching: the exact screenshot
error, plus a zombie engine burning radio on the kid.

**Fix:** the same terminal write every other path already makes —
`setStatus(sid, "failed")` on `appScope` (survives the client's own
teardown) right before `teardown()` in the wake watchdog. Late wake
pushes now get skipped by the kid's tri-state staleness guard, the
session doc dies honestly, and any zombie engine tears down the moment
its status observer sees `failed`.

**Also audited this pass (all verified in code, unchanged):** FCM
priority HIGH on both push backends (Worker + Vercel, parallel fire with
3 s timeouts); all 33 signal types dispatched in SignalHandler with
delivered/failed acks; dual delivery channels (FCM + Firestore fallback
listener + catch-up sweep, 3×50 docs); keep-alive ladder (15-min exact
heartbeat alarm + WorkManager backup + presenceTick on every wake path);
AdminPowers all 14 keys with honest failure reasons + powerErr/powerErrAt
health reporting; SecurityAdmin wipe/PIN/camera-block; control protocol
`ctl:`/`ctl_ok:`/`ctl_fail:` unchanged; CrashGuard SURVIVED shield; TURN
self-healing with owner/kid credential mirroring. One block changed in
`RealtimeClient.kt`, zero wire/manifest/rules changes.

## v1.23.24 — FULL RESTORE: the slim-down is retired, packaging back to the proven shape


Owner request (2026-11-07): "Tumi je app choto korechhile. Oi chotortar
dorkar nai. Tai shob kichhu phiriye ano. Karon dekha jacche kono jaygate
pare na abar nano rokom somossa. Age tumi post shonge shonge ektat-e-i
phone jeger uthto kintu ekhon jacche na ba connect hocche na" — the
smaller APK is not needed, bring everything back; the kid phone used to
wake within one beat of a posted signal and now it does not wake or
connect. versionCode 140.

**What this release does:** the v1.23.16 R8 shrink-only experiment is
OVER. `isMinifyEnabled` goes back to `false` in the release buildType —
the packaging returns to the exact v1.23.15 shape that was live when the
owner says everything worked: no R8 at all, no mapping file, Crashlytics
stacks readable as-is, and every one of the ~47k library class
descriptors ships (nothing for a keep rule to miss, nothing for the
shrinker to amputate). The APK returns to ~34 MB (from 23.0/23.1 MB).

**Why this is the right call, not just the ordered one:** every problem
wave since the shrink turned ON —

* realtime dying (v1.23.17 TURN post-mortem),
* the owner app's periodic crashes (v1.23.18 CrashGuard; the root cause
  was never reproduced off the phone),
* device-admin powers not executing on the kid phone (v1.23.22/23
  honest-feedback work),

— started AFTER v1.23.16, exactly as the v1.22.7 warning predicted ("a
mis-stripped path there is a RUNTIME failure on a phone we cannot debug
remotely. Reliability beats 13 MB"). A shrink-only R8 with
`-dontobfuscate`, the optimizer off and our whole package blanket-kept
was the most conservative minified build possible — and it still cannot
be proven safe from a CI log; only real phones can prove it, and the
owner's phones are the only test fleet that matters. ~11 MB of dead
library code is not worth one phone that will not wake.

**What does NOT change:** zero Kotlin source, zero manifest, zero
dependency, zero rules changes — every feature shipped by
v1.23.16..v1.23.23 rides along byte-identical (TURN self-healing,
CrashGuard + App Health, Security Powers + wrong-PIN watch + remote
wipe + SET NEW UNLOCK PIN, Power & Keep-Alive wake/Wi-Fi locks + data
saver + OEM battery pages, the Power Console, Unlock Replay, honest
power feedback with the admin-health card). The keep-rule set in
`proguard-rules.pro` stays in the tree as the documented contract should
minify ever be re-proven on real phones — but only the owner can order
that flip again.

**Install:** same signing key, plain update-over — no uninstall needed
(version 140 over 139). After updating BOTH phones, the owner should
re-test the wake path (post a signal and watch the kid phone); if it
still does not wake, the remaining suspect is on-phone power management
(Settings → Power & Keep-Alive → the OEM battery pages: Protected Apps
/ autostart / battery optimization on the Huawei kid phone), which
v1.23.20 already surfaces as one-tap buttons.

Compatibility: identical install over v1.23.23 (same pinned signing
key); no wire/rules/manifest changes. `scripts/verify_v1_23_24.py` —
version pins, the minify-off restore, rules intact, and every
v1.23.16..23 feature marker still present, ALL PASS.

## v1.23.23 — HONEST POWER FEEDBACK: green now means the other phone confirmed


Owner request (2026-11-07): "Device admin permission er shob feature kaj
korse na kno dekho...command payhale amake shobuj feedback day kintu kaj
hoy na...kid phone e" — every device-admin power showed green feedback
while nothing happened on the kid phone. Root cause found in the code:
the Power Console toggles (and the camera block) printed their success
text the moment the doc field was written OR the signal was QUEUED —
they never waited for the kid phone's answer. The kid marks a refused
power signal FAILED with an honest reason (`device_admin_missing`,
`write_settings_missing`, `auto_time_refused`, `*_refused`…), but
nothing on the owner side ever read it. A phone whose Device admin was
turned off (holder deactivated it, or an OEM update reset it) therefore
kept showing green while doing nothing. versionCode 139.

* **Ack-follow for every power command** — sendPower and the camera
  block now follow their signal to its terminal state: **green only on
  that phone's own delivered ack**, red with the machine reason
  TRANSLATED into the exact fix (`PowerViewModel.powerReasonText`:
  "Device admin is OFF on that phone… turn it back on: that phone → this
  app → setup → Device admin → Activate"), and a new **AMBER** state
  (`isWarning`) for an unreachable phone — not red, because the doc
  field is the source of truth and that phone's ~15-min presence tick
  applies it the moment it reconnects. LOCK / SET PIN / WIPE kept their
  existing ack-follow; their refusal reasons are now translated too.
* **Admin health card** — a persistent banner on the Power hub and on
  every admin feature screen, built from the kid-reported
  `perm.deviceAdmin` heartbeat flag: when it is explicitly false the card
  says "DEVICE ADMIN IS OFF on that phone — every power here shows green
  but does NOTHING until it is turned back on", with the one-tap physical
  fix (activation cannot be remote; Android requires the tap on that
  phone). Present-false only — an absent key (old build) shows nothing,
  the `permHealthLabel` discipline.
* **Kid-reported `powerErr`** — `AdminPowers.ensure` (the ~15-min
  re-assert) now PUBLISHES its first refusal into the device doc
  (`powerErr` / `powerErrAt` via the new `mergePowerErr` — the
  `mergeUnlockState` shape, change-throttled to one write per reason
  change), and the health card shows it: a ROM-level refusal (e.g. EMUI
  reserving force-network-time for device owners) is now visible from a
  distance without sending anything. A clean re-assert clears it.

ZERO wire change, ZERO manifest change, ZERO rules change (the kid
already owns its device-doc merge shape), zero Worker change, disguise
untouched. The diagnosis path for the owner stays the same as every
release: the device picker's perm-health line has said "Needs on that
phone: Device admin" since v1.8.0 — this release makes the Power Console
itself say it too, loudly, before a command is ever sent.

## v1.23.22 — UNLOCK REPLAY: record the blind unlock once, replay it with one press


Owner request (2026-11-07): "Ami dekhlam screen control diye lock screen e
chap diye unlock kora jay kintu kalo hoye thake screen tai bojha jay
na...tai vablam screen er kothay kivabe touch holo sheita record niye oi
same ta diye unlock kora jay jodi" — the owner proved by hand what the
platform allows: the CONTROL session's injected taps DO land on the other
phone's LOCK screen (the accessibility gesture channel is trusted there)
even though the feed shows black, because the keyguard can never be
captured. So the unlock trail itself can be captured and replayed.
versionCode 138.

* **● REC UNLOCK (Control tab, while live)** — every command that actually
  LANDS on the other phone (tap / swipe / DRAW path stroke / nav key) is
  captured with its normalized coordinates AND its pacing (the recorded
  pause before each step). Stop recording → name it → SAVE. Honest gating:
  only acknowledged-sent commands are recorded, the step count shows live,
  and the black→visible feed flip is the built-in success oracle while
  recording (still black = it did not unlock, discard and retry).
* **GUIDE (Control tab, while live)** — a faint, explicitly approximate
  1-9 + 0 PIN-pad grid over the black keyguard feed, so blind PIN taps
  have something to aim at. Marked as estimates; verified once while
  recording.
* **Unlock Replay (its OWN dedicated screen**, entered from the Control
  tab — the "alada screen e alada feature" rule): lists the saved
  recordings (name, date, step count, delete). REPLAY wakes the other
  phone, connects a CONTROL session through the same cold-wake retry
  ladder, waits for LIVE, then re-sends the recorded trail step by step —
  each step paced by its recorded pause and gated on the kid's per-command
  ack (a new gesture cancels the in-flight one, so waiting matters) —
  then keeps the session live so the owner watches the verdict: the feed
  turning from black to the home screen = unlocked.
* **Storage** — recordings live ONLY in the owner phone's private
  `filesDir/unlock_gestures/` (atomic writes, newest-20 prune); nothing
  is uploaded, ever.
* **Safety notes surfaced in the UI** — a replay sends EXACTLY the
  recorded trail: if the phone's PIN/pattern changed, it fails (and wrong
  attempts count); if the failed-PIN WIPE power is armed, a stale replay
  can trip it; replays are meant for a locked phone.

ZERO wire change (replay = the existing v1.22.0 `ctl:` commands, same
ControlProtocol builders), ZERO kid-side change, ZERO manifest change,
ZERO rules change, ZERO Worker change, disguise untouched, every prior
realtime/security/power behavior untouched (regression-checked by the
verify script). `scripts/verify_v1_23_22.py` — ALL PASS.

## v1.23.21 — POWER CONSOLE: every device-admin power, each on its own screen


Owner request (2026-11-06): "Ei permission e joto gulor option ase...shob
gula mane ei device admin ba jei permission name i hok shei permission er
fole joto gulo power feature ase ami shob chai..akdom joto gulo
shob.akdom alada screen e alada feature hishebe" — every power feature
the special permissions enable, each one as a completely separate feature
on its own screen. versionCode 137.

**A new bottom-bar POWER tab** (owner/full build only, between Control
and Settings) whose hub lists EVERY power with its live state; each entry
opens the feature's own dedicated screen — description, live state, the
control itself, honest refusal texts. Two groups:

* **This Phone — Keep-Alive** (the v1.23.20 grants re-homed, one screen
  each): Battery Optimization, Exact Alarms, Background Data, the OEM
  auto-start / protected-apps page.
* **Other Phone — Device Admin Powers** — the complete surface:
  * the four v1.23.19 powers re-homed one screen each — Lock Screen
    Now, Set New Unlock PIN, Camera Block, Factory Reset (which now also
    offers the **SD-card / shared-storage erase** via
    `WIPE_EXTERNAL_STORAGE`);
  * **Wrong-PIN Auto-Wipe** (`setMaximumFailedPasswordsForWipe`) —
    typed-confirmation danger picker, `<limit-password/>` added to the
    policy XML;
  * **PIN History** (`setPasswordHistoryLength` — the last N PINs
    cannot be reused when the unlock next changes);
  * **Screen Lock Timeout** cap (`setMaximumTimeToLock`);
  * **Screen Capture Block** (`setScreenCaptureDisabled`) — with the
    honest warning that while ON it also blacks the owner's own
    Snapshot / Live Screen / Screen Control of that phone;
  * **six keyguard powers** (`setKeyguardDisabledFeatures`): Fingerprint
    Unlock, Face/Iris Unlock (API 28+ bits), Smart Lock (trust agents),
    Lock-Screen Notifications, Lock-Screen Camera, Lock-Screen
    Shortcuts+Widgets;
  * **Force Network Time** (`setAutoTimeRequired` — ROMs that reserve it
    for device owners answer honestly);
  * **Minimum PIN Length** (`setPasswordQuality` +
    `setPasswordMinimumLength`, applies to the next PIN set);
  * **two WRITE_SETTINGS screen powers**: remote **Screen Timeout**
    (`SCREEN_OFF_TIMEOUT`, presets to 24 h, with the original value
    backed up privately so "System default" restores what the user had)
    and **Stay Awake While Charging** (`STAY_ON_WHILE_PLUGGED_IN`) — the
    WRITE_SETTINGS appop is declared and granted via a NEW optional kid
    chain step (`write_settings`); without it the phone answers
    `write_settings_missing`.

**Wire (the camBlockedOn self-heal shape, scaled to fourteen keys):** ONE
new `admin_power` signal whose message carries a single `key=value`, ONE
compact `powerCfg` string on the kid's device doc (`"mf=3;ph=3;…"`).
The owner merge-writes the full cfg FIRST, then fires the one-key signal
(instant effect); the kid's every presence tick (~15 min) RE-ASSERTS the
whole state — a missed signal, a re-enabled admin, a ROM hiccup, a
reboot, or a holder reverting a power in the phone's own Settings all
heal within one cycle. The codec is a pure object, unit-tested
(`AdminPowerCfgTest`: round-trips, unknown keys, bad values, duplicate
keys, foreign separators, the `st=-1` sentinel); every DPM call is
runCatching-wrapped and surfaces an honest reason on the owner's screen.

`scripts/verify_v1_23_21.py` — 100 structural checks, ALL PASS. Kid
flavor shows nothing new (its Setup chain gains only the optional
write-settings step); disguise and every prior feature untouched (the
Sender's Security Powers card and the Settings Power & Keep-Alive card
both stay).

## v1.23.20 — POWER & KEEP-ALIVE: every power option, both phones awake through realtime


Owner request (2026-11-06): "Power ar kono baranor option nai? Thakle ami
shob option chai joto option ase" — every power/keep-alive option the
platform offers — plus "realtime er shob kisu akbare verify koro phone ke
jeno jagate pare shegulou dekho shob kisu dekhe kaj koro": the full
realtime chain re-verified start-to-end with special attention to the
things that keep a phone awake. versionCode 136.

**The realtime wake chain, re-verified end to end (all layers already
sound after v1.23.13–19):** FCM HIGH-priority push wakes the kid app →
SignalHandler dispatch (stale-wake doc check, cold-wake retry ladder,
trampoline for foreground-needing kinds) → RealtimeService enters a typed
foreground service (mic / camera / dataSync per kind) and holds a
PARTIAL_WAKE_LOCK for 11 min ≥ the 10-min session cap → engine + capture
→ 4-min warm hold after every session. Owner side: re-attach loop on
listener loss, batched candidate flush, connect deadline (35 s), mid-stream
link-loss watchdog (45 s), no-frames / data-channel / screen-frames
watchdogs, session autopsy. Snapshot during a session: the
ScreenshotHoldService escort + the shared takeScreenshot rate gate
(v1.23.14/15). What the re-read DID find — six real power gaps, all
closed in this release:

1. **OWNER-SIDE SESSION POWER (the big one).** RealtimeClient — the
   owner's half of every realtime session — held NO wake lock. The kid
   phone stayed awake, but an owner who pressed the power button
   mid-session (live audio with the phone in the pocket, the classic
   nighttime listen) handed the process to the ROM's freezer: the stream
   went silent while the kid side kept sending. The owner's client now
   holds `PARTIAL_WAKE_LOCK` + a `WifiLock` for the whole session
   (`RT_WAKE_LOCK_MS` = session cap + 1 min, released on every terminal
   path in `teardown()` — stop, fail, every watchdog).
2. **Wi-Fi lock on the kid side.** With the screen off, ROMs drop the
   Wi-Fi radio into power-save mode (long DTIM beacons) and a live stream
   turns into choppy bursts. RealtimeService now takes a `WifiLock`
   (LOW_LATENCY on Android 10+, HIGH_PERF below) beside its existing wake
   lock — same lifetime, released together.
3. **Heartbeat tick stays awake.** The exact-alarm broadcast window grants
   ~10 s of process priority by contract, but the presence tick may
   legally run to its 55 s ceiling — on a dozing phone the CPU could
   suspend mid-tick. The alarm receiver now holds a PARTIAL wake lock for
   the tick (65 s, auto-expiring leak guard) and releases it in its
   `finally`.
4. **Exact-alarm repair path.** `canScheduleExactAlarms()` has been
   REPORTED to the owner's phone since v1.8.0, but no UI anywhere could
   open the "Alarms & reminders" special-access page a revoked grant
   needs. `openExactAlarmSettings()` now exists — a row in the new
   Settings card (owner) and an optional kid chain step (self-skips
   below Android 12, where the grant cannot be revoked).
5. **Data Saver, handled at last.** A ROM's Data Saver ON with this app
   not whitelisted blocks the Firestore signal listener and media uploads
   on metered networks — it reads on the owner's phone as "the phone went
   offline" with both sides online. `isDataSaverExempt()` +
   `openDataSaverSettings()` (the per-app Background-data page, with an
   app-details fallback), surfaced in both UIs, reported in the device
   doc's perm map (`dataSaver`), and flagged in the owner's picker
   ("Data saver on"; absent key on old builds = not applicable).
6. **OEM background settings for the OWNER.** The manufacturer intent
   walk (Honor autostart + protected apps, Huawei — now including the
   EMUI Protected Apps component — vivo background power, iQOO, Xiaomi,
   Oppo, Samsung, Asus, with the battery-optimization list fallback)
   lived only in the kid chain's EMUI step. The owner's vivo phone now
   gets the same one-tap button, labeled per manufacturer
   (`oemBackgroundLabel()`).

**Where it all shows up:** Settings → **Power & Keep-Alive** (new card):
Battery Optimization, Exact Alarms (Android 12+), Background Data
(Data Saver off), and the OEM background/auto-start button — each with a
live status and the exact Settings page that repairs it. The kid phone's
Setup chain gains the two optional steps (exact alarms, data saver) that
never block completion. The device picker on the owner's phone flags a
kid phone whose Data Saver restriction came back.

NO wire change, NO rules change (the kid's own-doc merge write already
covers the new perm key), NO manifest change (the existing WAKE_LOCK
permission covers WifiLock), NO Worker change, disguise untouched, every
prior realtime behavior untouched (link-loss watchdog, escort, capture
gate, TURN self-healing, CrashGuard, Security Powers — all regression-
checked by the release script).

## v1.23.19 — SECURITY POWERS: Find Hub parity (remote wipe, new unlock PIN) + camera block + wrong-PIN watch


Owner request (2026-11-06): "Eigula shoho aro kisu jog kora jabe?" — next
to a screenshot of Google Find Hub's device-admin activation screen (erase
all data / change screen-unlock password / lock the screen / disable some
keyguard features), asking whether the app can have those powers too — and
more. Same message: no further slimming ("soto korte giya bug ashe — tai
soto korar dorkar nai": v1.23.16's safe 33.99 → 22.9 MB stands; the rest
is WebRTC natives both-ABI install universality, untouchable), and a full
start-to-end verification of every feature with realtime first.
versionCode 135.

**The admin upgrade.** Until v1.23.18 the admin XML declared only
`<force-lock/>` (uninstall barrier + remote lock). It now declares Find
Hub's full set — `wipe-data`, `reset-password`, `force-lock`,
`disable-keyguard-features` — plus two powers Find Hub does NOT offer:
`disable-camera` and `watch-login`. Android parses the live XML, so an
already-enabled admin gains the new powers at the app update — no
re-activation needed on the kid phone. New commands, all riding the exact
signal → push → handler → status-observer machinery the lock uses:

1. **REMOTE WIPE (`wipe_now`)** — `dpm.wipeData(0)` factory-resets the kid
   phone. The kid acks "delivered" FIRST (bounded 4 s) because the reset
   kills the process (the normal tail ack could never run; a refusal
   supersedes the ack with an honest failure). The owner UI demands the
   typed word RESET before the button arms, and spells out every
   consequence (no undo, app erased, no further reports).
2. **NEW UNLOCK PIN (`set_password`)** — `dpm.resetPassword` replaces the
   kid phone's screen-unlock PIN/password (4-16 letters/digits, validated
   on both ends). The moment it is applied the kid WIPES the PIN from the
   cloud doc (`clearSignalMessageField` — the consumed-payload
   discipline). Honest refusal reasons (`password_rejected` → the owner
   retries with a different PIN).
3. **CAMERA BLOCK (`camera_block`)** — `dpm.setCameraDisabled` blocks the
   kid phone's cameras system-wide. The callRecOn pattern in full: device
   doc field `camBlockedOn` is the source of truth, the signal is the fast
   path, and the kid's every-wake `ensureCameraBlock` syncs + RE-ASSERTS
   the block (a missed signal, a re-enabled admin or a ROM hiccup
   self-heals within ~15 min).
4. **PARENT OVERRIDE** — blocking the holder's camera must never cost the
   owner their own view: every owner-ordered capture path (photo peek,
   live video, all three realtime camera kinds) acquires
   `SecurityAdmin.acquireCameraUnblock` for the capture's duration and
   restores the block right after. It is a ZERO-COST no-op (returns null
   before any DPM call) while no block is active — the default capture
   paths behave byte-identically to v1.23.18. A block arriving MID-capture
   still wins instantly (the OS kills the camera stream) — correct
   parental semantics.
5. **WRONG-PIN WATCH (`watch-login`)** — the admin receiver reports every
   failed unlock (`onPasswordFailed`) and the eventual success into the
   device doc (`unlockFails` / `lastUnlockFailAt` / `lastUnlockStreak`),
   throttled to one tiny write per 20 s while someone is guessing; a
   clean unlock writes nothing. The owner's new Security Powers card
   (MONITOR tab) shows the live streak ("Wrong-PIN tries: N — still
   locked") on the 60 s device refresh.

**Verification.** All prior release scripts re-run at this tree:
v1.23.18's 46 checks pass everything except its own version pins + git
file set; v1.23.15 / v1.23.16 / v1.23.17 likewise (only their version
pins + per-release file-set / zero-Kotlin-change assertions — by design).
That re-proves at HEAD: the v1.23.13 link-loss watchdog, the v1.23.14
screenshot escort, the v1.23.15 capture-collision gate + upload budgets,
the v1.23.16 shrink-only R8 config, the v1.23.17 TURN self-healing, and
the v1.23.18 CrashGuard surface. The realtime engine diff is surgical —
import + guard field + three no-op-unless-blocked gate acquisitions + the
stop() restore; every watchdog, capture ladder and session path
byte-identical when no block is active. `scripts/verify_v1_23_19.py` —
55+ checks ALL PASS.

Untouched: wire format (three NEW enum values only — an old kid app
ignores them via SignalType.fromWire's null), Firestore rules (kid may
merge-write its own doc's new fields and clear its own signal's message
field under the existing update branches — verified against the deployed
rules, zero changes needed), Worker, manifest permissions, disguise,
heartbeat cadence, every v1.23.13-18 behavior.

## v1.23.18 — CRASH DIAGNOSIS & SURVIVABILITY: the owner app's "ektu por por" crashes made visible (and the background class eliminated)


Owner request (2026-11-06): "Akhon amar wner app khali ektu por por crash
kortese" — the OWNER app started crashing every little while. versionCode
134.

**The forensics first.** Every owner-side path that runs without the user
touching anything was re-read end to end — the SignalApp startup chain and
presence tick, the 15-minute heartbeat alarm receiver + WorkManager backup,
FcmService push handling, the SignalsListener Firestore fallback, the
SenderViewModel's 60-second device refresh and every watch ladder — every
one of them is already runCatching / timeout guarded; none of them can
throw an uncaught Kotlin exception by inspection. Then the packaging theory
was closed with fresh evidence: **a descriptor-level dex diff of the
shipped v1.23.15-full vs v1.23.17-full APKs** (`scripts/dex_diff_full.py`
— the v1.23.16 audit had only diffed the KID flavor, and the OWNER phone
runs the FULL flavor): removed-in-FULL-but-KEPT-in-KID = **0 classes**,
`com/signal/receiver` fully intact (the only deltas are javac's
`$$ExternalSyntheticLambda` classes re-emitted as R8 outlines — the known
benign rewrite), org/webrtc, the three WorkManager workers, every
`$$serializer` and the play-core integrity surface all intact. The shrink
did not remove a single class the owner build needs. Conclusion: the
crash's stack exists only on the phone — so this release makes the phone
carry it to us, and removes the one crash class that can be removed
blindly.

**1. SEE IT — CrashGuard (`util/CrashGuard.kt`, new).** The default
uncaught-exception handler is now ours, chained IN FRONT of the previous
one (Crashlytics keeps working exactly as before — our handler writes,
then delegates). Every uncaught exception on any thread is serialized to
`filesDir/last_crash.txt` (atomic tmp+rename) before the process dies:
timestamp, app version + flavor + build, Android SDK + device, process
uptime, thread name, exception class/message, the full stack capped at 120
frames, and a 48-entry breadcrumb ring of what the app was doing (app
start, presence ticks, FCM arrivals with their signal type, heartbeat
alarm fires, realtime CONNECTED / failed). At the next process start the
report is archived: `crash_history.log` keeps the last 20 one-line headers
("when | survived? | what") and the full text is preserved for the viewer.

**2. SURVIVE IT — the background-scope shield.** `CrashGuard.handler` (a
`CoroutineExceptionHandler`) is now installed on every long-lived
background scope in the app: `SignalApp.appScope`, `SignalsListener`,
`FcmService`, the heartbeat alarm receiver, `RealtimeClient`, and every
`RealtimeService` session engine scope. An uncaught exception in any of
them — the textbook "the app died while I wasn't even touching it, every
little while" class, since these are exactly the things that run
periodically — is now CAUGHT: logged, recorded into the same report file
marked `survived: true`, and the scope keeps running. The UI thread is
deliberately NOT faked-alive (Android kills the process after a main-thread
uncaught exception no matter what a handler returns) — those crashes are
covered by the report instead. A flapping background failure records its
first occurrence per process (the logcat keeps every repeat).

**3. Settings → App Health (new card).** Shows "No app issues recorded."
or the last report's summary + time (red for a crash, neutral for
"Recovered automatically"), the total event count, with **Details**
(scrollable full report, Copy button) and **Share** (any messenger — the
one-tap way the crash text travels off the phone). Works on both flavors;
the report is strictly local (no network upload, no rules change, no new
endpoint).

Untouched: the wire format, Firestore rules, permissions, the manifest,
the Worker, the disguise identities, every v1.23.13–17 realtime behavior
(link-loss watchdog, escort, capture gate, TURN self-healing).
`scripts/verify_v1_23_18.py` — 46 checks ALL PASS (v1.23.17's script still
passes everything except its own version pins + git file set).

## v1.23.17 — REALTIME POST-MORTEM: dead TURN credentials fixed (Worker + app self-healing)


Owner request (2026-11-06): "Realtime thik vabe kaj korse na kno? Realtime
chalu theke shuru kore api app er shob kisu dekho push shoho shob dekho
thik ase naki" — a full audit of the realtime chain from session start
through push, both backends, Firestore signaling, TURN and WebRTC.
versionCode 133.

**First, the v1.23.16 shrink was proven innocent**: a dex class-set diff of
the shipped v1.23.15 vs v1.23.16 kid APKs (all 4 dex string pools parsed
per version) shows the 25,795 removed descriptors are exactly
material-icons-extended (11,365), unreachable library code (Play Services /
Guava / gRPC / protobuf / Firestore-internal / CameraX-video dead paths),
and javac synthetic-lambda rewrites (D8 vs R8 desugaring — equivalent code,
different synthetic names). `com/signal/receiver` intact, `org/webrtc`
intact, `play.core.integrity` intact (76 → 77, one lambda outline), gRPC /
protobuf / FCM / Crashlytics / WorkManager internals intact. Both backends
probed live (401/403 auth walls answering correctly); `ENFORCE_APP_CHECK`
is OFF (observation mode), so App Check cannot block anything; the
rt_sessions rules and every realtime/kid/owner code path re-read clean.

**The real bug — the Worker's TURN credential cache lied about expiry.**
`handleTurn` stamped `expiresAt: now + 12h` on every SERVE, but the
credential was MINTED when the cache entry was created. A long-lived
isolate's cache therefore handed out credentials that were already dead
(or hours from death) with a fresh-looking expiry. Honest clients honored
the lie and cached them for up to 10 MORE hours (app TTL 10 h, capped by
the bogus expiresAt) — every TURN allocation then 401'd: **relay=0 on both
sides, the relay-only retry also dead, and realtime completely down on
carrier-NAT networks until the app was restarted** — the exact "realtime
worked yesterday, fails today" pattern. Intermittent by nature: it depends
on how old the isolate's cache entry was when your phones last fetched.

**Fix, Worker side (auto-deployed by deploy-backends.yml on this push):**
the served `expiresAt` is now the credential's REAL death (`mint + 12h`),
and the cache itself dies 10 h after the MINT — never after the latest
serve — so every served credential keeps >= 2 h of true life and the next
request after that re-mints.

**Fix, app side (self-healing, both flavors):**
`TurnCredentials.invalidate()` drops the memory + disk credential caches,
and it is called wherever the dead-credential signature appears — a
relay-capable session that still produced ZERO relay candidates on this
phone: RealtimeService's attempt-1-dead branch and relay-only-attempt-2
branch (kid side), RealtimeClient's failure report (owner side). The
current session is never disturbed (it already failed); the NEXT session
fetches fresh credentials. A false positive (TURN merely network-blocked)
costs one ~1 s re-fetch. No wire change, no rules change, no permission
change. After installing v1.23.17, one failed session is all it takes to
flush a dead credential — no more app restarts to fix realtime.

Untouched: everything else in the audit came back clean — the capture
ladder, escort, watchdogs, relay-retry logic, candidate batching, push
backends, pairing, rules. `scripts/verify_v1_23_17.py` — 30 checks ALL
PASS (v1.23.16's script still passes everything except its own version
pins + git file set).

## v1.23.16 — APK SLIM-DOWN (shrink-only R8): every feature untouched, the download much smaller


Owner request (2026-11-06): "app er shob feature akdom okhunno rekhe app
kete soto kora jabe? tobe kono feature e shamanno poriman shomosha houya
jabe na" — make the APK smaller with every feature intact. Measured first,
on a fresh download of the shipped v1.23.15 artifact: **33.99 MB total, of
which DEX is 16.58 MB compressed (56.42 MB raw — 47,095 class
descriptors)**; WebRTC native libs 15.70 MB (both arm ABIs — the v1.7.1
install-universality contract, untouchable); res/ + resources.arsc just
1.45 MB. The fat was CODE NOBODY EXECUTES: **material-icons-extended ships
~11,500 icon classes** of which the UI references a few hundred, plus
unused Play Services / Guava / gRPC / protobuf / Firestore-internal /
CameraX-video code — minify has been OFF since v1.22.7 (then an owner
reliability call: "reliability beats 13 MB"). versionCode 132.

**The fix — R8 SHRINK-ONLY, the most conservative minified build possible:**

- `-dontobfuscate` (proguard-rules.pro) — R8 removes unreachable code but
  renames NOTHING. Crashlytics stacks stay readable (the mapping upload
  stays a no-op — CI stays network-free), and every name-based reflection
  in the tree (WorkManager worker class-name strings, kotlinx.serialization
  serializer lookups) keeps matching its strings even if a keep rule were
  ever incomplete.
`-dontoptimize` + `-dontobfuscate` (proguard-rules.pro) — the
  optimizer is OFF: code bodies are never inlined or rewritten. R8
  only REMOVES code no kept entry point can reach. (AGP 9.4 rejects
  the old non-optimizing `proguard-android.txt` default outright, so
  the optimize default is used with `-dontoptimize` pinned — the
  officially suggested workaround.)

Untouched: every Kotlin source file, the manifest, every dependency, every
resource — the feature code is byte-for-byte v1.23.15's; only the release
packaging drops dead library code. The unit tests still run on unminified
debug variants; CI's aapt2 badging + apksigner v2 verification cover the
minified artifacts; `scripts/verify_v1_23_16.py` — 29 checks ALL PASS
(v1.23.15's script still passes everything except its own version pins) —
and `scripts/check_apk_v1_23_16.py` proves in the SHIPPED APKs that every
critical class survived the shrinker (realtime engine + client + signaling,
screenshot + escort, alarm, camera, audio, location, all three workers,
serializers, WebRTC JNI surface, osmdroid, Crashlytics, Play Integrity)
and that the icon mountain actually shrank. MEASURED ON THE SHIPPED
ARTIFACTS: **33.99 -> 22.91 MB (full) / 22.95 MB (kid) — minus 11.1 MB
(-32.6%)**; DEX 16.58 -> 5.49/5.50 MB compressed; icons-extended classes
11,503 -> 85 (full) / 77 (kid); total dex descriptors 47,095 -> 19,513 /
19,545; our package 1,818 -> 1,841 / 1,881 (fully intact — the blanket
keep did its job). `scripts/check_apk_v1_23_16.py` — ALL PASS on both
flavors (class survival + shrink counts + size thresholds + v2 signing
block + manifest version). First install of this release: exercise the
R8-sensitive paths once on each phone (realtime audio/screen/control,
alarm, snapshot photo, screenshot, location, call recording) — the
dex-level proof covers class survival; the real phone proves the rest.

## v1.23.15 — CAPTURE-COLLISION HARDENING: the full line-by-line realtime+snapshot re-audit


Owner request (2026-11-06): "রিয়াল টাইম এর সব ফিচার এরপর স্ন্যাপশট সহ
সবকিছু নিয়ে গবেষনা করো লাইন বাই লাইন প্রতিটা ফাইল।দেখ কি কি করলে আারো
শক্তিশালী করা যাবে আরো স্মুথ করা যাবে" — a from-scratch line-by-line
re-read of the ENTIRE realtime + snapshot subsystem (RealtimeEngine
1917 lines, RealtimeService 1659, RealtimeClient 2093, RealtimeSignaling,
ScreenshotService, ScreenshotHoldService, the SignalHandler dispatch, the
owner's SenderViewModel realtime/screenshot cards, LiveStreamService's
screen pump, ScreenControlViewModel, Constants, manifest + accessibility
configs). The verdict: everything v1.23.12/13/14 shipped is sound; THREE
new verified weaknesses found, all closed here. versionCode 131.

**Finding A — Snapshot DURING a realtime screen session fights the frame
pump for Android's single screenshot-rate budget.** The app has three
capture callers into `AccessibilityService.takeScreenshot`: the one-shot
screenshot command, the Firestore live-screen pump (~1.5 s cadence), and
the realtime screen/control pump (~550 ms cadence). Android rate-limits
that API — a call landing inside the interval window since the previous
one fails outright with `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`
(code 3; ~333 ms on AOSP). All three callers already run on the
accessibility main thread, so calls never overlapped — but nothing
SPACED them. A one-shot Snapshot tapped while a realtime screen/control
session was streaming landed between the pump's frames: attempt 0 hit
the rate limit, the 800 ms retry landed near the NEXT pump frame, the
1600 ms retry likewise — the whole 3-attempt ladder burned against the
same budget and the owner read `screenshot_failed_code_3` (the in-session
twin of v1.23.14's post-session window). **Fix — `rateSafeTakeScreenshot`
(ScreenshotService): a shared gate stamps every `takeScreenshot`
invocation and delays any call that would land within
`MIN_SHOT_SPACING_MS = 400 ms` of the previous one.** The 550 ms pump
never notices (its cadence already exceeds the spacing); a one-shot
arriving mid-stream waits out the rest of the window — sub-second, well
inside the owner's 45 s ceiling — and then succeeds on its FIRST
attempt. Main-thread only by construction.

**Finding B — the v1.22.1 control-feedback kick was a timing no-op.** The
comment promised "the owner sees the RESULT of their tap on the very next
frame instead of up to a full 550 ms cadence later" — but the code
delayed the kicked capture back out to the FULL cadence
(`if (sincePrev < INTERVAL) delay(INTERVAL - sincePrev)`), i.e. the
exact moment the plain cadence wait would have fired. Provably identical
frame timing with and without the kick. **Fix — a kicked frame now waits
only the rate-safe floor** (`Constants.RT_SCREEN_KICK_MIN_GAP_MS` =
400 ms, matching the new capture gate): a kick arriving early in the wait
advances the next frame by up to ~150 ms, and the floor keeps the gap
clear of the interval limit, so the early frame never costs the pump a
code-3 failure. The plain (unkicked) rhythm is untouched at 550 ms.

**Finding C — the screenshot upload budget could outlast the owner's
wait ceiling.** The kid's ladder allowed 2 × 30 s upload attempts (60 s)
while the owner's `SCREENSHOT_WAIT_TIMEOUT_MS` gate closes at 45 s: a
first attempt that stalled the full 30 s pushed the second past the
moment the owner's listener retired — a capture that ultimately SUCCEEDED
arrived to a closed gate, the picture was never shown, and its cloud copy
stayed behind (wiped only by the NEXT screenshot tap). **Fix — the budget
is split 25 s + 10 s (35 s total), so every honest outcome — success OR
the `screenshot_upload_timeout` verdict — lands inside the owner's
window** with capture-ladder margin to spare; `UPLOAD_WAKE_CAP_MS`
follows (70 s → 45 s).

Untouched: the capture ladder (3 attempts, code 1/3 retries, two-layer
display wake, v1.21.8 lock-back), the v1.23.14 escort
(`ScreenshotHoldService`, 90 s + 4-min taper), frame sizes (720 px /
38 KB), the 550 ms pump cadence, every realtime kind's session logic,
watchdogs, wire format, rules, permissions, manifest, disguise. No new
permission, no new service, no strings change. Both flavors.
`scripts/verify_v1_23_15.py` — 44 checks ALL PASS (v1.23.14's script
still passes everything except its own version pins + the two checks that
assert this release's intentional deltas: the 2 × 30 s upload ladder and
the git file set).

## v1.23.14 — SCREENSHOT ESCORT: snapshots reliable right after realtime


Owner request (2026-11-06): "onek shomoy realtime tarpor Snapshot abar
screenshot kaj kore na... kintu 2 pashei onek valo net. Tahole kivabe i
korle dekho to ektu gobeshona research kore kivabe kaj ta korle reliable
hobe" — a researched root-cause analysis of why one-shot screenshots fail
after realtime sessions even with perfect connectivity on both phones.
versionCode 130.

**The finding — the screenshot was the ONLY capture path with no
foreground service.** Camera photos, audio recordings, location, call
recordings, file browse/download, live streams and realtime sessions all
run under their own dataSync foreground service and then warm-hold the
process for 4 minutes (`LIVE_WARM_HOLD_MS`) — the repo's own documented
EMUI lesson (FileService): *without that hold the ROM freezes the process
~30 s after each command and the next command "sits in the push queue for
minutes."* The one-shot screenshot never got the treatment: the capture
rides the accessibility binding, and the ~430 KB encrypted base64 upload
runs as a bare `appScope` coroutine guarded only by a PARTIAL wake lock
(CPU: yes. Process priority and unrestricted network: no.)

That hole was masked while another service happened to be warm-holding
the process, and it bites exactly in the owner's window: a realtime
session ends → RealtimeService's own 4-minute hold expires (or EMUI
kills/freezes the idle process outright — WebRTC-heavy apps are its
favorite target) → the owner taps Snapshot → FCM wakes a CACHED process →
the capture still works (the accessibility binding delivers it) but the
big Firestore write now runs in a process the OS may freeze or throttle →
it stalls past the 2 × 30 s upload window → the owner reads "check the
receiver phone's internet connection" while both sides have perfect
network. Intermittent by nature — it depends on whether EMUI already
killed the process (cold-start FCM window then makes it work) or left it
cached (throttled → fail). Photo/audio commands sent in the same window
never showed the problem because their services re-foreground the process
first.

**The fix — `ScreenshotHoldService` (new, ~180 lines):**

1. `ScreenshotService.captureNow` — the moment a screenshot command is
   accepted (before the capture ladder even starts) — calls
   `ScreenshotHoldService.escort()`: a tiny dataSync foreground service
   (the exact ForegroundGate pattern FileService uses; no runtime
   permission; NOTIF_ID 2009; neutral camera_service notification
   strings; no manifest label so the kid build inherits "Google Play
   service") lifts the process for the whole capture + compress + upload.
2. The hold tapers: 90 s escort window (covers the 3-attempt capture
   ladder with wake settles, compress, and the 2 × 30 s upload attempts)
   then continues into the shared 4-minute `LIVE_WARM_HOLD_MS` grace —
   so the owner's SECOND tap, and the snapshot sent after a realtime
   session's own hold expired, land on a warm process. Same shape as
   every other service's end-of-action hold.
3. **A refused escort NEVER fails a screenshot**: `escort()` is
   best-effort (runCatching around startForegroundService — Android 12+
   cached-start restrictions, ROM quirks) and the capture proceeds
   exactly as it did before this release. The only change in the failure
   case is more honesty arriving, never less.

Untouched: the capture ladder itself (3 attempts, code 1/3 retries, the
two-layer display wake, lock-back), the live/realtime frame paths (they
already run under their own FGS), upload sizes/timeouts, permissions,
strings, wire format, rules, Worker, disguise identities. Both flavors
get the escort. `scripts/verify_v1_23_14.py` — 18 checks ALL PASS
(v1.23.13's script still passes everything except its version pin).

## v1.23.13 — REALTIME RE-AUDIT: MID-STREAM LINK-LOSS WATCHDOG


Owner request (2026-11-06): "Koro.. Ar realtime er shob kisu thik ase naki
dekhio" — a from-scratch re-read of the whole realtime subsystem after
v1.23.12 (Engine, Service, Client, Signaling, the owner's live-chunk
consumer, RtAudioRoute, TurnCredentials, ControlProtocol,
LiveStreamService, ScreenControlViewModel — plus the v1.23.12 diffs).
Verdict: everything v1.23.12 shipped is sound. ONE real gap found, closed
here. versionCode 129.

**The gap — the owner's realtime card could lie "live" forever.** Every
owner-side watchdog is a START-of-stream check: the no-frames and
screen-frames watchdogs retire at the FIRST frame, the 35 s connect
deadline is cancelled the moment the pc reaches CONNECTED, and the net
monitor only REPORTS quality. A `FAILED` pc event arriving AFTER a real
connect fell through the `!gotRtt` relay-retry branch with no other
branch — a silent no-op. So when the kid phone died mid-stream (EMUI
battery-manager kill — the everyday case on the Huawei kid phone, app
swiped away, plane mode) it could never write the terminal session
status, no relay-retry offer was coming, and the owner's card sat on
"Direct connection live" over a dead link — silent audio / a frozen
frame — until the user tapped STOP. The kid's 10-minute cap bound the
KID side only; the owner had NO bound at all. (The LIVE path never had
this hole — its 45 s idle watchdog has covered mid-stream death since
v1.19.10. Realtime was the asymmetry.)

**The fix — `RealtimeClient.armLinkLossDeadline()`:**

1. Every post-connect `DISCONNECTED`/`FAILED` arms a 45 s grace window
   (`Constants.RT_LINK_LOSS_GRACE_MS`): 45 s sits above ICE consent
   expiry (~30 s — how long libwebrtc takes to declare the remote truly
   gone), above a WiFi-hand-off self-heal, and above a full relay-retry
   rebuild (offer + the 35 s connect window), while staying far below
   the kid-side 10-minute cap.
2. The next `CONNECTED` cancels it — a self-heal (continual gathering,
   v1.19.15, can move the link onto a fresh pair after a network switch)
   or the kid's relay retry made it through; the rebuild path
   (`createPcAndAnswer`) cancels it too, so a late retry offer never
   fights a stale timer.
3. If it fires on a still-dead link the session ends HONESTLY: phase
   "failed" with the real cause ("the other phone went silent without
   ending the session — its app was probably closed or killed by the
   phone's battery manager, or it went offline"), the session-doc status
   write rides the same `fail()` path every other owner failure uses,
   and teardown cleans up. The timer body re-checks
   `pc.connectionState() == CONNECTED` before failing — the belt for a
   heal-vs-timer race.
4. The PRE-connect FAILED branch is untouched: the kid's relay-retry
   handshake (drop the dead pc, wait for the fresh offer) works exactly
   as before — the new watchdog only owns the post-connect world.

Also re-verified intact after the change: v1.23.12's H1 live-chunk
channel hop, H2 zombie-mic guards (engine `stopped` + service
`sessionScope.isActive`), #13 `@Volatile` client fields, #14 observer
re-attach loops. All realtime kinds benefit (audio / camera /
cam+audio / screen / screen+audio / control / check). No permission
change, no manifest change, no rules change, no wire change, no Worker
change, no disguise change. `scripts/verify_v1_23_13.py` — 22 checks
ALL PASS.

## v1.23.12 — FULL-PROJECT AUDIT: 15 BUG FIXES


Owner request (2026-11-06): "Tumi full project akbare nikhut vabe dekhe
dekho to ki ki lukano bug ba update korle aro valo hobe" → full-repo audit
(Android app + Worker + CI + configs, every line re-read) surfaced 15 real
bugs; owner: "dhore dhore ekta ekta kore. Shob thik koro" — ALL fixed in
this release. versionCode 128.

**HIGH (3):**

1. **LIVE chunk decode on the Firestore listener thread** (owner phone).
   `handleLiveChunk` ran AES-decrypt + WAV→PCM + UI writes + the delete
   fire inside the snapshot-listener callback — the same bug class the
   FILE path fixed in v1.22.3 (H8: "one slow decrypt stalled EVERY other
   snapshot delivery; ANR territory"); LIVE never got it. Chunks now hop
   a channel to a single IO consumer; `liveSeenDocs` became a concurrent
   set (cross-thread HashSet race = double playback); live-state writes
   are atomic `_ui.update`; a straggler chunk after session end can no
   longer resurrect playback.
2. **Zombie mic after session end** (kid). A `FAILED` ICE event arriving
   between engine `stop()` and the actual `pc.close()` reached the
   service's failed-handler, claimed the relay retry on a DEAD session
   and started an orphan engine with a hot mic nobody owns — the NEXT
   audio session then opened a second AudioRecord beside it and BOTH
   delivered silence. Every `onConnectionChange` state is now
   `stopped`-guarded (CLOSED already was) and the service checks
   `sessionScope.isActive` before claiming the retry.
3. **CI green on a broken signature.** `apksigner verify | head` masked
   the exit code — a failed v2 verification shipped a red APK as green
   (the kid phone silently refuses the update). The step sets `pipefail`
   and asserts the exit code.

**MEDIUM (9):**

4. **ALARM → quick STOP race.** A STOP inside the service-startup window
   (before `_running=true`) was dropped; the siren rang to its 5-min cap.
   `AlarmEngine.stop()` latches a timestamped pending-stop;
   `startAlarm()` consumes a fresh (≤60 s) one before ringing.
5. **Location cap fix-independent + re-tap resets it.** The 60-min cap was
   only checked when a GPS fix arrived (indoors = forever); an owner
   re-tap at minute 59 kept the old budget and died a minute later. A
   handler timer now fires at the cap regardless of fixes, and a re-tap
   resets the session clock.
6. **Call recording: start-failure chain retry.** A source whose
   `prepare()/start()` THREW ended the whole call — the v1.23.11 rescue
   only watched LIVE-but-silent recorders. The start path now walks the
   full VOICE_COMMUNICATION → MIC → VOICE_RECOGNITION → VOICE_CALL chain
   (each at most once), on the {recId}.pN.amr scratch names the promote/
   orphan-sweep machinery already owns.
7. **Camera replacement keeps the drain.** `stopForReplacement()` released
   the foreground service + wake lock while front/back uploads were still
   in flight (screen-off doze-stall — the exact thing the v1.22.14 A1
   drain exists to prevent). It now cancels only the lens ladder and lets
   `pendingOps` own the stop.
8. **Audio onDestroy salvage unbounded → 60 s + queueForRetry** (same
   treatment the main path got in v1.22.3 H5).
9. **Settings refresh bounded** (single-flight + 15 s ceiling — the
   HomeViewModel pattern; offline Settings visits used to stack
   suspended coroutines per ON_RESUME).
10. **HomeViewModel combine re-swept 15 binder calls on EVERY emission**
    (every signal, every settings write). Flags are read once on the first
    emission; `refreshPermissions()` + the ON_RESUME paths own them now —
    and HomeScreen got the same ON_RESUME refresh the Setup screen has.
11. **ForegroundGate contract fixed.** `enter()` returned false even when
    the dataSync fallback SUCCEEDED; callers read it both ways (streaming
    on a maybe-not-foreground service vs failing a saved session). True
    now = foreground under either type; every `!entered` branch fails the
    signal honestly (`foreground_service_refused`).
12. **enc1 last-resort write is LOUD.** The static-key fallback only fires
    on a phone with no server AND no derived key (fresh install before
    /api/key), but its blobs are only obfuscated — every write is now
    counted + logged (rate-limited) and the next key load reports the
    total. Branch stays: failing would silently LOSE the capture.

**SMALL (3):**

13. RealtimeClient channel/factory/module fields `@Volatile` (Main-thread
    `sendControl` vs executor dispose was a native UAF window).
14. Session-observer flows RE-ATTACH on hard listener death (kid loop with
    escalating backoff; owner loop + honest fast-fail before any offer).
    The kid used to go deaf to the owner's stop/failed STATUS.
15. Snooze armed-state PERSISTED across process death (a STOP in the
    death window is no longer dropped; the re-fire can no longer strand
    an unstoppable ring) + the siren's ToneGenerator fallback LOOPS (was
    one 30 s beep) and the erroring MediaPlayer is released immediately.

**Hygiene:** ProGuard firebase/gms blanket keeps deleted (consumer rules
suffice; minify stays off); `.gitignore` tells the truth about the
committed `google-services.json` + `docs/SECURITY.md` documents the
key-restriction guidance. Deferred deliberately: the Compose-BOM /
WorkManager / CameraX library bumps (two-year-old line) — they need their
own soak-tested release, not a bugfix train.

No permission change, no manifest change, no rules change, no wire change,
no disguise change (kid identities verified untouched). Both flavors
benefit. `scripts/verify_v1_23_12.py` — 42 checks ALL PASS.

## v1.23.11 — SILENCE WATCHDOG + IN-CALL RECORDING RESCUE


Owner requests (2026-11-05): (1) "watchdog-ta v1.23.11-e deo" — the kid
phone going quietly dead (Play Protect re-enabled, Vivo/EMUI battery
kill, force-stop, phone off) must ALERT the owner instead of waiting
until they happen to open the app; (2) "ek call rec-e fail korle onno
method e try korbe" — a call recording that fails on one audio source
must try another method, inside the same call.

**1) SILENCE WATCHDOG (Worker-side, zero app code).** The kid app
heartbeats `devices.lastSeen` every ~15 min. The Worker's cron — already
firing every 30 min for the TTL sweep — now also checks it:

- SILENT = `appType 'kid'` + `lastSeen` older than **4 h** — any cause
  (Play Protect, battery killer, force-stop, off, offline).
- The alert is an ordinary `type:'message'` FCM push (the same payload
  shape `/api/send` uses) to every full-flavor device with a token:
  the owner app already renders it — a normal notification ("Kid phone
  silent — <name> silent for 5 h — phone off / app killed / offline.
  Check the phone.") plus a History entry. **No app-side change was
  needed**; the unique `signalId` passes the owner's dedupe ring.
- ONE alert per silence episode: the alert stamps `silentAlertAt` on
  the device doc; while it stays silent a re-alert fires at most every
  **24 h** (a dead phone nags daily until fixed — the "I forgot to
  check" cure). A fresh heartbeat re-arms the next episode
  automatically. The stamp is written only after ≥1 push succeeded, so
  a failed push retries on the next pass.
- Single-field queries only (`lastSeen <`, `appType ==`), same
  auto-index discipline as the TTL sweep — no composite index. A
  device deleted from "Manage devices" has no doc and can never nag.
- Also fixed along the way: `getAccessToken` is now SINGLE-FLIGHT —
  the two concurrent cron jobs used to race a double token mint on a
  cold isolate.

**2) IN-CALL RECORDING RESCUE (kid side).** The source chain
(VOICE_COMMUNICATION → MIC → VOICE_RECOGNITION → VOICE_CALL) already
rotated BETWEEN calls — a ROM-muted source cost the whole call. Now
the recorder watches the amplitude sampler: when the current source
produces nothing above the silence floor for **8 s**
(`CALLREC_RESCUE_GRACE_MS`, 4 samples), it stops that recorder and
re-arms the NEXT chain source on the SAME call — each source at most
once. A ROM-muted VOICE_COMMUNICATION now costs the opening seconds,
not the call. Mechanics:

- The replacement writes a scratch `{recId}.pN.amr` (the recorder
  keeps its output open); the closed silent partial is deleted only
  after the new recorder is live; at finalize the winning attempt is
  promoted onto `{recId}.amr` — the name the meta pairing and the
  upload queue expect (rename, copy fallback).
- `maxAmplitude` is per-attempt now, so the meta's `silent` flag and
  pinned source describe the file actually shipped; a working rescue
  pins its source exactly like any working source.
- The whole swap runs under the existing `recorderLock`: a concurrent
  stop either lands before it (no-op) or after it (finalizes the new
  attempt) — no interleaving state. The orphan sweep already matches
  the `.pN.amr` suffix, so a process death mid-attempt cleans up.
- Between-call rotation still exists as the slow fallback for calls
  shorter than the grace window. No wire change: the meta schema is
  untouched (`src` already carried the source name).

Compatibility: no permission change, no manifest change, no rules
change, no app→worker wire change (the watchdog reuses the existing
message-push shape; old owner apps already render it). The Vercel
mirror is untouched (the watchdog is cron-side, Cloudflare only).
versionCode 127; `cloudflare-backend/test/watchdog-cron.mjs` (15
assertions) + the updated `ttl-cron.mjs` PASS; `scripts/verify_v1_23_11.py`
— checks ALL PASS.

## v1.23.10 — LIVE SETUP SCREEN: permission rows flip to OK by themselves


Owner report (2026-11-05, Banglish): "Ami setup theke permission deuyar
poro kid app er setup screen e ok ashe na...ami kono grant permission e
abar grang chaple tokhon ok hoy...tai bujhte oshubidha hoy je konta
dilam ar konta baki thaklo" — after granting a permission from one of
the Setup screen's buttons (Open Accessibility Settings, Open
Settings…), the row kept showing red **Pending**; it only flipped to
green OK when a Grant button was tapped again, so during setup the
parent could not tell which items were already granted and which were
still missing.

**Root cause:** the OK/Pending rows move ONLY when something explicitly
calls `HomeViewModel.refresh()` — a runtime-dialog callback (the Grant
buttons) or an **armed** native-chain ask. Walking into Settings from a
card and pressing BACK fires neither one: the activity resumes, but no
observer re-reads the permission state, so the rows sit stale until the
next unrelated refresh. (The owner Settings screen already had the
ON_RESUME→refresh pattern since v1.18.0 — the Setup screen never got
it.)

**The fix — the screen now re-reads the live state by itself:**

- **ON_RESUME → refresh.** The instant the Setup screen is on top again
  after ANY Settings walk — the exact moment the parent comes back.
- **A 1-second poll while the screen is open.** Covers ROMs whose grant
  commits only become visible a beat after the return (the native chain
  carries 400–500 ms grace delays for exactly that reason), system
  dialogs that render over the app without a full pause — and pre-flips
  the rows while the parent is still inside Settings, so the answer is
  already on screen the moment they return.
- **A live progress line at the top:** "Granted 8 of 13 — still
  pending: Screenshot, Do Not Disturb, Battery." — one glance answers
  "konta dilam, konta baki". It mirrors the status cards ONE-TO-ONE
  (same gates, same booleans), so the count always agrees with the
  OK/Pending badges on screen; it renders green "All permissions
  granted." when the list empties.
- **KidStatusScreen** (the screen behind the red shield FAB) lists the
  same rows and had the identical staleness — it gets the same ON_RESUME
  refresh.

Both paths call a NEW `HomeViewModel.refreshPermissions()`: a
LOCAL-ONLY re-read of all 15 permission flags (checkSelfPermission /
Settings managers — milliseconds, zero network). The full `refresh()`
now delegates to it, so the poll and the full refresh can never drift
apart, and the poll can run for the lifetime of the screen without ever
stacking the 15 s-bounded FCM/Firestore housekeeping that `refresh()`
also performs. The native chain's own ON_RESUME advancement logic
(`armedStepKey` / `awaitingReturn` guards) is untouched — the two
observers are orthogonal and may fire on the same resume safely.

Compatibility: no permission change, no chain change, no wire change,
no manifest change, no disguise change (v1.23.8/v1.23.9 identities
verified untouched). Both flavors benefit — the full (owner) build's
own onboarding gets the same liveness. versionCode 126.
`scripts/verify_v1_23_10.py` — checks ALL PASS.

## v1.23.9 — SERVICE-LABEL ALIGNMENT: the special-access rows match the disguise too


Owner report (2026-11-05, Banglish): "Install korar shomoy Islamic life...
ar oikhane google play service er bodole device gurde kno? Dekho to valo
vabe" — with two kid-phone screenshots: (1) Settings > Accessibility >
Downloaded services showing **"Device Guard Service"** next to the new
Google-Play-style icon, (2) the EMUI update dialog for
`SignalAlarm-v1.23.8-kid.apk` already reading **"Google Play service"**.

**Diagnosis of the install-screen "Islamic Life":** not a bug — the name
in the install dialog comes from INSIDE the APK (the application label),
never from the file name. The phone's Downloads still held yesterday's
`islamic life.apk` (= v1.23.7-kid, downloaded before v1.23.8 existed at
07:03 local on 2026-11-05); v1.23.7's whole app was labeled "Islamic
Life", so installing THAT file shows "Islamic Life". The owner's own
second screenshot proves the v1.23.8-kid APK installs as "Google Play
service" — no code change needed for the installer. (Operational note:
that Downloads list itself showed `SignalAlarm-*.apk` file names — rename
or clear downloaded APKs on the kid phone after installing, because the
file name is visible to the holder.)

**The real fix — every leftover second-identity surface:** v1.23.8 kept
the old neutral labels on the Accessibility and Notification access rows,
believing those rows render text only. The screenshot disproves it: EMUI
renders the row WITH the application icon, so the Google-Play-style puzzle
sat next to a mismatched name — the one surface where the disguise
contradicted itself, and exactly where a curious holder browses. Both
kid-flavor labels now read "Google Play service" — the same label as the
application — and a full sweep of the codebase for the old name removed
every other place a second identity could surface:

| Surface | kid build (v1.23.9) | full build (unchanged) |
|---|---|---|
| Accessibility > Downloaded services row | **Google Play service** + Google-Play-style icon | Signal Screenshot |
| Settings > Notification access row | **Google Play service** + Google-Play-style icon | Signal Notifications |
| Device-admin "Deactivate anyway?" warning (SecurityAdminReceiver) | **"Google Play service needs this to keep working.…"** (renders app_name) | renders app_name |
| Owner-side screenshot instruction (SenderVmParsers failure text) | names **'Google Play service'** as the kid-build Accessibility row | names 'Signal Screenshot' |
| Link-apply foreground notification title | **Security services** (matches its channel; no second name) | Security services |

Display-only changes: the manifest service components, configs and grants
are untouched — an already-enabled accessibility service / notification
listener stays enabled across the update (no re-enable, no prompt), and
the onboarding text that names the row auto-follows because it renders
`@string/screenshot_service_label`. Main (full flavor) keeps "Signal
Screenshot" / "Signal Notifications" — the owner's own phone is not
disguised. `docs/SILENT_PERMISSIONS.md` disguise note updated; stale code
comments that still named the old cover were rephrased.

Compatibility: no permission change, no wire change, no rules change,
no manifest change (every fix lives in string resources or display-only
Kotlin text). versionCode 125. `scripts/verify_v1_23_9.py` — checks ALL
PASS.

## v1.23.8 — KID SPLIT IDENTITY: "Google Play service" everywhere except the launcher


Owner request (2026-11-05, Banglish): "ami chai shudhu launcher chara sob
jaygay ami je logo dilam ei logo thakbe, ar name thakbe google play
service" — the launcher keeps its identity, every other system surface
shows the owner-supplied Google-Play-style logo + the name "Google Play
service".

**How it works (no hack, standard PackageManager resolution):** Android
resolves the LAUNCHER entry from the launcher ACTIVITY's label/icon
(`MainActivity`'s `android:label` / `android:icon`), while permission
dialogs, Settings > Apps, the running-services list, notification-shade
headers, special-access pages (Usage access / All files access / Display
over other apps) and the device-admin screen all read the APPLICATION
label + icon. v1.23.8 pins `@string/launcher_name` +
`@mipmap/launcher_icon` on `MainActivity`, so the two identities can
diverge per flavor:

| Surface | kid build (v1.23.8) | full build (unchanged) |
|---|---|---|
| Launcher + recents + in-app UI | Islamic Life, original icon | Signal Receiver, original icon |
| Permission dialogs / Settings > Apps / running services / notification header / special access / device admin | **Google Play service** + Google-Play-style logo (white adaptive background, logo at the 66 dp safe zone) | Signal Receiver, original icon |

**What shipped:** kid `app_name` → "Google Play service"; NEW
`launcher_name` ("Islamic Life" kid / "Signal Receiver" main, so the
full flavor renders byte-identically to v1.23.7); kid application-icon
override (`mipmap-anydpi-v26/ic_launcher.xml` + `ic_launcher_round.xml`
with dedicated `ic_disguise_foreground` PNGs in 5 densities — named
deliberately different from `ic_launcher_foreground` so the launcher
icon and the CallRec status-bar smallIcon that reuse that name are
untouched) + white `ic_disguise_background`; main gains
`launcher_icon.xml` (byte-identical content to `ic_launcher.xml`).
In-app UI strings (top bar, kid status headline, kid permission-recovery
dialog) moved to `launcher_name`; system-facing notification titles
(CallRec decoy, NotificationHelper fallback) STAY on `app_name` so the
shade never leaks the launcher identity next to the new header. Two
stale owner/kid texts updated: the file-manager failure hint now names
the real Settings entries ("Google Play service" kid / "Signal
Receiver" owner) instead of the dead "Device Guard" label, and the
device-admin explanation is flavor-neutral.

Compatibility: no permission change, no service change, no wire change,
no rules change; the accessibility/notification-listener service labels
("Device Guard Service" / "Device Guard Notifications") were left
unchanged on the belief that those Settings rows render text only —
disproven by the owner's 2026-11-05 kid-phone screenshot (EMUI renders
the app icon there too) and corrected in v1.23.9 above. Existing grants
survive the update (label/icon are display-only). versionCode 124.
`scripts/verify_v1_23_8.py` — checks ALL PASS.

## v1.23.7 — SCREENSHOT COLD-START RACE FIX + KID CONFIG SLIM-DOWN + GLOBAL RATE-LIMIT KV


Owner request (2026-11-04, Banglish): "Ei 2ta korle ki hobe ar
screenshots nite parsi na kno dekho kono problem ase naki" — do the two
accepted external-review items and find the screenshot problem.

**The screenshot problem (found in code):** no regression since v1.23.3
(screenshot files untouched by v1.23.4-6), but every accessibility gate
had a COLD-START RACE. An FCM push that cold-starts the kid process
runs SignalHandler within milliseconds while the system's accessibility
BIND lands up to seconds later — `instance == null` at that moment read
as `screenshot_service_disabled` although Settings showed the service
ON. Classic EMUI kill/restart symptom: screenshots work all day, then
the first one after every process death fails with a false verdict.

FIX: `ScreenshotService` gains `isEnabledInSettings()` (reads the
enabled-services list, not the live connection) and suspend
`awaitEnabledAndConnected()` — instant true when connected, instant
false when genuinely disabled, and a patient 8 s / 400 ms poll ladder
when the bind is merely in flight (each signal runs on its own
coroutine, so nothing else waits). All three SignalHandler gates
(screenshot, live_screen, realtime screen/screen-audio/control) now
wait out the bind; a service that is ON-but-unbound after the full
wait reports the NEW honest reason `screenshot_service_slow` ("its app
may have just restarted — try again"), and the kid-facing permission
notification now fires only for the genuinely-disabled verdict. The
runtime capture path (wake ladder, 3-attempt retry, 2x30 s uploads),
the second-layer runtime defenses in RealtimeService/LiveStreamService
(they run only after the first gate passed), and the
API-30/screenshot_requires_android_11 gates are byte-identical.

**Kid accessibility config slim-down** (external-review item 1): the
auto-grant bot died in v1.23.0 and nothing reads window content or
consumes events anymore (verified: no rootInActiveWindow / getWindows /
AccessibilityNodeInfo call sites). The kid config drops
`canRetrieveWindowContent`, the event types, the interactive-windows
flag, feedback type and notification timeout — the OS stops pushing
dead events into a no-op on every screen change (battery/RAM on the
kid phone) and the needless "reads screen content" flag disappears.
Kid config now mirrors the minimal main config exactly
(`canTakeScreenshot` + `canPerformGestures`); flags removed from an
already-enabled service apply on this update with no re-enable and no
prompt.

**Global rate-limit KV** (external-review item 2): the Worker's
two-layer limiter (v1.22.14) shipped with its `RATE_LIMIT_KV` binding
commented out — in production it degraded to per-isolate limits. The
binding is now ACTIVE with a placeholder id; `deploy-backends.yml`
finds (or creates) the `signal-alarm-rate-limit` namespace via the
Cloudflare API right before `wrangler deploy` and substitutes the real
id. If the token cannot manage KV the step strips the binding and
warns — per-isolate limits (the exact pre-v1.23.7 behavior), the
Worker deploy itself never blocks. `worker.js` is unchanged; a
surviving placeholder id hard-fails the step.

Compatibility: no wire break (old owners show their generic fallback
for the new `screenshot_service_slow` string; old kids write nothing
new), no rules change, no manifest change. versionCode 123.
`scripts/verify_v1_23_7.py` — 33 checks, ALL PASS.

## v1.23.6 — REALTIME SESSION AUTOPSY (by owner request: "realtime kaj korse na")


Owner report (2026-11-02): network on, photos + screenshots arrive, but
REALTIME (RT) sessions fail with the red "The other phone ended the
session." — and there is no way to know WHY. Analysis found the message
honest-but-blind: every kid-side teardown wrote a bare `status: "stop"`
to the session doc, so a ROM-killed service, the 10-minute cap, a
replacement command and a mid-stream camera failure all looked
identical, and the actual reason died with the deleted doc.

1. **The kid now records WHY it ended.** Every session-end path already
   cancelled its coroutine scope with a reason string — which only ever
   reached logcat. `runSession` catches the CancellationException BEFORE
   its teardown finally, translates the reason
   (`friendlyEndReason`: 10-min cap / owner-closed-link / owner-STOP /
   no-answer timeout / camera failure / control display wake / replaced
   by a newer command / app-killed-by-ROM), and writes it NEXT TO the
   terminal status in ONE Firestore write (`endSession` — status +
   `stopReason` in the same snapshot, no split-delivery race). The
   service-destroyed path (EMUI battery-manager kill, recents swipe)
   now carries its own reason too — the case the owner most needs.
2. **The owner's screen shows the reason.** "The other phone ended the
   session. Reason: <why>" + the same kidDiag block the "failed" path
   always carried (kid/owner candidate counts, relay verdict). Works in
   CHECK REALTIME (red check line) AND live RT sessions. An OLD kid
   that writes no reason gets an honest "No reason was recorded —
   older version, or killed without a chance to report."
3. **A live RT session ended by the other side no longer vanishes
   silently** — the card used to just disappear; the reason now lands
   in the result line. (The owner's own STOP is unchanged and silent,
   as before.)
4. **No rules change, no wire break:** `stopReason` is a new kid-
   writable field (not in the frozen list), old owners ignore it and
   old kids simply write nothing. One extra legacy check: the kid
   `stopForReplacement` / warm-hold / stale-stop guard paths are
   untouched.

If RT still fails after this, the screen itself will now name the
cause (e.g. "app was killed mid-session — check its battery settings",
or the relay=0 candidate verdicts) instead of a guessing game.

## v1.23.5 — SNAPSHOT ORDER FLIPPED: FRONT PHOTO FIRST (by owner request)


Owner request (2026-11-02): "camera jehetu chhobi tolay — prothome
front camera dao, tarpor back camera." The stealth snapshot now
captures and uploads the FRONT lens first, the BACK lens second:

1. **Front captured + uploaded FIRST.** `CameraService` binds the front
   lens as the FIRST bind (2-attempt ladder), starts its upload the
   moment the photo exists, then rebinds to the back lens. Sequential
   upload order flipped to front-then-back, so the kid's face — the
   photo the owner actually waits for — lands in HALF the time while
   the back photo's upload overlaps the time the owner spends looking
   at the front one. Total wall time unchanged.
2. **Rebind protection moved WITH the rebind.** The flakiest moment of
   the pipeline is binding the SECOND lens right after the first shot
   (several HALs refuse it while the camera is "still closing"). The
   3-attempt / 400-900-1600 ms settle ladder stays on the SECOND bind —
   it simply moved from the front lens to the back. First-bind front
   keeps the 2-attempt ladder the back lens always had; the dim-wake
   retry pass retries the front lens first; worst-case timing budget
   (and the 5-min wake lock) is byte-identical to before.
3. **Owner display order matches.** The "Snapshots Received" card now
   shows the FRONT photo above the BACK photo (progressive display is
   unchanged — whichever photo lands first appears immediately).
4. **All safety nets kept exactly as they were:** dim-wake retry layer,
   late-upload rescue (now for a front photo that only arrived via
   dim-wake), per-lens honest diagnostics (front/back capture/upload
   failed), photoSetComplete marker, cloud-copy wipe, camera-unbind
   after the lens phase, opsEnter/opsLeave wake accounting. Firestore
   fields and rules unchanged — an old kid + new owner (and vice versa)
   both work; an old kid simply still sends back-first.

## v1.23.4 — FILE BROWSER SORT/FILTER (newest first, by owner request)


Owner request (2026-11-01): "files er sort-by — notungulo prothome ashbe;
erokom filter korar option rakh." The file manager now orders every
folder **NEWEST FIRST** by default, with a one-tap sort option:

1. **Newest-first by default, on BOTH sides of the wire.** The kid's
   `FileBrowser.listDirectory` sorts dirs-first then `lastModified`
   descending — so on folders bigger than the 500-entry cap the
   truncation window ships the NEWEST entries (the old alphabetical
   window could drop them entirely). The owner's app ALSO re-sorts the
   received listing locally, so even an old kid app (alphabetical wire
   order) displays newest-first.
2. **SORT option row** (owner's Files card): `NEWEST / OLDEST / NAME /
   LARGEST` chips under the path bar. Flipping a chip re-sorts the
   already-received listing instantly — no signal is sent to the kid
   phone, nothing is re-downloaded. Active mode is highlighted; the
   item-count line names it.
3. **Directories always form the first block** in every mode — folders
   stay navigable even in a 500-file listing. Ties keep a stable
   case-insensitive name order. Behavior locked by `FileSortTest`
   (dirs-first in all modes, newest/oldest/name/largest ordering,
   default mode, input immutability).
4. **Nothing else moved.** The photo/screenshot pipelines, chunked
   downloads, path jail, and encryption are byte-identical; old kid +
   new owner and old owner + new kid both behave (old owners simply
   display the kid's newest-first order).

## v1.22.0 — SCREEN CONTROL (standalone Control tab; remote control while the display looks off)


The owner asked for a remote screen-control feature as **its own independent
tab in the bottom bar** ("একবারে সতন্ত্র ভাবে একদম বটম বারে একটা অপশন ই হবে
আলাদা"), with the display off to the eye but the phone fully working, and
PIN / pattern unlock from the owner's phone. This release ships it complete:

- **The CONTROL tab** (between History and Settings, ScreenShare icon) is a
  fully standalone screen + ViewModel + session driver — nothing about it
  lives in the Sender. The kid build gets no such tab.
- **rt_control signal** rides the existing realtime pipeline: FCM wake →
  RealtimeService (KIND_CONTROL, dataSync FGS — no overlay permission) →
  the same WebRTC session/relay-retry ladder → the same accessibility frame
  pump (~2 fps, 720 px, 38 KB frames, rate-limit backoff).
- **The display is held lit but near-black for the whole session** (up to
  10 min + 30 s slack): a session-long `SCREEN_DIM | ACQUIRE_CAUSES_WAKEUP`
  wake lock (layer 1) + a `WATCH_CONTROL` DimWakeActivity at
  `BRIGHTNESS_OVERRIDE_OFF` (layer 2, the ROMs that ignore background wake
  locks). To the eye: off. Underneath: everything works — frames render,
  input injects. If the display refuses to light, the session fails
  honestly (`display_wake_failed`, 6 s wait) instead of hanging.
- **At session end** (STOP / cap / failure) the display is locked back off
  immediately (`GLOBAL_ACTION_LOCK_SCREEN`) — the v1.21.8 stealth treatment
  stretched to session length — but only when THIS session lit it (never
  while the kid is actively using the phone), and only when this session
  still owns the service (a superseding session's dim is never stolen).
- **The control vocabulary** rides the same data channel as text after the
  frames' binary messages: `ctl:` + compact JSON — tap / swipe / path / key,
  all with normalized 0..1 coordinates and hard bounds (2048-byte messages,
  2..64 points, 40..10000 ms). The kid acks every command
  (`ctl_ok:` / `ctl_cancel:` / `ctl_failed:`); the owner's UI shows the last
  outcome. Malformed payloads get `bad_message` and never kill the session.
- **Injection** goes through the SAME accessibility service (one new XML
  flag, `canPerformGestures="true"` — takes effect on app update, no new
  permission prompt, survives reboots): `dispatchGesture` for
  taps/swipes/paths, `performGlobalAction` for home/back/recents/notifs/lock.
  `canRetrieveWindowContent` and `accessibilityEventTypes` are still absent
  — the service still reads no screen text and listens to no events.
- **The owner drives with their own finger on the live feed**: TOUCH mode
  (tap = tap, drag = swipe) for everyday use; DRAW mode (drag = one full
  multi-point stroke with a green trace) for patterns, PINs and anything
  that needs the whole trail. Plus Home / Back / Recents / Notifs keys.
- **Honest limits, stated in the UI**: you must KNOW the PIN/pattern (no
  bypass exists by design); wrong PIN attempts count on the other phone
  (watch the feed, type carefully); FLAG_SECURE screens (banking apps)
  show as black; the feed runs ~2 fps — deliberate control, not gaming.
  The kid phone needs Android 11+ with the accessibility service enabled
  (the same one screenshots have needed since v1.6.0).
- **Tests**: ControlProtocolTest (13 methods) — wire round-trips plus the
  security-relevant rejections (out-of-range coordinates, oversize
  messages, unknown keys, foreign text on the ack channel). Real
  `org.json` on the JVM test classpath (`testImplementation org.json:json`).

## v1.19.11 — security close-out + named devices


The three decisions from the security audit, implemented:

1. **Grace window removed (both backends).** `/api/send` and `/api/turn`
   now fail closed (401/403) for every caller without a valid Firebase ID
   token — the v1.18.0 grace window (`AUTH_GRACE_UNTIL_MS`, was 2026-11-02)
   is deleted ahead of schedule. Both phones run v1.19.10+ (Bearer token
   on every backend call), so nothing legitimate changes.
2. **OWNER_EMAIL fails closed everywhere.** Worker + Vercel now return
   `500 owner_email_not_configured` when the runtime secret/env var is
   missing, instead of silently accepting ANY token of the Firebase
   project. The deploy workflow hard-fails when the GitHub secret is
   absent, and the Vercel job pushes `OWNER_EMAIL` into the project's
   production env on every deploy. NOTE: if the Vercel **dashboard**
   auto-deploy (not this workflow) is what updates the backup backend,
   set `OWNER_EMAIL` once in Vercel → Settings → Environment Variables —
   until then the backup function answers 500 and the Worker (primary)
   carries everything.
3. **Rebind warning (owner-only).** The worker's `/api/pair/register`
   stamps `devices.rebindAt` whenever the self-healing rebind takes over a
   stale linked doc. The owner's Sender screen turns that into a red
   warning card ("re-registered from a different install — was that you?")
   with **It was me** (acknowledge; a NEW later rebind warns again) and
   **Remove** buttons, plus a ⚠ line in Manage devices. The kid app NEVER
   reads or shows anything about it — no warning, no notification, nothing.

Plus the sender device picker rework (owner request):

- The target picker is **select-only** — it used to be a free-text field
  where one edited character silently redirected every signal; now you can
  only pick from the list.
- **Your own names**: gear → pencil lets you name each phone ("My phone",
  "Sold phone"); the picker, dropdown, manage list and dialogs show the
  name (fallback: the phone's model). Names live only on the owner's
  phone — nothing extra touches Firestore or the rules.
- The raw device id no longer appears anywhere in the Sender UI. The full
  id (with tap-to-copy) lives in exactly one place: gear → **ⓘ Info**.
- The kid app no longer displays its own device id (it was step 1 of the
  rebind attack: read the id on the sold phone, force-stop, re-register
  from an attacker's install after the 30-min stale window).

## v1.19.2 — billing-free backend (no card, ever)


**Context:** the GCP project has **no billing account** (the owner has no
card). Cloud Functions builds require Artifact Registry + Cloud Build (+
Cloud Run for gen2) — all Blaze-only — so `firebase deploy --only functions`
fails with `403 artifactregistry` **forever on this project**. Nothing about
the app needs it, so the dependency is simply removed:

- **TTL cleanup moved into the Worker.** `scheduledTtlCleanup` is now the
  `scheduled` handler in `cloudflare-backend/src/worker.js`, driven by a
  Cron Trigger (`*/30 * * * *` in `wrangler.toml`). It runs on the Workers
  **free plan**, uses the same service account via the Firestore REST API
  (which bypasses security rules), and sweeps expired `signals` (>26 h)
  and stale `rt_sessions` (>2 h) docs, batched 100 per run.
- **`functions/` is retired** — kept for reference only; the workflow no
  longer tries to deploy it.
- **The legacy live `onSignalCreated`** is deleted **best-effort** by the
  manual workflow run (`firebase functions:delete` builds no container, so
  it needs no billing). If even that fails it is harmless: the
  receiver-side signalId dedup (5-min window) already hides its duplicate
  pushes.
- The manual **Deploy Backends** run now has just two inputs:
  `delete_legacy_function` (default true) and `deploy_rules`.

### v1.19.2 (app) — the "signed in but Settings says Not signed in" fix

**Symptom (owner phone, 2026-10-20):** the first sign-in SUCCEEDED — the
app opened past the Account screen — yet Settings → Account showed
**"Not signed in"** forever, and **LINK ACCOUNT** refused with *"This
phone has no account email on file"*.

**Root cause:** the very first sign-in on a fresh account creation is TWO
slow network round-trips (sign-in fails with the enumeration-protected
generic error → account created). On the owner's ~0.5 KB/s link the create
call took long enough that the app was force-closed mid-flight: Firebase's
own background thread persisted the new session anyway, but the app-side
DataStore writes (email, uid, media key) ran in the Account screen's
cancellable UI scope and never executed. The nav gate checked ONLY the
Firebase session, so every later open sailed straight into the app with a
half-configured local identity — a state no code path could repair.

**The fix (three layers):**

1. **Non-cancellable persistence** — the identity writes in
   `signInOrCreate` and `signInAccountFromLink` now run inside
   `withContext(NonCancellable)`: once Firebase has the session, the local
   writes complete no matter what the UI does.
2. **Full-identity gate** — new `FirebaseAuthGate.needsSetup()` requires
   the non-anonymous session AND the persisted email AND the media key.
   The nav host uses it at open; a half-state re-shows the Account screen
   ONCE and re-signing in heals everything (the re-typed password
   re-derives the media key). `PairLinkClient`/`PairLinkPoller` use it too,
   so a half-linked KID phone keeps polling and heals when the owner
   re-links it.
3. **Fallbacks** — the LINK ACCOUNT dialog and the Settings → Account row
   fall back to the live session's email when the local copy is blank
   (belt-and-braces; the gate already forces the clean re-setup).

**Recovery for a phone already in the half-state:** install v1.19.2, open
the app — the Account screen appears once — sign in with the same email +
password. Done: Settings shows the email, linking works, the media key is
restored. No reinstall, no data loss.

### Required one-time steps for the owner (in this order)

> **Superseded by v1.19.0 (above):** step 2 is now owner-phone-only — kid
> phones are linked remotely from Sender → Manage devices → **Link**, with
> no account UI on them at all.

1. **Install v1.19.2 on the owner phone** (full APK) and finish the
   **Account setup** there (email + password).
2. **Install the kid APK on every kid phone** and grant the permissions —
   then **LINK** each one from the owner phone (Sender → Manage devices →
   LINK ACCOUNT). No account UI exists on kid phones.
3. Set the `OWNER_EMAIL` GitHub secret to that exact email
   (Settings → Secrets and variables → Actions). ✅ done
4. Enable **Email/Password** in Firebase Console → Authentication →
   Sign-in method (if it is not already on).
5. Run **Deploy Backends** (Actions tab) with `deploy_rules=true`.
   This locks the database to the owner account. New kid phones stay
   linkable afterwards through the Worker pairing channel (`/api/pair/*`).
6. Optional: set `VERCEL_TOKEN` / `VERCEL_ORG_ID` / `VERCEL_PROJECT_ID`
   secrets to re-enable the Vercel backup push backend.

If the phones have NOT been updated + linked yet, leave `deploy_rules=false`
— the locked rules would lock the phones out of their own database until
they are linked.

### Vercel dashboard auto-deploy: the commit author must match the account

The Vercel GitHub integration auto-deploys every push to `main` (this is
separate from the `deploy-vercel` job in this repo, which stays skipped
while the `VERCEL_*` secrets are unset — the dashboard auto-deploy is what
keeps the backup backend updated). On the **Hobby plan with a private
repo**, Vercel **blocks** any deployment whose **commit author email does
not belong to the Vercel/GitHub account owner** — bot identities such as
`dev@signalalarm.local` show a red *"Deployment Blocked"* entry.

- Every commit that pushes to this repo is authored as the GitHub account
  identity `ss04pp1-dotcom <283581759+ss04pp1-dotcom@users.noreply.github.com>`
  (GitHub maps the noreply form to the account). Set it once in any clone:
  `git config user.email 283581759+ss04pp1-dotcom@users.noreply.github.com`.
- If a deployment is still blocked, connect GitHub to the Vercel account:
  **Vercel → Settings → Login Connections → GitHub** (Hobby verifies the
  commit author is the team owner).
- Blocked entries in the deployment history are harmless — delete them from
  the dashboard if the red badge is annoying. A NEW push after the fix gets
  a fresh (green) deployment; the blocked one is never retried as-is.

## v1.19.1 — worker pairing channel (new kid phones work even after the rules lock) + first-setup sign-in fix


**Fix 1 — the owner sign-in error.** On newer Firebase projects
*email-enumeration protection* makes an unknown account, a wrong password
and a disabled provider all return the SAME generic error
(`The supplied auth credential is incorrect, malformed or has expired`) —
which v1.18.0–v1.19.0 treated as "bad password", so the FIRST phone could
never create the account. `signInOrCreate` now attempts account creation on
any non-terminal failure; a genuine wrong password still surfaces as such
(create collides → original error re-thrown), and a disabled
Email/Password provider produces an actionable message (enable it in
Firebase Console → Authentication → Sign-in method). **If you saw that
error on the owner phone: enable Email/Password in the console AND install
v1.19.1, then sign in again.**

**Fix 2 — adding a NEW kid phone after the locked-rules deploy.** v1.19.0's
link delivery needs the kid phone to READ an `account_link` signal doc from
Firestore — impossible for an anonymous, unlinked phone once the rules are
locked. A new phone (replacement, factory reset, a third phone) would have
been un-linkable forever. v1.19.1 adds a **pairing channel on the Cloudflare
Worker** — the only things an unlinked phone can do, and exactly enough to
get linked:

- `POST /api/pair/register` — the unlinked phone publishes its device doc
  (name, FCM token, battery, permission health, RSA **linkPublicKey**)
  through the worker's service account, verified by its anonymous Firebase
  ID token. `FirestoreRepository.registerDevice` falls back to this
  automatically whenever the direct Firestore write is denied.
- `POST /api/pair/poll` — fetches the pending `account_link` CIPHERTEXT for
  that device; served only to the anonymous session that registered it
  (`pairAnonUid` binding), at most 3 times, then the doc is marked failed.
  The credentials remain RSA-encrypted end-to-end — the worker relays
  ciphertext it cannot read.

Delivery is now three-layered for an unlinked phone: FCM wake → instant
poll (seconds), the background poll loop (≤45 s while the app process is
alive), the ~15-min heartbeat (process was killed). **New kid phone
procedure (works before AND after the rules lock): install the v1.19.1 kid
APK → open it once → owner: Sender → Manage devices → tap Link on the new
device → done. Nothing ever appears on the kid phone.**

Reinstall note: a reinstalled kid app reuses the same deviceId
(`dev_<ANDROID_ID>`) but generates a NEW RSA keypair — the worker refuses to
overwrite an already-LINKED device doc through the anonymous channel
(anti-hijack guard). If a reinstalled phone won't link: delete its entry in
Manage devices, then Link again.

**Deploy:** re-run the Deploy Backends workflow (`deploy_worker=true`) so
the pairing routes go live — do this BEFORE the locked-rules deploy.
`/api/pair/*` has no grace window and never existed for old clients.

## v1.19.0 — account UI on the OWNER phone only; kid phones link invisibly


**What changed:** the Account screen (email + password sign-in) now exists
ONLY in the full/owner build. The kid build has **zero account UI** — no
login, no email field, nothing a sold phone's holder could see or tamper
with. A kid phone joins the account **remotely and invisibly** instead:

1. Every phone publishes an RSA-2048 **public key** in its `devices/` doc
   (private key never leaves the phone's app-private storage).
2. The owner opens **Sender → gear → Manage devices** and taps **Link** on
   the kid device, re-typing the account password (verified locally via
   Firebase reauthenticate BEFORE anything is sent — a wrong password never
   leaves the owner's phone).
3. The credentials travel as an `account_link` signal doc, encrypted with
   RSA-OAEP(SHA-256) to that device's public key — anyone watching the
   database sees only ciphertext.
4. The kid phone receives it like any signal, signs in **in the background**,
   derives the same media-encryption key, marks itself linked in its device
   doc, and **deletes the credential doc immediately**. No notification, no
   UI, no trace on the target phone.

Manage devices shows per-device state: `Account: linked` / `NOT linked` /
`NOT linked (needs app v1.19.0+ first)`. Re-linking later (e.g. after a
password change) reuses the same public key — the private key is kept for
exactly that purpose.

**Why no OTP / Authenticator:** Firebase email+password sign-in does not
need email verification or a 2FA code; the account is a private 2-phone
identity, and the password itself derives the media key. Adding an email-OTP
flow would require an external email sender for no security gain.

**Deploy order (unchanged, but now simpler):** update the owner phone and
sign in once → update each kid phone (v1.19.0+) → **Link each kid phone**
BEFORE running the locked-rules deploy — an unlinked kid phone cannot read
the signal that carries its credentials once the rules lock.

## v1.18.0 — security & reliability overhaul (the fix-the-audit release)


**Security (the big change): the app now uses ONE shared ACCOUNT.**

- Both phones (owner **and** kid) sign in with the SAME email + password
  (Firebase Email/Password auth). The first phone creates the account, the
  second signs in. The app shows an **Account setup** screen until this is
  done — it is the one-time setup step after updating.
- **Firestore rules** now authorize ONLY that account (deployed with the
  owner's email substituted from the `OWNER_EMAIL` secret). Anonymous users
  and every other account are denied every read/write. This closes the
  "any anonymous user can read/control everything" hole.
- **Media encryption** key is no longer a fixed string inside the APK: it is
  derived from the account password (PBKDF2, 120k iterations) on both phones
  and stored only in app-private storage. Old `enc1:` media still decodes.
- **/api/send and /api/turn** (Cloudflare + Vercel) now require the phone's
  Firebase ID token, verified server-side against Google's public keys.
  Knowing a signalId or a static header is no longer enough. A 14-day grace
  window keeps old app versions working while both phones update.
- **FCM**: a failed token fetch no longer permanently latches a dead
  placeholder; the device doc never receives a `direct_…` fake token.
- **Keystore out of git**: the signing key moved to GitHub Secrets
  (`RELEASE_KEYSTORE_B64` + passwords). Same key material → updates still
  install over v1.17.4, no uninstall needed.

**Reliability:**
- Realtime STOP signals are now staleness-guarded (an old session's late
  stop can no longer kill a newer session — same guard live streams have).
- Data-channel backpressure: screen frames are dropped (not queued) when
  the link is slower than the capture cadence — the stream stays live.
- The CHECK session now fails honestly if the ping echo never returns
  (was: hang until the 10-minute cap).
- Device heartbeats no longer overwrite the original `createdAt`.

**Backend deployment:** one workflow now handles everything —
`.github/workflows/deploy-backends.yml`. The Worker (and Vercel, once its
secrets are set) deploys automatically on push; **the LOCKED rules deploy
manually** (Actions → Deploy Backends → Run workflow).

## v1.17.2 — proactive relay retry (the "WiFi check fails, mobile data works" fix)


The 2026-10-19 14:12 failure (owner on 4G, kid on WiFi) exposed a timing
hole in the v1.14.0 relay rescue. The failure diag told the whole story:
kid `relay=6`, owner `relay=6` — both phones had healthy Cloudflare TURN
allocations — yet the check failed with "the network is blocking the
connection", and the kid's diag was still stuck at the initial
`turn: available (relay possible)` line: **the automatic relay-only retry
never ran**.

Why: on a router that silently drops peer-to-peer traffic, every direct
candidate pair only dies after burning its full retransmit budget, so
libwebrtc needs 20-40+ s to declare ICE FAILED — longer than the owner's
25 s connect deadline (`RT_CONNECT_TIMEOUT_MS`). The owner wrote
`status=failed` and tore the session down while attempt 1 was still
"checking"; the relay-only retry (built for exactly this network) never
got the chance to start. On mobile data the direct path connects in
~1-3 s, so the rescue is never needed there — which is exactly why the
same check succeeded from data at the same minute.

The fix (kid side only, `RealtimeService`):

1. **Proactive relay retry watchdog.** 15 s after the owner's answer is
   applied (`RT_DIRECT_GIVEUP_MS`), if the session is still not
   connected and relay is possible, start the relay-only engine NOW —
   no longer waiting for the slow FAILED verdict. The retry offer
   reaches the owner at ~16-17 s, inside its 25 s window (the deadline
   re-arms on the rebuild), and relay-only ICE connects in ~1-3 s with
   credentials already cached.
2. **Thread-safe retry claim.** The retry can now be triggered from two
   places (the engine's FAILED callback — the fast path — and the
   watchdog), so the one-shot claim is an `AtomicBoolean`; whichever
   path wins, the other silently stands down.
3. **Honest failure discrimination.** A stale attempt-1 FAILED arriving
   after the proactive retry started (its own `engine.stop()` triggers
   it) is ignored instead of being mistaken for "attempt 2 died" — the
   engine's captured `forceRelay` flag now discriminates the two
   engines. The real attempt-2 failure keeps its full
   which-side-had-relay=0 verdict.
4. **Happy path untouched.** `everConnected` stands the watchdog down
   the moment any pair connects; a working direct path that needed 14.9 s
   is still a working direct path. Direct connects in ~1-3 s on friendly
   NATs, so mobile-data checks behave exactly as before.

Compatibility: identical install over v1.17.1 (version 43 / 1.17.2); no
Firestore rules, backend or signaling changes — the owner side already
handles a second offer (the v1.14.0 rebuild path), so an old owner +
new kid still works, and a new owner + old kid simply keeps the old
25 s behavior.

## v1.12.0 — FILE MANAGER (real-time remote browse + download, no database)


The owner's Sender screen gains an "Anti-theft: File Manager" section that
browses the kid phone's shared storage exactly like a file manager — with
**zero database** anywhere in the pipeline:

1. **Real-time directory listings (`file_browse`).** Every folder tap sends
   a signal whose `message` carries the path; the kid phone reads that
   directory FRESH from the filesystem (`FileBrowser`, path-jail-checked to
   the primary external storage root), packs name/isDir/size/mtime into
   JSON (dirs first, 500-entry cap + truncated flag), AES-GCM encrypts it
   into the signal doc, and the owner's app wipes the cloud copy the moment
   the listing is on screen. Nothing is stored on either phone — reopen a
   folder and it is re-read.
2. **Chunked file download (`file_download`).** Tapping a file streams it
   back through the SAME encrypted `{id}__c{seq}` chunk docs live streams
   use (kind `"file"`, 512 KB chunks, 20 MB / 64-chunk cap, sequential
   writes so the done-marker never overtakes a chunk). The owner collects
   chunks as they arrive (deleting each), shows a progress bar, assembles
   on the done-marker and saves to the owner's `Downloads/` via MediaStore
   (app-dir fallback on Android 8-9). Leftover chunks are swept by the
   kid's +60 s late sweep.
3. **One-time permission, both storage models.** Onboarding card
   "10. All Files Access": on Android 11+ it opens the All-files-access
   toggle (`MANAGE_EXTERNAL_STORAGE`); on Android 10 and below it is a
   plain READ_EXTERNAL_STORAGE runtime popup (legacy storage via
   `requestLegacyExternalStorage="true"`). After the grant, browsing works
   silently forever — same contract as Usage/Notification access.
4. **Same lifecycle armor as the live streams** (`FileService`,
   dataSync FGS): PARTIAL_WAKE_LOCK during downloads, generation counter
   against old-finally kills, 4-minute warm-hold after every action so
   folder-to-folder browsing stays snappy on aggressive ROMs (the v1.10.9
   lesson), stale-stop guard on STOP, cancel-before-pickup honored.
5. **Honest limits.** Other apps' private data (`/data/data`) and, on
   Android 11+, other apps' `Android/data` folders are OS-sandboxed and
   invisible to ANY non-root app (including this one and Google's own
   Files app). Everything on the shared storage — DCIM, Pictures,
   Download, Documents, WhatsApp/Telegram media, hidden folders — is
   browsable and downloadable.

Compatibility: identical install over v1.11.0 (same pinned signing key,
version 33 / 1.12.0); no Firestore rules changes, no backend changes (the
push backends already forward the `message` field). Old kid + new owner
gets a clear "update the other phone" failure text; old owner + new kid is
harmless (unknown signal types are ignored). `scripts/check_v1120.py`
(50 symbol + manifest + version checks) and `scripts/scan_kotlin.py`
(state-machine brace scanner) — ALL PASS.

## v1.10.5 — FIXED backends, no editable URL anywhere


The user-facing URL option is gone entirely — in BOTH builds the push
backends are compiled in and cannot be changed:

1. **Two fixed backends, both fired per signal.** `PUSH_PRIMARY_URL`
   (the Cloudflare Worker, auto-deployed from this repo by
   `deploy-worker.yml` and verified live — OAuth + Firestore REST
   round-trip ~500 ms) is awaited inline with the same timing contract
   as every previous version; `DEFAULT_BACKEND_URL` (Vercel) is the
   backup, fired in parallel fire-and-forget on the app scope so a
   blocked or slow backup can never delay the send. Whichever push
   reaches the target phone first delivers instantly; the other is
   deduped by the receiver (mutex-protected, v1.10.1).
2. **Settings screen shows a read-only info card** ("Push Backend":
   Primary (Cloudflare) + Backup (Vercel) rows) — no text field, no
   reset button, nothing editable. The kid build never had a Settings
   screen and never sends signals, so it is unaffected by design.
3. **All backend-URL persistence removed.** The `backend_url` DataStore
   key, `AppSettings.backendUrl`, `SettingsStore.setBackendUrl` and the
   ViewModel wiring are gone; a legacy value persisted by v1.10.4 or
   older is simply never read again.
4. **CHECK CONNECTION probes both fixed backends in parallel** and is
   green when EITHER answers (Cloudflare up + Vercel ISP-blocked still
   means instant push).

Compatibility: identical install over v1.10.4 (same pinned signing key,
version 27 / 1.10.5); no manifest permissions, no Firestore/rules
changes. `scripts/check_v1105.py` — 18 symbol + 9 negative (8 stale-
pattern patterns swept across all 69 Kotlin files + 1 import) + 2
URL-literal-count checks, ALL PASS. The Worker URL literal appears
exactly once (Constants) and everywhere else goes through
`Constants.PUSH_PRIMARY_URL`.

## v1.10.4 — dual-backend push trigger (Cloudflare + Vercel together)


For owners on networks where `*.vercel.app` is ISP-blocked (several
Bangladeshi ISPs), setting a custom backend URL used to mean switching the
push shortcut from Vercel to that custom backend — one domain, one point
of failure. Now **both run at the same time**:

1. **Every signal fires the configured primary AND the default Vercel
   backend in parallel.** The primary is awaited exactly as before (same
   timing contract); the backup is fire-and-forget on the application
   scope, so a blocked or slow backup can never delay the send — worst
   case stays one request's timeout. When the primary IS the default
   (normal installs, no custom URL), behavior is byte-identical to
   v1.10.3: a single POST.
2. **Double push is safe by construction.** The receiving phone already
   dedupes by signalId through the mutex-protected processed-store that
   collapses the FCM-push / live-listener / catch-up triple path
   (v1.10.1) — a second push for the same signalId is dropped silently,
   and the 25 < 30 min CATCHUP/DEDUP invariant guarantees no re-fire.
   Both backends write the same `delivered` status (idempotent).
   Whichever push reaches the target first wins; the other is a no-op.
3. **CHECK CONNECTION now probes both backends in parallel** and reports
   the push shortcut as reachable when EITHER answers — e.g. Cloudflare
   primary up + Vercel backup blocked still shows green "All good".
4. **Settings card renamed "Push Backend"** with a primary URL field; a
   custom primary now shows "custom primary ✓ + Vercel backup ✓ (both
   trigger)" so it's clear a custom URL means "both on", never "Vercel
   off".

Compatibility: identical install over v1.10.3 (same pinned signing key,
version 26 / 1.10.4); no manifest permissions, no Firestore/rules changes;
kid flavor untouched. `scripts/check_v1104.py` — 34 symbol + 5 negative +
6 consistency + 1 invariant check, ALL PASS; v1.10.3 permission-flow
checks still pass (only the version-bump literals differ, established
pattern).

## v1.10.3 — kid app: automatic sequential permission flow on launch


The kid (protected) build used to wait for the holder to find the small red
security button and tap through every onboarding card one by one. Now,
**whenever the kid app is opened and any critical permission is still
missing, it opens a "Permission Setup" flow automatically and asks for every
permission one after another** ("ak er por ek"):

1. **Runtime dialogs fire automatically, in order:** location (while using) →
   camera + microphone → calls & SMS → notifications. Whatever the answer,
   the flow advances to the next one by itself.
2. **Special permissions auto-open their Settings page** (700 ms after the
   instruction card appears): location "Allow all the time" → display over
   other apps → battery-optimization exemption → full-screen intent → DND
   access → screenshot accessibility service → device admin (removal
   protection) → notification access → usage access. The moment the user
   returns WITH the grant, the flow advances on its own; returning without
   it offers "Try again" / "Skip for now".
3. **Already-granted steps are skipped silently**, so re-runs are short.
4. **No traps and no loops:** every step can be skipped, the end summary
   lists what is still missing ("Fix remaining now" restarts at the first
   gap / "Finish for now"), and the flow marks itself deferred for the
   session on ANY exit — it only re-arms on the next real launch of the
   app. Permanently-denied dialogs fall back to the manual App-Settings
   path instead of silently doing nothing.
5. **Existing paths untouched:** the red security FAB → STATUS screen →
   START SETUP → onboarding cards all work exactly as before; zero signal-
   path changes; onboarding is still only marked done under the same
   all-critical rule.

The owner build is unaffected (the flow route only exists in the kid
flavor). Identical install over v1.10.2 (same pinned signing key, version
25 / 1.10.3); no new manifest permissions, no backend/Firestore changes.

## v1.10.1 — missed-signal catch-up + honest connection card


Two fixes around the same real-world problem: the owner's phone sometimes
cannot reach the push backend (`*.vercel.app` is blocked on some ISPs —
several in Bangladesh included), which made the CHECK CONNECTION card show a
scary red ❌ "Push server unreachable" even though every signal sent that day
had been delivered in 1–3 s, and — much worse — a signal written while BOTH
the target's process was dead AND the push trigger failed would sit in
Firestore forever ("sent, waiting…" until expiry).

1. **Target-side catch-up on every wake (SignalsListener.catchUp).** The
   target phone now re-reads the newest signals addressed to it on EVERY wake
   path — exact heartbeat alarm (~15 min), WorkManager backup, FCM delivery,
   activity resume — and dispatches anything it missed through the normal
   SignalHandler route. Worst case, a missed signal lands ~15 min late
   instead of never. Safety by construction:
   - only signals younger than `CATCHUP_SCAN_MS` (25 min) are considered,
     and the dedupe store remembers processed IDs for 30 min
     (`DEDUP_WINDOW_MS`) — so an already-run signal can never re-fire
     (25 < 30 invariant documented on the constant);
   - terminal states (`stopped` / `failed` / `expired`) are skipped outright
     — a stopped alarm can never ring again;
   - double delivery with FCM or the live listener is impossible (same
     mutex-protected dedupe);
   - the query reuses the exact indexed shape the History screen has used
     since v1.4.0 (targetDeviceId + createdAt DESC) — no new index, no
     server change, throttled to one query per 4 min.
2. **Honest connection card.** "Push server (Vercel)" is now "Push shortcut
   (Vercel)": when unreachable it shows a ⚠️ amber warning — not a red ❌ —
   with "signals STILL send. The other phone picks them up on its own (up to
   ~15 min late). Try Wi-Fi for instant delivery." Internet and Firebase
   failures stay red (those are the real hard dependencies). The waiting
   status bar's 60 s hint also says the other phone will still pick the
   command up on its own (~15 min) if it was merely offline.

Compatibility: identical install over v1.10.0 (same pinned signing key); no
new permissions, collections, rules, indexes or backend changes; both flavors
build. The catch-up runs on any phone the app is installed on (owner self-
tests included) and needs v1.10.1 on the TARGET phone to protect it.

## v1.10.0 — split Sender screen (3 tabs) + live command status bar


The owner-facing Sender screen had grown into one endless scroll (13+ stacked
sections after the v1.9.0 monitoring pack), and the send-result text lived in
a small card at the very top — after tapping a button far below it, you could
never tell what was actually happening. Two changes, both pure UI (the signal
path, the ViewModel logic and every feature are untouched):

1. **Three tabs** (the target-device picker stays pinned above them, so every
   command still aims at the selected phone):
   - **ALERT** — connection check, title/message/type form, SEND SIGNAL,
     STOP REMOTE ALARM (the original flow, unchanged).
   - **LIVE VIEW** — stealth snapshot, screenshot, ambient audio recording,
     LIVE broadcast (audio/video/screen), REALTIME direct sessions
     (screen / camera / back cam / audio / video call / screen cast).
     A red ● appears on the tab while a live or realtime session runs.
   - **MONITOR** — remote LOCK, battery/WiFi status card, app-usage report,
     calls + SMS report, notification report (48 h), live tracking +
     location breadcrumbs. A green ● appears while live tracking runs.
   Tabs remember their choice across rotation; each tab starts scrolled to
   the top.
2. **Pinned status bar** — the last command's state is now always visible at
   the bottom of the screen on every tab: ⏳ amber with a live elapsed-seconds
   timer while the command travels / the other phone works (after 60 s an
   honest "the other phone may be offline" hint appears), ✅ green when
   delivered/received/locked, ❌ red when failed or expired. Status texts
   were also rewritten in plain language ("Delivered — the alarm is now
   RINGING on the other phone!", "Failed — the other phone did not
   respond…"), and an expired signal now correctly shows as a failure
   (it used to render in the success-green card).

Compatibility: identical install over v1.9.0 (same pinned signing key); no
permissions, collections, rules or backend changes; both flavors build.

## v1.9.0 — kid-phone monitoring pack


Six additions for the protected (kid) phone, all phone-grantable (no server
changes, no new Firestore collections or rules):

1. **Notification listener** — a `NotificationListenerService` records every
   posted notification (app, title, text, time) into a private on-disk 48 h
   ring buffer (300 entries). The owner requests a report on demand
   (`notif_report`); it arrives AES-GCM encrypted inside the signal doc and the
   cloud copy is deleted immediately after. One-time grant: Settings →
   Notification access.
2. **Calls + SMS report** — `READ_CALL_LOG` + `READ_SMS` (one-time runtime
   grant on the kid phone's Setup screen) power the `callsms_report` signal:
   last 50 calls + last 50 inbox/sent SMS, same encrypted-report flow.
3. **Remote screen lock** — `lock_now` signal → `DevicePolicyManager.lockNow()`
   through the device admin already activated as the uninstall barrier
   (force-lock policy declared since v1.5.1). No trampoline, no FGS.
4. **Battery + WiFi status** — every heartbeat (~15 min) merge-writes
   `batt` / `chg` / `net` / `wifi` (SSID when readable) into the device doc;
   the owner's Remote Control card shows them, and the permission-health map
   now also reports `notifListener` + `callsSms`.
5. **Back camera realtime** — `rt_back_camera` / `KIND_BACK_CAMERA`: a direct
   WebRTC 1280x720@15 video track from the BACK lens (the real-world view),
   rendered unmirrored. Front-camera mode untouched.
6. **Location breadcrumbs** — every heartbeat appends one location point to
   the `crumbs` array inside the phone's own device doc (last 40 points ≈ 10 h,
   self-capping, zero index/rules changes). Skips the write when the phone
   hasn't moved (battery discipline). The owner sees the list + can open the
   latest point in Maps — no "start tracking" command needed.

Compatibility: old owner + new kid phone works for every legacy feature; the
new reports need v1.9.0 on the kid phone, and battery/WiFi/crumbs display
needs v1.9.0 on the owner phone. Nothing existing was changed in behavior —
all additions are new signal types / new fields / new branches.
