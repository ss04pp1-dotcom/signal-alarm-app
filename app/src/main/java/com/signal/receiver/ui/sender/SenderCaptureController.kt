package com.signal.receiver.ui.sender

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.firebase.MediaLaneClient
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.storage.OwnerMediaStore
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.PayloadCrypto
import com.signal.receiver.util.PhotoUploadPlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** v1.6.1: overall wait limit for a screenshot reply from the receiver
 *  (covers wake + up to 3 capture attempts + 2 upload attempts). */
private const val SCREENSHOT_WAIT_TIMEOUT_MS = 45_000L

/**
 * v1.19.3: hard ceiling for the photo wait (screenshots got one in v1.6.1,
 * photos never did — a kid that died mid-capture left this screen counting
 * seconds forever). 90 s covers the kid's worst capture chain (~72 s incl.
 * the dim-wake retry layer) plus the per-photo upload window.
 */
private const val PHOTO_WAIT_TIMEOUT_MS = 90_000L

/** v1.23.33 (audit L-16): the second-photo grace timer — old kid
 *  apps (≤ v1.19.6) never write the photoSetComplete marker, so the
 *  observer finalizes with whatever arrived. Moved here with the capture
 *  controller (its only caller).
 *  v1.23.50 (snapshot audit SN-N2): 30 s -> 60 s. The grace races the
 *  kid's BACK-photo upload window — a single attempt is bounded at 45 s
 *  (v1.22.10 raised it from 30 s precisely because a ~440 KB field write
 *  legitimately takes 30-40 s on a slow uplink), so a 30 s grace finalized
 *  "Back camera photo did not arrive" + WIPED the cloud fields while the
 *  photo was still in flight; the kid's late write then landed on a doc
 *  nobody listened to (an orphaned encrypted photo in the cloud until the
 *  next sweep / the 26 h TTL — a privacy-contract window AND a lost photo).
 *  v1.23.51 (SNR-2): 60 s -> 100 s. The 60 s figure only covered the
 *  SINGLE-attempt case; the kid's upload ladder is 2 attempts x 45 s +
 *  1 s retry delay = a 91 s worst-case window that starts almost exactly
 *  when the FRONT photo lands here (the kid joins the back upload on the
 *  front upload's completion — CameraService), i.e. when this grace
 *  starts. A back photo whose attempt-1 timed out and attempt-2 succeeded
 *  landed at 61-91 s — after the 60 s grace had already finalized
 *  "missing" and wiped. 91 s + the marker path's 2.5 s drain + listener
 *  latency slack -> 100 s. The marker observer is event-driven and
 *  finishes the healthy case in ~3 s, so only OLD kids (<= v1.19.6, no
 *  marker) ever feel the longer wait — and they now get the photo
 *  instead of a false verdict. The last-chance read at fire time (see
 *  the grace timer) catches the landed-but-starved-listener shape too. */
private const val PHOTO_GRACE_MS = 100_000L

/**
 * v1.23.51 (SNR-1): the pure decision core of deliverPhotos' re-entry
 * guard — is there any lens in this delivery that this attempt has not
 * already saved? Extracted as a top-level pure function so the exact
 * field shape that produced the false "could not be decoded" verdicts
 * (the marker write re-emitting (front, null) after the front photo
 * latched: front != null but frontSaved == true) is pinned by a unit
 * test — the controller itself is Android-entangled and had ZERO test
 * coverage when the bug shipped.
 */
internal fun hasNewPhotoLens(
    front: String?,
    back: String?,
    frontSaved: Boolean,
    backSaved: Boolean,
): Boolean = (front != null && !frontSaved) || (back != null && !backSaved)

/**
 * =============================================================================
 * v1.23.33 (audit H-21, phase 3): the CAPTURE controller — the fourth
 * feature slice out of the SenderViewModel god-class (phase 1 the live
 * audio engine, phase 2 tracking + the file manager).
 *
 * Owns EXACTLY what it did as inline ViewModel members (bodies are verbatim
 * moves — only `viewModelScope`→[scope], `ui.value`→[readState],
 * `_ui.update{}`→[updateState] and the [newGate]/[wipeCloudPayload]/
 * [unlinkedTargetNote] hops changed):
 *  - the snapshot / screenshot / ambient-audio command trio (each with the
 *    v1.22.13 re-entrancy guard and the H-08 sweep-after-send-success flow),
 *  - their result observers: progressive dual-lens display, the
 *    photoSetComplete marker, per-attempt gates + active-id re-tap
 *    protection, the 45/90 s ceilings, the 30 s old-kid grace, the N4/N5
 *    save-checked-then-wipe privacy contract, the L-17 per-lens latches,
 *  - the M-11 sniff-before-save guards and the N4 enc3 key-retry decode.
 *
 * The ViewModel keeps what belongs to it: the capture UI slices
 * (isTakingSnapshot / isTakingScreenshot / isRecordingAudio + the base64
 * fields in SenderUiState) and the shared plumbing (the v1.22.13 gate
 * factory, the privacy wipe helper and the device-list's
 * unlinkedTargetNote), handed over as lambdas. The gates stay children of
 * the viewModelScope job, so a VM clear tears every observer down through
 * the parent-child chain exactly as before.
 * =============================================================================
 */
internal class SenderCaptureController(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
    private val newGate: () -> Job,
    private val wipeCloudPayload: ((suspend () -> Result<Unit>) -> Unit),
    /** The device-list area's honest "target not linked yet" note — read
     *  at the same moments the old inline code called the VM member. */
    private val unlinkedTargetNote: () -> String,
) {
    /**
     * v1.19.7: the snapshot attempt that currently owns the UI. Timers and
     * listeners of an older attempt check this before writing state, so a
     * re-tap can never be clobbered by the previous attempt's grace timer
     * or 90 s ceiling firing late.
     */
    private var activeSnapshotSignalId: String? = null

    /** v1.19.7: the gate of the CURRENT snapshot attempt — cancelled the
     *  instant a newer attempt starts (retires all its listeners). */
    private var snapshotGate: Job? = null

    /** v1.21.4 (audit M9): the screenshot attempt that currently owns the
     *  UI + its gate — the same re-tap protection the snapshot path has
     *  had since v1.19.7. The old version shared ONE implicit gate, so a
     *  re-tap let the OLD attempt's 45 s timer clobber the NEW attempt
     *  with a false "No screenshot arrived" and leaked the old listeners. */
    private var activeScreenshotSignalId: String? = null
    private var screenshotGate: Job? = null

    /** v1.21.4 (audit M7+M9): the audio attempt that currently owns the
     *  UI + its gate. Audio was the last capture observer without BOTH
     *  re-tap protection and a hard wait ceiling. */
    private var activeAudioSignalId: String? = null
    private var audioGate: Job? = null

    /**
     * v1.23.83 (the full-resolution photo round) — THE HD WATCHER STATE.
     * The kid's full-resolution copies upload to the Worker's R2 media
     * lane AFTER the preview set completes (minutes on a slow uplink —
     * the capture session itself finishes with the previews exactly as
     * before). This watcher lives on the APP scope (NOT the session
     * gate): it keeps listening for the kid's ref keys after the session
     * closed and after the owner leaves the screen, pulls + uprights +
     * CHECKED-saves each HD copy over the saved preview, deletes the R2
     * object (the privacy contract on the R2 lane), and swaps the on-
     * screen photo when this capture still owns the media slots.
     * [hdOwnerSignalId] is the latest capture that owns the HD slots —
     * a newer capture (or a target switch) retires the old watcher so a
     * LATE old-capture HD copy can never clobber the newer photos (the
     * "only the LATEST photos may exist" privacy rule).
     */
    private var hdWatchJob: Job? = null
    private val hdOwnerSignalId = AtomicReference<String?>(null)

    /**
     * v1.23.83: does the CURRENT capture's target kid speak the HD lane?
     * Set per-send (the [FileTransfer.kidSupportsR2Lane] gate
     * discipline): the finish texts mention the HD follow-up only when
     * the refs can actually come.
     */
    private var hdFollowExpected = false

    /**
     * v1.23.76 (audit UI-02): a REAL picker switch retires the still-
     * attached capture observers of the OLD phone — the S-1 tracking
     * discipline, brought to the capture lane. Before this, the F-10
     * field clear reset the visible snapshot/screenshot/audio slices but
     * the OLD phone's observers (and its 90 s/45 s ceiling ladders with
     * their wake-nudge rounds) kept running: a late photo set or
     * screenshot refilled the cleared state and was presented under the
     * NEWLY picked phone's selection, and the nudge rounds' remaining
     * pushes went to whatever phone was picked NOW. Cancelling the gates
     * + nulling the owner ids retires the whole ladder at once (the
     * stale() checks belt-and-brace the exit).
     */
    fun handleTargetSwitch() {
        activeSnapshotSignalId = null
        snapshotGate?.cancel()
        snapshotGate = null
        activeScreenshotSignalId = null
        screenshotGate?.cancel()
        screenshotGate = null
        activeAudioSignalId = null
        audioGate?.cancel()
        audioGate = null
        // v1.23.83: the picked phone changed — its pending HD copies must
        // not land in the gallery under the NEW selection (the UI-02
        // discipline, extended to the HD lane).
        hdWatchJob?.cancel()
        hdWatchJob = null
        hdOwnerSignalId.set(null)
        hdFollowExpected = false
    }

    /** v1.23.51 (SNR-3): devices whose pending capture payloads this
     *  ViewModel instance already recovered — the target collect can
     *  re-fire for the same device; the recovery pass runs once per
     *  device per screen life (a NEW pending capture that lands while
     *  this screen is open is handled by the live observers). */
    private val recoveredDevices = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * v1.23.61 (RT-F): the last-chance one-shot result read with the
     *  OWNER's out-of-band fallback. Every ceiling ladder below already
     *  re-reads the doc when its watch stream starves — but that read
     *  rides the SAME gRPC channel, and when the OWNER's channel is the
     *  black-holed one (the mirror of the kid-side disease RT-C/D/E
     *  cured), an ALREADY-UPLOADED screenshot/photo/audio died as
     *  "capture lost". Direct first (healthy = zero new cost); when the
     *  direct read cannot answer in time, ONE plain-HTTPS read through
     *  the Worker's /api/read-bridge/get. Same [signal result] shape
     *  either way — the ladders' verdict logic is untouched.
     */
    private suspend fun readResultOnceResilient(
        signalId: String,
        timeoutMs: Long = 5_000L,
    ): FirestoreRepository.SignalResultOnce? =
        runCatching { app.firestoreRepository.readSignalResultOnce(signalId, timeoutMs) }
            .getOrNull()
            ?: app.firestoreRepository.readSignalResultOnceViaBridge(signalId)

    fun startAudioRecording() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard — two taps in one frame both
        // passed the old blank-only check, sent TWO record signals, and the
        // kid recorded twice (second overwriting the first mid-flight).
        if (readState().sending || readState().isRecordingAudio) return
        val duration = readState().audioDurationSec

        scope.launch {
            updateState { it.copy(sending = true, isError = false, resultText = "", isRecordingAudio = true, audioBase64 = null) }

            // PRIVACY FLOW (owner's request): a new recording must be the ONLY
            // audio that exists anywhere.
            // v1.23.32 (audit H-08): the old pre-send sweep (delete the local
            // latest_audio + every previous cloud doc) ran BEFORE the signal
            // was even sent — a failed send or an offline kid then destroyed
            // the ONLY copy of the last recording. Now: the local file is
            // replaced atomically by OwnerMediaStore.saveAudio when the new
            // audio actually ARRIVES, and the cloud sweep runs only after the
            // send SUCCEEDS (see onSuccess below). The temp playback cache is
            // derived data — safe to drop here.
            runCatching { java.io.File(app.cacheDir, "temp_playback.3gp").delete() }

            // v1.23.77 (deep-audit D-11): freeze the request's target — the
            // send window is up to 10 s, and a picker switch inside it must
            // not attach the OLD phone's observers (or sweep its cloud docs)
            // under the NEW selection. The reports lane's requestTarget
            // pattern (SenderReportsController), ported: the switch already
            // cleared the state via handleTargetSwitch; a mismatched target
            // here only clears the busy flags and stops.
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Record Audio",
                    // The duration is parsed by the receiver (SignalHandler).
                    message = "Recording ${duration}s of ambient audio",
                    type = SignalType.record_audio,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isRecordingAudio = false) }
                    return@launch
                }
                updateState { it.copy(sending = false, resultText = "Signal sent. Waiting ${duration}s for audio to be recorded..." + unlinkedTargetNote()) }
                // v1.23.32 (audit H-08): the old-doc cloud sweep moved here —
                // the send succeeded, the new doc exists and is excluded, so
                // only genuinely OLD audio docs go; a FAILED send destroys
                // nothing.
                // v1.23.50 (snapshot audit SN-N3): observers first, sweep
                // concurrently — same reordering as the snapshot path
                // (clearPreviousAudio's query is bounded now too).
                observeAudioResult(signalId, duration)
                scope.launch {
                    runCatching {
                        app.firestoreRepository.clearPreviousAudio(
                            requestTarget, excludeSignalId = signalId
                        )
                    }
                }
            }.onFailure { t ->
                if (readState().targetDeviceId != requestTarget) {
                    // v1.23.77 (deep-audit D-11): the picker moved mid-send —
                    // the switch already cleared the flags; no stale failure
                    // text under the NEW selection.
                    updateState { it.copy(sending = false, isRecordingAudio = false) }
                    return@launch
                }
                updateState { it.copy(sending = false, isError = true, isRecordingAudio = false, resultText = "Failed to send signal: ${t.message}") }
            }
        }
    }

    fun startCameraSnapshot() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard — same double-send class as
        // startAudioRecording; also stops a re-tap's clearPrevious* sweep
        // from stranding the first attempt's late-uploaded photos.
        if (readState().sending || readState().isTakingSnapshot) return

        scope.launch {
            updateState { it.copy(sending = true, isError = false, resultText = "", isTakingSnapshot = true, frontImageBase64 = null, backImageBase64 = null, frontPhotoMeta = null, backPhotoMeta = null) }
            // PRIVACY: only the LATEST photos may exist.
            // v1.23.32 (audit H-08): local clearPhotos removed (saveFront /
            // saveBack atomically REPLACE the fixed-name files when the new
            // photos actually arrive) and the cloud sweep moved to the
            // send-success path — a failed send no longer destroys the only
            // copy of the last snapshot.
            // v1.23.77 (deep-audit D-11): frozen request target — see the
            // audio twin above (the reports lane's requestTarget pattern).
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Snapshot",
                    message = "Taking stealth photos",
                    type = SignalType.snapshot,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            
            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isTakingSnapshot = false) }
                    return@launch
                }
                updateState { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for photos..." + unlinkedTargetNote(),
                ) }
                // v1.23.50 (snapshot audit SN-N3): the result observers attach
                // FIRST — the old order ran the privacy sweep (a Firestore
                // query that can park for its full 8 s bound, or longer on a
                // slow link) BEFORE observeSnapshotResult in this same
                // coroutine, delaying (and on a stalled channel, blocking)
                // the very listeners this capture exists to feed. The sweep
                // is best-effort privacy cleanup that EXCLUDES the live doc
                // (H-08), so it can safely run concurrently off the critical
                // path; the next capture's sweep and the 26 h TTL cron still
                // clean up anything it misses.
                // v1.23.85: the observers + the HD watcher now carry the
                // FROZEN request target — every save lands in THAT kid
                // device's own photo slot (the per-device vault round:
                // "device change korle photo delete hoya jay").
                observeSnapshotResult(signalId, requestTarget)
                // v1.23.83 (the full-resolution photo round): arm the HD
                // watcher when the target kid speaks the HD lane (its
                // version gates the whole feature — an old kid never
                // writes refs and the watcher would be a dead listener).
                val kidVersion = readState().devices
                    .firstOrNull { it.deviceId == requestTarget }?.appVersion
                hdFollowExpected = PhotoUploadPlanner.kidSupportsHdPhotos(kidVersion)
                if (hdFollowExpected) startHdWatcher(signalId, requestTarget)
                scope.launch {
                    runCatching {
                        app.firestoreRepository.clearPreviousImages(
                            requestTarget, excludeSignalId = signalId
                        )
                    }
                }
            }.onFailure { t ->
                if (readState().targetDeviceId != requestTarget) {
                    // v1.23.77 (deep-audit D-11): picker moved mid-send — the
                    // switch already cleared the flags; skip the stale failure
                    // text under the NEW selection.
                    updateState { it.copy(sending = false, isTakingSnapshot = false) }
                    return@launch
                }
                updateState { it.copy(sending = false, isError = true, isTakingSnapshot = false, resultText = "Failed to send signal: ${t.message}") }
            }
        }
    }

    private fun observeSnapshotResult(signalId: String, deviceForSave: String) {
        // v1.19.7 REWRITE — the old observer killed itself (AND wiped the
        // cloud copy) the moment the FIRST photo arrived. Since v1.19.3
        // the kid uploads front and back as TWO SEPARATE writes (front
        // first since v1.23.5, back seconds later), so the second photo
        // landed after the owner had already stopped listening — captured
        // fine, uploaded fine, and silently thrown away. THIS observer:
        //   - shows each photo PROGRESSIVELY as it lands,
        //   - keeps listening until the kid's photoSetComplete marker
        //     (new kids), or BOTH photos are seen, or a one-shot grace
        //     timer expires ~30 s after the first photo (old kids never
        //     write the marker), or the 90 s ceiling / a failure status
        //     ends the wait,
        //   - only THEN wipes the cloud copy, and
        //   - says plainly when the front (or back) photo never came,
        //     with the kid's own diagnostic reason when it has one.
        val gate = newGate()
        snapshotGate?.cancel() // a re-tap instantly retires the old attempt
        snapshotGate = gate
        activeSnapshotSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val graceStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        // v1.23.44 (trio audit SN-1): the per-lens latches moved from the
        // collect coroutine to the observer's scope and became atomics —
        // the ceiling ladder's last-chance reads now share them with the
        // LIVE listener (the screenshot path's `deliver` pattern).
        val frontSaved = java.util.concurrent.atomic.AtomicBoolean(false)
        val backSaved = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeSnapshotSignalId != signalId

        fun finish(text: String?, error: Boolean, wipe: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            updateState { it.copy(isTakingSnapshot = false, isError = error) }
            if (text != null) updateState { it.copy(resultText = text) }
            if (wipe) wipeCloudPayload {
                app.firestoreRepository.clearSignalImageFields(signalId)
            }
            gate.cancel()
        }

        /**
         * v1.23.78 (the "full network but the relay refused the photo
         * upload" field round): the honest tail for ONE missing lens.
         * v1.23.74 covered only the slow-link timeout; the relay's
         * refusal tokens (kid v1.23.78+ appends them to the per-lens
         * reasons) now each get their truthful, actionable line instead
         * of the old camera-failure guess.
         */
        fun lensMissTail(err: String?, isFront: Boolean): String = when {
            err == null ->
                if (isFront) {
                    " — the receiver phone's front camera failed, is blocked by its ROM, or it has none."
                } else "."
            err.endsWith("_upload_timeout") ->
                " — the receiver phone's internet was too slow to upload it."
            err.endsWith("_rate_limited") ->
                " — the relay's rate limit refused it; wait 2–3 minutes and try again."
            err.endsWith("_gone") ->
                " — the command's cloud copy was cleaned up before it arrived."
            err.endsWith("_too_large") ->
                " — the photo was too large for the relay; update the app on that phone."
            err.endsWith("_app_check") ->
                " — the relay's integrity check refused it; open the app once on that phone."
            err.endsWith("_auth") ->
                " — that phone's session with the relay was refused; open the app once on it."
            else ->
                if (isFront) {
                    " — the receiver phone's front camera failed, is blocked by its ROM, or it has none."
                } else "."
        }

        /** Honest summary incl. the kid's per-lens diagnostic (v1.19.7). */
        fun missingPhotoNote(frontError: String?, backError: String?): String {
            val haveFront = readState().frontImageBase64 != null
            val haveBack = readState().backImageBase64 != null
            val sb = StringBuilder()
            if (haveFront || haveBack) {
                sb.append("Photos received — saved on this phone (cloud copy deleted)." + hdFollowNote())
            }
            if (!haveFront) {
                sb.append("\n⚠ Front camera photo did not arrive")
                frontError?.let { sb.append(" (").append(it).append(")") }
                sb.append(lensMissTail(frontError, isFront = true))
            }
            if (!haveBack) {
                sb.append("\n⚠ Back camera photo did not arrive")
                backError?.let { sb.append(" (").append(it).append(")") }
                sb.append(lensMissTail(backError, isFront = false))
            }
            return sb.toString()
        }

        /**
         * v1.23.44 (SN-1): the photo body — preserving the exact collect
         * semantics: the per-lens latches, the sniffed decode, the CHECKED
         * save, the both-photos finish, the old-kid grace start, and the
         * undecodable-payload honest branch. Declared BEFORE its callers
         * (the LIVE listener right below, the ceiling ladder further down)
         * — Kotlin local functions resolve textually.
         */
        suspend fun deliverPhotos(front: String?, back: String?): Boolean {
            // v1.23.51 (SNR-1): the re-entry guard. This body is shared by
            // FOUR call sites — the live images listener, the completion
            // marker's drain read, the grace timer's last-chance read and
            // the 90 s ceiling / nudge ladder — and every doc change
            // re-emits the WHOLE images map (the kid's photoSetComplete
            // marker write re-emits map(front, null) right after the
            // front photo latched). The old body folded "nothing new
            // arrived" into the same else branch as "a payload could not
            // be decoded", so a single-lens failure finalized the owner's
            // screen with the FALSE "Photos received but could not be
            // decoded" ~2 s after the front photo had decoded, saved and
            // displayed FINE — and cancelled the gate before the honest
            // per-lens verdict (photoSetComplete + back_capture_failed)
            // could land. Nothing-new is now a silent no-op (returns
            // false) and the caller keeps its own honest ladder; the
            // decode-failure branch below is only reachable when a NEW
            // payload genuinely failed to decode.
            if (!hasNewPhotoLens(front, back, frontSaved.get(), backSaved.get())) return false
            // OWNER PRIVACY: decode (encrypted or legacy-plain), keep ONE
            // local copy on THIS phone, then wipe the cloud copy at the
            // end of the set (see finish()).
            // v1.21.5 (audit N4/N5): the SAVE result is now checked — a
            // disk-full moment previously still wiped the cloud copy of
            // the only remaining version (shown once from memory, then
            // permanently lost).
            var frontBytes: ByteArray? = null
            var backBytes: ByteArray? = null
            var saveFailed = false
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                if (!frontSaved.get()) front?.let { raw ->
                    // v1.23.33 (audit M-11): sniff before save — junk
                    // must not become the "latest photo" and wipe the
                    // cloud copy (falls through to the honest
                    // "could not be decoded" branch below).
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { f ->
                        // v1.23.85: the save lands in the CAPTURING kid
                        // device's own slot (the per-device vault).
                        if (OwnerMediaStore.saveFront(app, deviceForSave, f)) {
                            frontBytes = f
                            frontSaved.set(true)
                        } else saveFailed = true
                    }
                }
                if (!backSaved.get()) back?.let { raw ->
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { b ->
                        if (OwnerMediaStore.saveBack(app, deviceForSave, b)) {
                            backBytes = b
                            backSaved.set(true)
                        } else saveFailed = true
                    }
                }
            }
            if (saveFailed) {
                finish(
                    "Photos received, but could NOT be saved on this phone " +
                        "(storage full?) — the cloud copy was KEPT. Free up " +
                        "space and try again.",
                    error = true, wipe = false,
                )
                return true
            }
            if (frontBytes != null || backBytes != null) {
                updateState { it.copy(
                    frontImageBase64 = (frontBytes?.let { toPlainBase64(it) })
                        ?: readState().frontImageBase64,
                    backImageBase64 = (backBytes?.let { toPlainBase64(it) })
                        ?: readState().backImageBase64,
                    // v1.23.87: the honest per-lens size line — the preview
                    // lane's own bytes (isHd=false; the HD pull swaps it
                    // later when its copy lands).
                    frontPhotoMeta = frontBytes?.let { b -> photoMetaOf(b, isHd = false) }
                        ?: readState().frontPhotoMeta,
                    backPhotoMeta = backBytes?.let { b -> photoMetaOf(b, isHd = false) }
                        ?: readState().backPhotoMeta,
                    isTakingSnapshot = false,
                ) }
                val haveFront = readState().frontImageBase64 != null
                val haveBack = readState().backImageBase64 != null
                if (haveFront && haveBack) {
                    finish(
                        "Both photos received — saved on this phone (cloud copy deleted)." +
                            hdFollowNote(),
                        error = false, wipe = true,
                    )
                } else {
                    updateState { it.copy(
                        resultText = "Photo received — waiting for the other camera..."
                    ) }
                    // OLD kid apps (≤ v1.19.6) never write the completion
                    // marker: start a one-shot grace timer on the first
                    // photo and finalize with whatever arrived.
                    if (graceStarted.compareAndSet(false, true)) {
                        scope.launch(gate) {
                            kotlinx.coroutines.delay(PHOTO_GRACE_MS)
                            // v1.23.50 (snapshot audit SN-N2): LAST-CHANCE
                            // READ before the grace finalizes — the exact
                            // pattern the completion-marker path (F-33) and
                            // the 90 s ceiling ladder (SN-1) already use. The
                            // missing photo may have LANDED while this timer
                            // was running but the (starved) images listener
                            // never fired; finalizing now would wipe the
                            // cloud copy and orphan it. One bounded read; if
                            // the photo (or the kid's completion marker) is
                            // on the doc, deliver it instead of declaring it
                            // missing. Re-delivering an already-shown photo
                            // is a no-op the per-lens latches absorb.
                            if (finished.get() || stale()) return@launch
                            val last = runCatching {
                                readResultOnceResilient(signalId, 5_000L)
                            }.getOrNull()
                            if (finished.get() || stale()) return@launch
                            val lateFront = last?.frontImageBase64
                            val lateBack = last?.backImageBase64
                            if (lateFront != null || lateBack != null) {
                                // v1.23.51 (SNR-1): NO unconditional early
                                // return — a no-op deliverPhotos (both
                                // lenses already latched, the missing lens
                                // never came) must FALL THROUGH to the
                                // honest verdicts below, not exit silently
                                // and leave the attempt unfinished.
                                deliverPhotos(lateFront, lateBack)
                                if (finished.get()) return@launch
                            }
                            if (last?.photoSetComplete == true) {
                                finish(
                                    missingPhotoNote(last.frontPhotoError, last.backPhotoError),
                                    error = false, wipe = true,
                                )
                                return@launch
                            }
                            finish(missingPhotoNote(null, null), error = false, wipe = true)
                        }
                    }
                }
            } else {
                // v1.23.51 (SNR-1): reachable ONLY when a NEW payload was
                // present and none of the new payloads decoded — the
                // honest decode-failure verdict this branch always
                // claimed to be. (The re-entry no-op shape returned at
                // the top of the function.)
                // v1.21.5 (audit N4): do NOT wipe. The cloud copy is
                // the ONLY version; the usual cause is a transient key
                // gap (already retried inside decodePayloadWithKeyRetry)
                // and the next capture's clearPrevious* sweep cleans the
                // field anyway once this owner is done with it.
                finish(
                    "Photos received but could not be decoded — the cloud " +
                        "copy was KEPT; try again in a moment.",
                    error = true, wipe = false,
                )
            }
            return true
        }

        // Photos — progressive display; the listener stays alive for the
        // second photo instead of dying on the first.
        //
        // v1.23.44 (trio audit SN-1): the decode/save/display body lives in
        // [deliverPhotos] above — shared verbatim by the LIVE listener and
        // the ceiling ladder's last-chance reads, so a starved watch stream
        // is no longer the only road to an uploaded photo (the screenshot
        // path's `deliver` pattern).
        scope.launch(gate) {
            app.firestoreRepository.observeSignalImages(signalId).collect { images ->
                if (stale()) return@collect
                deliverPhotos(images["front"], images["back"])
            }
        }
        // v1.19.7: the kid's photoSetComplete marker — the set is final.
        scope.launch(gate) {
            app.firestoreRepository.observePhotoCompletion(signalId).collect { c ->
                if (c?.complete == true) {
                    // Let the images listener drain its final photo
                    // snapshot first (the kid writes this marker AFTER both
                    // photo writes; listener delivery order is not
                    // guaranteed).
                    kotlinx.coroutines.delay(2_500L)
                    // v1.23.47 (full-project audit F-33): the drain window
                    // was a GUESS — a second photo whose snapshot arrived
                    // more than 2.5 s behind the marker (cold cloud, a slow
                    // watch stream) was WIPED before the images listener
                    // ever saw it, and the owner got the first photo plus a
                    // "missing" note. One bounded last-chance read (the
                    // SN-1 field set) delivers whatever is still sitting on
                    // the doc — re-delivering an already-shown photo is a
                    // no-op the ceiling ladder has always tolerated — and
                    // THEN the wipe runs.
                    runCatching {
                        readResultOnceResilient(signalId, 5_000L)
                    }.getOrNull()?.let { last ->
                        if (!last.frontImageBase64.isNullOrBlank() ||
                            !last.backImageBase64.isNullOrBlank()
                        ) {
                            deliverPhotos(last.frontImageBase64, last.backImageBase64)
                        }
                    }
                    finish(missingPhotoNote(c.frontError, c.backError), error = false, wipe = true)
                }
            }
        }
        scope.launch(gate) {
            // v1.17.4: read the doc's failReason too (v1.6.1 did this for
            // screenshots/audio but photos kept one generic guess) — the kid
            // has written precise reasons for a while (camera_busy,
            // camera_permission_missing, camera_capture_failed ...).
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        finish(photoFailureText(reason), error = true, wipe = false)
                    }
                }
        }
        // v1.19.3: hard ceiling — if the receiver never answers at all
        // (phone dead / app killed / completely offline / silent upload
        // death), stop waiting with a clear message instead of an endless
        // "TAKING PHOTOS..." timer. Mirrors the screenshot ceiling.
        //
        // v1.23.44 (trio audit SN-1): the ceiling now runs the SAME
        // LAST-CHANCE LADDER the screenshot ceiling got in v1.23.37+40 —
        // only the screenshot path had it. The field shape (2026-11-09/10):
        // the frozen-ROM kid (CLK-LX2 clock: pushes 2-6 MINUTES late) had
        // the 90 s verdict fire while it was still waking — the kid then
        // captured and uploaded, but this listener had already retired,
        // and the NEXT snapshot's clearPreviousImages sweep deleted those
        // photos (privacy design). The owner saw "failed" while the kid
        // had actually worked. Ladder: (a) one bounded one-shot doc read
        // (starved watch), (b) a Firestore channel kick + one more read
        // (fully-stalled channel), (c) wake_nudge rounds; the observers
        // above stay attached, so the photos appear the moment it wakes.
        scope.launch(gate) {
            // v1.23.77 (deep-audit D-11): bind this ladder's target ONCE —
            // the nudge rounds used to re-read readState().targetDeviceId at
            // fire time, so a picker switch that raced a round (gate cancel
            // lands at the next suspension point, the send runs before it)
            // pushed the OLD capture's wake nudge at the NEWLY picked phone.
            // Every push of this ladder now uses the captured value.
            val ladderTarget = readState().targetDeviceId
            kotlinx.coroutines.delay(PHOTO_WAIT_TIMEOUT_MS)
            if (finished.get() || stale()) return@launch
            var once = runCatching {
                readResultOnceResilient(signalId)
            }.getOrNull()
            var front = once?.frontImageBase64
            var back = once?.backImageBase64
            if (front == null && back == null) {
                Log.w(
                    "CaptureCtrl",
                    "photo ceiling fired with nothing heard — " +
                        "last-chance read + Firestore channel kick"
                )
                runCatching { RealtimeSignaling.kickChannel() }
                    .onFailure {
                        Log.w("CaptureCtrl", "last-chance kick failed: ${it.message}")
                    }
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                front = once?.frontImageBase64
                back = once?.backImageBase64
            }
            if (front != null || back != null) {
                // v1.23.51 (SNR-1): same no-op rule as the grace timer —
                // keep this ladder's honest status / marker checks and
                // nudge rounds unless the delivery actually finished it.
                deliverPhotos(front, back)
                if (finished.get()) return@launch
            }
            val st = once?.status?.lowercase()
            if (st == SignalStatus.failed.name || st == SignalStatus.expired.name) {
                finish(photoFailureText(once?.failReason), error = true, wipe = false)
                return@launch
            }
            if (once?.photoSetComplete == true) {
                // The kid finished the set with honest per-lens errors and
                // no (further) photos — the starved watch missed the marker
                // AND the per-lens verdicts.
                finish(
                    missingPhotoNote(once?.frontPhotoError, once?.backPhotoError),
                    error = false, wipe = true,
                )
                return@launch
            }
            var nudges = 0
            while (nudges < FileTransfer.NUDGE_MAX_SENDS) {
                nudges++
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Wake nudge",
                            message = "nudge",
                            type = SignalType.wake_nudge,
                            targetDeviceId = ladderTarget,
                        )
                    }
                }
                if (!finished.get() && !stale()) {
                    updateState { it.copy(
                        resultText = "Still waking the other phone — fresh wake push " +
                            "$nudges/${FileTransfer.NUDGE_MAX_SENDS} sent (a deeply frozen " +
                            "phone can take a few minutes; the photos appear the " +
                            "moment it wakes)…",
                    ) }
                }
                kotlinx.coroutines.delay(FileTransfer.NUDGE_INTERVAL_MS)
                if (finished.get() || stale()) return@launch
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                front = once?.frontImageBase64
                back = once?.backImageBase64
                if (front != null || back != null) {
                    // v1.23.51 (SNR-1): same no-op rule — one new lens
                    // delivered but the set incomplete means KEEP
                    // watching (the next round may bring the other lens);
                    // a finished attempt exits here.
                    deliverPhotos(front, back)
                    if (finished.get()) return@launch
                }
                val stNudge = once?.status?.lowercase()
                if (stNudge == SignalStatus.failed.name ||
                    stNudge == SignalStatus.expired.name
                ) {
                    finish(photoFailureText(once?.failReason), error = true, wipe = false)
                    return@launch
                }
                if (once?.photoSetComplete == true) {
                    finish(
                        missingPhotoNote(once?.frontPhotoError, once?.backPhotoError),
                        error = false, wipe = true,
                    )
                    return@launch
                }
            }
            // v1.23.51 (SNR-1): state-aware final verdict. If ANY photo
            // latched during this attempt (slow lens, starved listener —
            // a ladder above delivered it but the set never completed),
            // the honest close-out is the per-lens summary + wipe, NEVER
            // "No photos arrived": that text is reserved for the kid that
            // truly stayed silent.
            if (readState().frontImageBase64 != null || readState().backImageBase64 != null) {
                finish(missingPhotoNote(null, null), error = false, wipe = true)
                return@launch
            }
            // v1.23.93: total silence — before the generic guess, read the
            // target's heartbeat. A STALE lastSeen means the phone was
            // already frozen/dead before the photo command — the exact
            // "gol meler por sob bondho" cascade the owner field-reported
            // (photo fail -> audio fail -> screenshot fail -> total
            // blackout, cleared only by the reinstall's process restart).
            val liveness = silenceLivenessLine()
            finish(
                "No photos arrived — the phone stayed silent through " +
                    "${FileTransfer.NUDGE_MAX_SENDS} wake pushes. " +
                    (liveness ?: "It may be offline or force-closed, or its " +
                        "battery manager is freezing it (Huawei/EMUI: Battery → " +
                        "App launch → this app → Manage manually, all three " +
                        "toggles on). Try again."),
                error = true, wipe = false,
            )
        }
    }

    // =====================================================================
    // v1.23.83 (the full-resolution photo round) — THE OWNER'S HD
    // WATCHER + PULL LANE.
    //
    // THE ARCHITECTURE: the kid's camera produces a full-sensor JPEG
    // (3-5 MB) that can NEVER fit the Firestore command doc (1 MiB, two
    // lenses + fields). It rides the Worker's R2 media lane instead, and
    // the doc only ever carries the ~60-char ref key — written AFTER the
    // preview set + marker, because a slow uplink needs minutes for it.
    // So the owner's capture session (previews, marker, wipe, finish
    // texts) stays byte-identical to v1.23.82, and THIS watcher — on the
    // app scope, NOT the session gate — is what turns the ref into a
    // saved full-resolution photo:
    //   1. it observes the doc's ref fields for up to
    //      [PhotoUploadPlanner.HD_OWNER_WATCH_MS] (the kid's worst-case
    //      ladder) and survives the session's finish + the owner leaving
    //      the screen;
    //   2. on a ref it pulls the enc3 envelope from /api/media/get (the
    //      owner-role session may read anywhere — MediaLaneClient),
    //      decodes with the key-retry discipline, sniffs the magic
    //      numbers (the M-11 rule), uprights it with the rotation the
    //      kid baked into the KEY (rotation 0 keeps the ORIGINAL bytes
    //      verbatim — zero generational loss), and CHECKED-saves it over
    //      the preview copy in OwnerMediaStore;
    //   3. PRIVACY: the moment this phone owns the local copy the R2
    //      object is deleted (the N4/N5 checked-save-then-wipe contract,
    //      extended to the R2 lane);
    //   4. the on-screen photo swaps to the HD copy ONLY while this
    //      capture still owns the media slots ([hdOwnerSignalId]) — a
    //      newer capture or a picker switch retired the watcher first,
    //      so a late old HD copy can never clobber newer photos.
    // The reopen-recovery twin of this lane lives in
    // [recoverPendingCaptureResults] (the app was CLOSED when the HD
    // upload finished — the refs + R2 objects outlive the session).
    // =====================================================================

    /**
     * Arm the HD watcher for [signalId]. Cancels any previous watcher
     * (a newer capture owns the HD slots now — the L-17/privacy rule).
     * v1.23.85: [deviceForSave] is the capture's FROZEN request target —
     * each pulled HD copy saves into THAT kid device's own photo slot
     * (the per-device vault), so a late copy can never write over
     * another phone's photos even on disk.
     */
    private fun startHdWatcher(signalId: String, deviceForSave: String) {
        hdWatchJob?.cancel()
        hdOwnerSignalId.set(signalId)
        hdWatchJob = app.appScope.launch {
            val frontDone = AtomicBoolean(false)
            val backDone = AtomicBoolean(false)
            withTimeoutOrNull(PhotoUploadPlanner.HD_OWNER_WATCH_MS) {
                runCatching {
                    app.firestoreRepository.observeSignalImageRefs(signalId).collect { refs ->
                        if (frontDone.get() && backDone.get()) {
                            // Both lenses resolved — retire the listener
                            // early instead of parking it for the ceiling.
                            hdWatchJob?.cancel()
                            return@collect
                        }
                        refs["frontRef"]?.takeIf { !frontDone.get() }?.let {
                            pullHdCopy(signalId, it, "front", frontDone, deviceForSave)
                        }
                        refs["backRef"]?.takeIf { !backDone.get() }?.let {
                            pullHdCopy(signalId, it, "back", backDone, deviceForSave)
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w("CaptureCtrl", "HD watcher stream failed: ${it.message}")
                }
            }
            Log.i(
                "CaptureCtrl",
                "HD watcher retired for $signalId " +
                    "(front=${frontDone.get()}, back=${backDone.get()})"
            )
            // v1.23.85 (the "kintu bole je ashse" honesty round): the
            // ceiling expired with a lens still missing — the owner was
            // PROMISED "full-resolution copies upload in the background",
            // and the old retire was a silent log line, so the missing
            // copy read as still-coming forever. Say the honest verdict
            // instead — but ONLY while this capture still owns the slots
            // and the screen is quiet (a newer capture, a target switch or
            // an in-flight attempt owns the result line now).
            if (hdOwnerSignalId.get() == signalId &&
                (!frontDone.get() || !backDone.get())
            ) {
                val s = readState()
                val quiet = !s.sending && !s.isTakingSnapshot &&
                    !s.isTakingScreenshot && !s.isRecordingAudio
                if (quiet) {
                    val missing = listOfNotNull(
                        if (!frontDone.get()) "front" else null,
                        if (!backDone.get()) "back" else null,
                    )
                    val plural = missing.size > 1
                    updateState {
                        it.copy(
                            resultText = "The full-resolution ${missing.joinToString(" and ")} " +
                                "photo${if (plural) "s" else ""} could not be uploaded — that " +
                                "phone's internet was too slow or dropped. The " +
                                "standard-resolution cop${if (plural) "ies" else "y"} " +
                                "stay${if (plural) "" else "s"} saved."
                        )
                    }
                }
            }
        }
    }

    /**
     * Pull, upright, CHECKED-save and cloud-wipe ONE lens's HD copy.
     * [latch] latches ONLY on a successful decode+save path — a failed
     * pull (missing object / decode failure) leaves it open so the next
     * doc change (typically the OTHER lens's ref write) retries honestly.
     * v1.23.85: [deviceForSave] targets the capturing kid device's own
     * photo slot (the per-device vault).
     */
    private suspend fun pullHdCopy(
        signalId: String,
        key: String,
        lens: String,
        latch: AtomicBoolean,
        deviceForSave: String,
    ) {
        Log.i("CaptureCtrl", "HD $lens copy announced — pulling from the media lane")
        val envelope = MediaLaneClient.get(app, key) ?: run {
            Log.w(
                "CaptureCtrl",
                "HD $lens pull failed (missing/unreadable) — retrying on the next doc change"
            )
            return
        }
        val bytes = decodePayloadWithKeyRetry(envelope)?.takeIf { plausibleImageBytes(it) } ?: run {
            Log.w("CaptureCtrl", "HD $lens decode failed — retrying on the next doc change")
            return
        }
        latch.set(true)
        // Upright for display+save: rotation 0 keeps the ORIGINAL camera
        // bytes verbatim (zero re-encode — the maximum quality the owner
        // asked for); a rotated sensor gets ONE quality-98 re-encode of
        // the same resolution (visually lossless, upright in every
        // gallery — the original JPEG's EXIF is not honored uniformly).
        val rotation = (PhotoUploadPlanner.hdRotationFromKey(key) ?: 0) % 360
        val upright = if (rotation != 0) rotateImageBytes(bytes, rotation) ?: bytes else bytes
        val saved = if (lens == "front") OwnerMediaStore.saveFront(app, deviceForSave, upright)
        else OwnerMediaStore.saveBack(app, deviceForSave, upright)
        if (!saved) {
            Log.w("CaptureCtrl", "HD $lens could not be saved locally — the preview copy stays")
            return
        }
        // PRIVACY: this phone now owns the only local HD copy — the cloud
        // object goes away right here (checked-save-then-wipe, the N4/N5
        // contract on the R2 lane).
        runCatching { MediaLaneClient.delete(app, key) }
            .onFailure { Log.w("CaptureCtrl", "HD $lens cloud delete failed: ${it.message}") }
        if (hdOwnerSignalId.get() != signalId) return // a newer capture owns the slots
        val isFront = lens == "front"
        updateState { s ->
            val quiet = s.isTakingSnapshot ||
                (!s.sending && !s.isTakingScreenshot && !s.isRecordingAudio)
            val note = if (quiet) {
                "Full-resolution ${if (isFront) "front" else "back"} photo received — " +
                    "saved on this phone (cloud copy deleted)."
            } else {
                null
            }
            // v1.23.87: the HD swap carries its own size line — the owner
            // SEES "4608×3456 • 3.7 MB — HD copy" the moment the full-res
            // photo replaces the preview (the answer to "eto soto kno"
            // printed under the photo itself).
            val swappedMeta = photoMetaOf(upright, isHd = true)
            val swapped = if (isFront) {
                s.copy(
                    frontImageBase64 = toPlainBase64(upright),
                    frontPhotoMeta = swappedMeta,
                )
            } else {
                s.copy(
                    backImageBase64 = toPlainBase64(upright),
                    backPhotoMeta = swappedMeta,
                )
            }
            if (note != null) swapped.copy(resultText = note) else swapped
        }
    }

    /**
     * v1.23.83 — ONE upright re-encode at quality 98 (visually lossless;
     * the resolution NEVER changes). Null on any failure — the caller
     * falls back to the original bytes (better sideways than gone).
     */
    private fun rotateImageBytes(bytes: ByteArray, rotationDegrees: Int): ByteArray? = try {
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val m = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = runCatching {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }.getOrNull()
        if (rotated == null) {
            bmp.recycle()
            return null
        }
        if (rotated !== bmp) bmp.recycle()
        val bos = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, 98, bos)
        rotated.recycle()
        bos.toByteArray()
    } catch (t: Throwable) {
        Log.w("CaptureCtrl", "HD upright rotate failed: ${t.message}")
        null
    }

    /**
     * v1.23.87 (the "high resolution er photo eto soto keno" round): the
     * honest size/dimension line for one photo's raw bytes — a bounds-only
     * decode (zero pixel memory) feeding [PhotoMeta]. Null when the bytes
     * do not decode (the caller keeps the previous line). Runs wherever a
     * photo swap already touches the state, on the same dispatcher.
     */
    private fun photoMetaOf(bytes: ByteArray, isHd: Boolean): PhotoMeta? = runCatching {
        val opts = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return@runCatching null
        PhotoMeta(
            width = opts.outWidth,
            height = opts.outHeight,
            bytes = bytes.size,
            isHd = isHd || maxOf(opts.outWidth, opts.outHeight) >= PhotoMeta.HD_INFER_MIN_PX,
        )
    }.getOrNull()

    /**
     * v1.23.83 — the honest HD follow-up note for a finished preview set
     * (empty when the target kid does not speak the HD lane): the
     * full-resolution copies are still uploading on the other phone and
     * replace the saved photos automatically.
     */
    private fun hdFollowNote(): String = if (hdFollowExpected) {
        "\nFull-resolution copies upload in the background and replace the " +
            "saved photos automatically (a slow internet on that phone can take a few minutes)."
    } else {
        ""
    }

    /**
     * v1.23.93 (the "gol meler por sob bondho" round) — the LIVENESS LINE
     * for a TOTAL-silence verdict. Before finalizing "the phone stayed
     * silent", read the target's lastSeen heartbeat (bounded direct peek,
     * then the read-bridge — the same shape the connection check uses) and
     * let [silenceLivenessSuffix] turn a STALE heartbeat into the precise
     * diagnosis: the phone was already dead BEFORE the command, so opening
     * the app there (or fixing its battery settings) is the cure — not
     * another retry. A fresh heartbeat returns null and the caller keeps
     * its existing generic verdict (a live phone with a dead capture lane
     * is a different class).
     */
    private suspend fun silenceLivenessLine(): String? {
        val target = readState().targetDeviceId
        if (target.isBlank()) return null
        val doc = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                app.firestoreRepository.peekDeviceStatus(target)
            } ?: com.signal.receiver.firebase.ReadBridgeClient
                .getDevice(app, target)
        }.getOrNull() ?: return null
        val lastSeen = (doc["lastSeen"] as? Number)?.toLong() ?: return null
        return silenceLivenessSuffix(lastSeen, System.currentTimeMillis())
    }

    /** Send the remote SCREENSHOT command and watch for the result. */
    fun startScreenshot() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (readState().sending || readState().isTakingScreenshot) return

        scope.launch {
            updateState { it.copy(
                sending = true, isError = false, resultText = "",
                isTakingScreenshot = true, screenshotBase64 = null,
            ) }
            // PRIVACY: only the LATEST screenshot may exist.
            // v1.23.32 (audit H-08): same relocation as the snapshot flow —
            // saveScreenshot atomically replaces the local file on arrival;
            // the old-doc cloud sweep runs after the send succeeds.
            // v1.23.77 (deep-audit D-11): frozen request target — see the
            // audio twin above (the reports lane's requestTarget pattern).
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Screenshot",
                    message = "Capturing the screen",
                    type = SignalType.screenshot,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isTakingScreenshot = false) }
                    return@launch
                }
                updateState { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for screenshot..." + unlinkedTargetNote(),
                ) }
                // v1.23.50 (snapshot audit SN-N3): observers first, sweep
                // concurrently — same reordering as the snapshot path above
                // (the sweep is bounded but still off the critical path).
                observeScreenshotResult(signalId)
                scope.launch {
                    runCatching {
                        app.firestoreRepository.clearPreviousImages(
                            requestTarget, excludeSignalId = signalId
                        )
                    }
                }
            }.onFailure { t ->
                if (readState().targetDeviceId != requestTarget) {
                    // v1.23.77 (deep-audit D-11): picker moved mid-send — the
                    // switch already cleared the flags; skip the stale failure
                    // text under the NEW selection.
                    updateState { it.copy(sending = false, isTakingScreenshot = false) }
                    return@launch
                }
                updateState { it.copy(sending = false, isError = true, isTakingScreenshot = false, resultText = "Failed to send signal: ${t.message}") }
            }
        }
    }

    private fun observeScreenshotResult(signalId: String) {
        // v1.21.4 (audit M9): gate-per-attempt — the snapshot pattern. The
        // old version's 45 s ceiling checked the SHARED isTakingScreenshot
        // flag, so a re-tap while a capture was pending let the OLD timer
        // clobber the NEW attempt with "No screenshot arrived" and (when
        // the flag was false) exit WITHOUT cancelling its gate — the old
        // doc listeners stayed attached until the ViewModel died.
        val gate = newGate()
        screenshotGate?.cancel() // a re-tap instantly retires the old attempt
        screenshotGate = gate
        activeScreenshotSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeScreenshotSignalId != signalId

        fun finish(text: String?, error: Boolean, wipe: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            updateState { it.copy(isTakingScreenshot = false, isError = error) }
            if (text != null) updateState { it.copy(resultText = text) }
            if (wipe) wipeCloudPayload {
                app.firestoreRepository.clearSignalScreenshotField(signalId)
            }
            gate.cancel()
        }

        // v1.23.37 (signals-path stall train): the decode+save+finish body,
        // shared by the LIVE doc listener below and the wait ceiling's
        // last-chance one-shot read — a starved watch stream must not be the
        // only road to an uploaded screenshot.
        suspend fun deliver(base64: String) {
            // Decode (encrypted or legacy-plain), keep ONE local copy
            // on THIS phone, then wipe the cloud copy.
            // v1.21.5 (audit N4/N5): the save result is CHECKED and a
            // decode failure no longer wipes — the cloud copy is the
            // only version, and the usual decode failure is a
            // transient key gap (retried in decodePayloadWithKeyRetry).
            var decoded: ByteArray? = null
            var saveFailed = false
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                // v1.23.33 (audit M-11): sniffed (see
                // plausibleImageBytes) — junk never saves + wipes.
                decoded = decodePayloadWithKeyRetry(base64)
                    ?.takeIf { plausibleImageBytes(it) }
                if (decoded != null &&
                    !OwnerMediaStore.saveScreenshot(app, decoded!!)
                ) saveFailed = true
            }
            val bytes = decoded
            if (bytes != null) {
                updateState { it.copy(
                    screenshotBase64 = toPlainBase64(bytes),
                ) }
                if (saveFailed) {
                    finish(
                        "Screenshot received, but could NOT be saved on " +
                            "this phone (storage full?) — the cloud copy was " +
                            "KEPT. Free up space and try again.",
                        error = true, wipe = false,
                    )
                } else {
                    finish(
                        "Screenshot received — saved on this phone (cloud copy deleted).",
                        error = false, wipe = true,
                    )
                }
            } else {
                finish(
                    "Screenshot received but could not be decoded — the " +
                        "cloud copy was KEPT; try again in a moment.",
                    error = true, wipe = false,
                )
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalScreenshot(signalId).collect { base64 ->
                if (stale()) return@collect
                if (base64 != null) deliver(base64)
            }
        }
        // Watch the signal status so a failure on the receiver (e.g. the
        // accessibility service is turned off there) resets the waiting state
        // and tells the user exactly what went wrong. v1.6.1: the doc's
        // failReason is read too, so the message shows the REAL cause.
        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (stale()) return@collect
                    // v1.23.33 (audit M-12): the photo/audio watchers also
                    // treat `expired` as terminal; this screenshot watcher was
                    // the one drifted copy — an expired screenshot signal
                    // then waited out the full 45 s ceiling instead of
                    // failing fast with the honest reason.
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        finish(screenshotFailureText(reason), error = true, wipe = false)
                    }
                }
        }
        // v1.6.1: hard ceiling — if the receiver never answers at all (phone
        // dead / app killed / completely offline), stop waiting with a clear
        // message instead of an endless "Waiting for screenshot..." spinner.
        // v1.23.37 (signals-path stall train): the ceiling now runs a
        // LAST-CHANCE ladder before declaring the capture lost. The 2026-11-09
        // field shape was "the first screenshot after a long idle arrives
        // fast; every one after never comes" — while in the stall shape the
        // kid HAD captured and uploaded: the owner's Firestore watch stream
        // was silently starved (the mirror of the realtime post-mortem), so
        // the doc listener never fired. (a) one bounded one-shot doc read
        // (5 s) — catches the starved-watch / working-request shape; (b) a
        // channel KICK plus one more bounded read — catches the fully-stalled
        // shape and, either way, leaves THIS phone's Firestore channel fresh
        // for the next command. Only then the honest verdict — now also
        // naming a kid-side failure reason when the doc carries one (a
        // starved listener missed that too).
        scope.launch(gate) {
            // v1.23.77 (deep-audit D-11): bind this ladder's target ONCE —
            // see the photo ceiling's twin above.
            val ladderTarget = readState().targetDeviceId
            kotlinx.coroutines.delay(SCREENSHOT_WAIT_TIMEOUT_MS)
            if (finished.get() || stale()) return@launch
            var once = runCatching {
                readResultOnceResilient(signalId)
            }.getOrNull()
            var b64 = once?.screenshotBase64
            if (b64 == null) {
                Log.w(
                    "CaptureCtrl",
                    "screenshot ceiling fired with nothing heard — " +
                        "last-chance read + Firestore channel kick"
                )
                runCatching { RealtimeSignaling.kickChannel() }
                    .onFailure {
                        Log.w("CaptureCtrl", "last-chance kick failed: ${it.message}")
                    }
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                b64 = once?.screenshotBase64
            }
            if (b64 != null) {
                deliver(b64)
                return@launch
            }
            val st = once?.status?.lowercase()
            if (st == SignalStatus.failed.name || st == SignalStatus.expired.name) {
                finish(
                    screenshotFailureText(once?.failReason),
                    error = true, wipe = false,
                )
                return@launch
            }
            // v1.23.40 WAKE NUDGE LADDER (port of the unshipped v1.23.33
            // post-mortem, riding on the v1.23.37 last-chance ladder): the
            // 45 s ceiling used to end in the verdict below while the
            // frozen-ROM clock (measured on the kid CLK-LX2) can hold the
            // FIRST push for 2-6 MINUTES — the owner's "works after long
            // idle, never the second time" report: the first command
            // cold-starts a DEAD process (instant), the second lands on a
            // FROZEN one (minutes late). Instead of giving up, send fresh
            // wake_nudge pushes (the realtime ladder's one-shot twin — see
            // FileTransfer.NUDGE_*): any push that penetrates wakes the
            // kid, its FCM presence tick runs catch-up, and the ORIGINAL
            // screenshot command dispatches — the observers above are
            // still attached, so the picture shows the moment it lands.
            // No double capture: the nudge carries no command of its own.
            // Each round ALSO does a bounded one-shot read — the
            // starved-watch shape the v1.23.37 ladder caught once can recur
            // on every round (the observer stream can stay starved for
            // minutes on this ROM).
            var nudges = 0
            while (nudges < FileTransfer.NUDGE_MAX_SENDS) {
                nudges++
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Wake nudge",
                            message = "nudge",
                            type = SignalType.wake_nudge,
                            targetDeviceId = ladderTarget,
                        )
                    }
                }
                if (!finished.get() && !stale()) {
                    updateState { it.copy(
                        resultText = "Still waking the other phone — fresh wake push " +
                            "$nudges/${FileTransfer.NUDGE_MAX_SENDS} sent (a deeply frozen " +
                            "phone can take a few minutes; the screenshot appears the " +
                            "moment it wakes)…",
                    ) }
                }
                kotlinx.coroutines.delay(FileTransfer.NUDGE_INTERVAL_MS)
                if (finished.get() || stale()) return@launch
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                b64 = once?.screenshotBase64
                if (b64 != null) {
                    deliver(b64)
                    return@launch
                }
                val stNudge = once?.status?.lowercase()
                if (stNudge == SignalStatus.failed.name ||
                    stNudge == SignalStatus.expired.name
                ) {
                    finish(
                        screenshotFailureText(once?.failReason),
                        error = true, wipe = false,
                    )
                    return@launch
                }
            }
            // v1.23.93: same liveness read as the photo verdict above — a
            // stale heartbeat gets the precise frozen-phone diagnosis.
            val liveness = silenceLivenessLine()
            finish(
                "No screenshot arrived — the phone stayed silent through " +
                    "${FileTransfer.NUDGE_MAX_SENDS} wake pushes. " +
                    (liveness ?: "It may be offline or force-closed, or its " +
                        "battery manager is freezing it (Huawei/EMUI: Battery → " +
                        "App launch → this app → Manage manually, all three " +
                        "toggles on). Try again."),
                error = true, wipe = false,
            )
        }
    }

    private fun observeAudioResult(signalId: String, durationSec: Int) {
        // v1.21.4 (audit M7+M9): gate-per-attempt + a HARD CEILING scaled to
        // the requested duration. Audio was the LAST capture observer with
        // no ceiling at all: a kid phone that never answered (offline /
        // force-closed) left the owner on "RECORDING…" forever — nothing in
        // the pipeline ever writes a terminal status for the never-picked-up
        // case. Ceiling = duration + 60 s upload margin.
        val gate = newGate()
        audioGate?.cancel() // a re-tap instantly retires the old attempt
        audioGate = gate
        activeAudioSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeAudioSignalId != signalId

        fun finish(text: String?, error: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            updateState { it.copy(isRecordingAudio = false, isError = error) }
            if (text != null) updateState { it.copy(resultText = text) }
            gate.cancel()
        }

        /**
         * v1.23.44 (trio audit SN-1): the audio body — shared by the LIVE
         * listener and the ceiling ladder (deliverPhotos' twin; the exact
         * old collect semantics, sniffed decode + checked save).
         */
        suspend fun deliverAudio(base64: String) {
            // OWNER PRIVACY: decode (encrypted or legacy-plain), keep
            // ONE local copy on THIS phone, then wipe the cloud copy.
            // v1.21.5 (audit N5): the save result is CHECKED before
            // the wipe — disk-full no longer destroys the only copy.
            val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                // v1.23.33 (audit M-11): audio sniffed before save.
                decodePayloadWithKeyRetry(base64)?.takeIf { plausibleAudioBytes(it) }
            }
            if (decoded == null) {
                finish(
                    "Audio received but could not be decoded — the cloud " +
                        "copy was KEPT; try again in a moment.",
                    error = true,
                )
                return
            }
            val saved = kotlinx.coroutines.withContext(Dispatchers.IO) {
                OwnerMediaStore.saveAudio(app, decoded)
            }
            updateState { it.copy(
                audioBase64 = toPlainBase64(decoded),
            ) }
            if (saved) {
                finish(
                    "Audio received — saved on this phone (cloud copy deleted).",
                    error = false,
                )
                wipeCloudPayload {
                    app.firestoreRepository.clearSignalAudioField(signalId)
                }
            } else {
                finish(
                    "Audio received, but could NOT be saved on this phone " +
                        "(storage full?) — the cloud copy was KEPT.",
                    error = true,
                )
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalAudio(signalId).collect { base64 ->
                if (stale()) return@collect
                if (base64 != null) deliverAudio(base64)
            }
        }
        scope.launch(gate) {
            // v1.6.1: reason-aware failure text (mic off / overlay off /
            // blocked in background) instead of one generic message.
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (stale()) return@collect
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        finish(audioFailureText(reason), error = true)
                    }
                }
        }
        // v1.21.4 (audit M7): the hard ceiling.
        // v1.23.44 (trio audit SN-1): the same LAST-CHANCE LADDER as the
        // photo (90 s) and screenshot (45 s) ceilings — audio was the only
        // capture observer still without it (see the photo block above
        // for the full field-shape story).
        scope.launch(gate) {
            // v1.23.77 (deep-audit D-11): bind this ladder's target ONCE —
            // see the photo ceiling's twin above.
            val ladderTarget = readState().targetDeviceId
            kotlinx.coroutines.delay(durationSec * 1000L + 60_000L)
            if (finished.get() || stale()) return@launch
            var once = runCatching {
                readResultOnceResilient(signalId)
            }.getOrNull()
            var a64 = once?.audioBase64
            if (a64 == null) {
                Log.w(
                    "CaptureCtrl",
                    "audio ceiling fired with nothing heard — " +
                        "last-chance read + Firestore channel kick"
                )
                runCatching { RealtimeSignaling.kickChannel() }
                    .onFailure {
                        Log.w("CaptureCtrl", "last-chance kick failed: ${it.message}")
                    }
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                a64 = once?.audioBase64
            }
            if (a64 != null) {
                deliverAudio(a64)
                return@launch
            }
            val st = once?.status?.lowercase()
            if (st == SignalStatus.failed.name || st == SignalStatus.expired.name) {
                finish(audioFailureText(once?.failReason), error = true)
                return@launch
            }
            var nudges = 0
            while (nudges < FileTransfer.NUDGE_MAX_SENDS) {
                nudges++
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Wake nudge",
                            message = "nudge",
                            type = SignalType.wake_nudge,
                            targetDeviceId = ladderTarget,
                        )
                    }
                }
                if (!finished.get() && !stale()) {
                    updateState { it.copy(
                        resultText = "Still waking the other phone — fresh wake push " +
                            "$nudges/${FileTransfer.NUDGE_MAX_SENDS} sent (a deeply frozen " +
                            "phone can take a few minutes; the audio appears the " +
                            "moment it wakes)…",
                    ) }
                }
                kotlinx.coroutines.delay(FileTransfer.NUDGE_INTERVAL_MS)
                if (finished.get() || stale()) return@launch
                once = runCatching {
                    readResultOnceResilient(signalId)
                }.getOrNull()
                a64 = once?.audioBase64
                if (a64 != null) {
                    deliverAudio(a64)
                    return@launch
                }
                val stNudge = once?.status?.lowercase()
                if (stNudge == SignalStatus.failed.name ||
                    stNudge == SignalStatus.expired.name
                ) {
                    finish(audioFailureText(once?.failReason), error = true)
                    return@launch
                }
            }
            // v1.23.93: same liveness read as the photo/screenshot
            // verdicts — a stale heartbeat gets the precise diagnosis.
            val liveness = silenceLivenessLine()
            finish(
                "No audio arrived — the phone stayed silent through " +
                    "${FileTransfer.NUDGE_MAX_SENDS} wake pushes. " +
                    (liveness ?: "It may be offline or force-closed, or its " +
                        "battery manager is freezing it (Huawei/EMUI: Battery → " +
                        "App launch → this app → Manage manually, all three " +
                        "toggles on). Try again."),
                error = true,
            )
        }
    }

    // =====================================================================
    // v1.23.51 (SNR-3): REOPEN RECOVERY for pending capture payloads.
    //
    // The capture observers are ViewModel-scoped: the moment the owner
    // leaves the Sender screen (or the app process recycles in the
    // background), every observer gate dies and NOBODY listens for the
    // kid's upload. The kid did its job — photo captured, uploaded,
    // retried past the network hiccup — but the payload sat in Firestore
    // unconsumed until the next capture's clearPrevious* privacy sweep or
    // the 26 h TTL cron deleted it. Call recordings got CallRecSync.
    // syncOnce ("internet pele shob receive kore cloud theke delete kore
    // dey") and reports got findRecentReportSignal; captures were the
    // last payload family without this contract. The ViewModel calls
    // [recoverPendingCaptureResults] every time the target device changes
    // (restore at init, or the owner picks another phone); this pass
    // looks up that device's newest unconsumed snapshot / screenshot /
    // audio doc, decodes + CHECKED-saves it locally and only then wipes
    // the cloud fields — the N4/N5 privacy contract end to end.
    // =====================================================================

    /**
     * One bounded recovery pass for [deviceId] — see the block comment
     * above. Safe to call repeatedly: [recoveredDevices] dedupes per
     * screen life, every step is runCatching-bounded, and the UI write
     * (unlike the local save + cloud wipe) is skipped while a fresh
     * capture attempt owns the media slots.
     */
    fun recoverPendingCaptureResults(deviceId: String) {
        if (deviceId.isBlank()) return
        if (!recoveredDevices.add(deviceId)) return
        scope.launch(Dispatchers.IO) {
            // PHOTOS — the newest snapshot doc still carrying either lens.
            runCatching {
                app.firestoreRepository.findPendingMediaPayload(
                    deviceId, SignalType.snapshot, "frontImageBase64", "backImageBase64",
                )
            }.getOrNull()?.let { pending ->
                var savedAny = false
                pending.fields["frontImageBase64"]?.let { raw ->
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { bytes ->
                        if (OwnerMediaStore.saveFront(app, deviceId, bytes)) {
                            savedAny = true
                            // v1.23.87: the recovery path sets the size line
                            // too (a recovered copy IS the preview lane's).
                            val meta = photoMetaOf(bytes, isHd = false)
                            showRecoveredMedia {
                                it.copy(
                                    frontImageBase64 = toPlainBase64(bytes),
                                    frontPhotoMeta = meta,
                                )
                            }
                        }
                    }
                }
                pending.fields["backImageBase64"]?.let { raw ->
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { bytes ->
                        if (OwnerMediaStore.saveBack(app, deviceId, bytes)) {
                            savedAny = true
                            val meta = photoMetaOf(bytes, isHd = false)
                            showRecoveredMedia {
                                it.copy(
                                    backImageBase64 = toPlainBase64(bytes),
                                    backPhotoMeta = meta,
                                )
                            }
                        }
                    }
                }
                if (savedAny) {
                    // Checked-save-before-wipe: only a payload this phone
                    // actually saved leaves the cloud.
                    runCatching { app.firestoreRepository.clearSignalImageFields(pending.signalId) }
                }
            }
            // v1.23.83: HD COPIES of a previous capture — the owner's app
            // can be CLOSED when the kid's full-resolution upload finishes
            // (minutes on a slow uplink), and the session-scoped HD
            // watcher died with the process. The ref fields + R2 objects
            // outlive the session, so this pass pulls + uprights + saves
            // each lens exactly like the live watcher (the preview
            // recovery above already handled the small fields; the refs
            // ride the SAME doc and are pulled once per lens) and deletes
            // the R2 object the moment this phone owns the local copy.
            runCatching {
                app.firestoreRepository.findPendingMediaPayload(
                    deviceId, SignalType.snapshot, "frontImageRef", "backImageRef",
                )
            }.getOrNull()?.let { pending ->
                listOf(
                    "frontImageRef" to "front",
                    "backImageRef" to "back",
                ).forEach { (field, lens) ->
                    pending.fields[field]?.let { key ->
                        val envelope = MediaLaneClient.get(app, key) ?: return@let
                        val bytes = decodePayloadWithKeyRetry(envelope)
                            ?.takeIf { plausibleImageBytes(it) } ?: return@let
                        val rotation = (PhotoUploadPlanner.hdRotationFromKey(key) ?: 0) % 360
                        val upright = if (rotation != 0) rotateImageBytes(bytes, rotation) ?: bytes else bytes
                        val saved = if (lens == "front") OwnerMediaStore.saveFront(app, deviceId, upright)
                        else OwnerMediaStore.saveBack(app, deviceId, upright)
                        if (saved) {
                            runCatching { MediaLaneClient.delete(app, key) }
                            // v1.23.87: the recovered HD copy carries the HD
                            // size line (isHd=true — this lane only ever
                            // pulls the full-resolution object).
                            val meta = photoMetaOf(upright, isHd = true)
                            showRecoveredMedia {
                                if (lens == "front") it.copy(
                                    frontImageBase64 = toPlainBase64(upright),
                                    frontPhotoMeta = meta,
                                )
                                else it.copy(
                                    backImageBase64 = toPlainBase64(upright),
                                    backPhotoMeta = meta,
                                )
                            }
                        }
                    }
                }
            }
            // SCREENSHOT — same contract, single field.
            runCatching {
                app.firestoreRepository.findPendingMediaPayload(
                    deviceId, SignalType.screenshot, "screenshotBase64",
                )
            }.getOrNull()?.let { pending ->
                pending.fields["screenshotBase64"]?.let { raw ->
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { bytes ->
                        if (OwnerMediaStore.saveScreenshot(app, bytes)) {
                            showRecoveredMedia { it.copy(screenshotBase64 = toPlainBase64(bytes)) }
                            runCatching {
                                app.firestoreRepository.clearSignalScreenshotField(pending.signalId)
                            }
                        }
                    }
                }
            }
            // AMBIENT AUDIO — same contract, audio sniff.
            runCatching {
                app.firestoreRepository.findPendingMediaPayload(
                    deviceId, SignalType.record_audio, "audioBase64",
                )
            }.getOrNull()?.let { pending ->
                pending.fields["audioBase64"]?.let { raw ->
                    decodePayloadWithKeyRetry(raw)?.takeIf { plausibleAudioBytes(it) }?.let { bytes ->
                        if (OwnerMediaStore.saveAudio(app, bytes)) {
                            showRecoveredMedia { it.copy(audioBase64 = toPlainBase64(bytes)) }
                            runCatching {
                                app.firestoreRepository.clearSignalAudioField(pending.signalId)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The recovery's UI write — quiet (no resultText clobbering: the
     * CallRecSync vault-hydrate pattern) and never on top of a capture
     * attempt the user just started: a mid-flight attempt owns the result
     * line and the media slots. The local save + cloud wipe already
     * happened by the time this runs; only the on-screen reveal waits for
     * a quiet moment (the next reopen shows it from the vault).
     */
    private fun showRecoveredMedia(mut: (SenderUiState) -> SenderUiState) {
        val s = readState()
        if (s.sending || s.isTakingSnapshot || s.isTakingScreenshot || s.isRecordingAudio) return
        updateState(mut)
    }

    /**
     * v1.21.5 (audit N4): decode a media payload, refreshing the enc3 key
     * ring ONCE on failure. The most common TRANSIENT decode failure is an
     * enc3 blob from a device whose key this phone has not fetched yet
     * (fresh pairing / first launch while offline) — a single ensureAllKeys()
     * + retry recovers it instead of failing the whole capture (and, before
     * v1.21.5, wiping the only copy).
     */
    /**
     * v1.23.33 (audit M-11): content sniffing BEFORE a decoded remote payload
     * is trusted enough to SAVE + wipe the cloud copy. Base64 "decoding"
     * succeeds for any bytes (the legacy plain-base64 branch especially), so
     * a hostile or buggy kid could plant junk as the "latest screenshot" —
     * the owner would save the junk and destroy the only good copy. Only the
     * magic numbers the capture pipeline can legitimately produce are
     * accepted; anything else reads as a decode failure (cloud copy KEPT,
     * honest message).
     */
    private fun plausibleImageBytes(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val jpeg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val png = b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val webp = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()
        return jpeg || png || webp
    }

    /** Same idea for audio: AMR / 3GP-MP4-M4A / OGG / MP3 / AAC / WAV. */
    private fun plausibleAudioBytes(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val amr = b[0] == '#'.code.toByte() && b[1] == '!'.code.toByte() &&
            b[2] == 'A'.code.toByte() && b[3] == 'M'.code.toByte() && b[4] == 'R'.code.toByte()
        val ftyp = b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        val ogg = b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() &&
            b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()
        val mp3 = (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() &&
            b[2] == '3'.code.toByte()) ||
            (b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0)
        val wav = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte()
        return amr || ftyp || ogg || mp3 || wav
    }

    private suspend fun decodePayloadWithKeyRetry(payload: String): ByteArray? {
        PayloadCrypto.decodePayload(payload)?.let { return it }
        // v1.23.33 (audit M-54): the outer runCatching could never fire —
        // the store catches internally and returns Result; the honest
        // failure path rides the Result itself.
        app.mediaKeyStore.ensureAllKeys()
            .onFailure {
                android.util.Log.w("SenderViewModel", "all-keys refresh deferred: ${it.message}")
            }
        return PayloadCrypto.decodePayload(payload)
    }

    /**
     * v1.23.85 (the "device change korle photo delete hoya jay" round):
     * hydrate ONE kid device's saved photos into the UI. Called on every
     * target change (the ViewModel's target collect) — the F-10 switch
     * clear emptied the screen, and this is what puts the NEWLY picked
     * phone's OWN photos back. The legacy global files migrate into the
     * first non-own device's slots exactly once
     * ([OwnerMediaStore.migrateLegacyPhotos]). Quiet by the same rule as
     * [showRecoveredMedia]: never clobbers an in-flight attempt, and the
     * write only lands while the picked target still IS this device (a
     * rapid A→B→A switch must not paint A's photos under B's selection).
     */
    fun hydrateDevicePhotos(deviceId: String) {
        if (deviceId.isBlank()) return
        scope.launch(Dispatchers.IO) {
            // The own-phone entry never captures — skip it entirely so
            // the one-time legacy migration never strands the old global
            // photo in a slot no picker path ever shows.
            if (deviceId == readState().ownDeviceId) return@launch
            runCatching { OwnerMediaStore.migrateLegacyPhotos(app, deviceId) }
            val front = OwnerMediaStore.readFrontBase64(app, deviceId)
            val back = OwnerMediaStore.readBackBase64(app, deviceId)
            if (front == null && back == null) return@launch
            if (readState().targetDeviceId != deviceId) return@launch
            val s = readState()
            if (s.sending || s.isTakingSnapshot || s.isTakingScreenshot || s.isRecordingAudio) {
                return@launch
            }
            // v1.23.87: rehydrate the size lines from the SAVED bytes —
            // decode-back (the store keeps base64) + a bounds probe. The
            // saved file carries no lane tag, so the HD badge infers off
            // the dimensions (>= [PhotoMeta.HD_INFER_MIN_PX] can only be
            // an HD copy — the preview lane is hard-capped at 1600 px).
            fun metaOfBase64(b64: String?): PhotoMeta? = b64?.let {
                runCatching { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
                    .getOrNull()?.let { bytes -> photoMetaOf(bytes, isHd = false) }
            }
            val frontMeta = metaOfBase64(front)
            val backMeta = metaOfBase64(back)
            updateState { cur ->
                if (readState().targetDeviceId != deviceId) cur
                else cur.copy(
                    frontImageBase64 = front ?: cur.frontImageBase64,
                    backImageBase64 = back ?: cur.backImageBase64,
                    frontPhotoMeta = frontMeta ?: cur.frontPhotoMeta,
                    backPhotoMeta = backMeta ?: cur.backPhotoMeta,
                )
            }
        }
    }
}
