package com.signal.receiver.realtime

import android.util.Log
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.signal.receiver.util.Constants
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeoutException

/**
 * v1.7.0 REALTIME — Firestore signaling for WebRTC P2P sessions.
 *
 * WebRTC media itself flows DIRECTLY phone-to-phone (no server, no cost —
 * only the tiny SDP offer/answer + ICE candidates travel through one small
 * Firestore document, reusing the app's existing free-tier project).
 *
 * Session document (rt_sessions/{sessionId}):
 *   kind             check | audio | camera | screen
 *   offerSdp         kid's SDP offer (kid is always the publisher/offerer)
 *   answerSdp        owner's SDP answer
 *   kidCandidates[]  ICE candidates, trickled as they are gathered
 *   ownerCandidates[]  same, owner side
 *   status           pending -> live -> stop   (stop = either side ends it)
 *   kidDiag          v1.15.0: the kid side's plain-text connection report —
 *                    TURN availability, per-attempt candidate counts and,
 *                    when connected, the selected pair. The owner's UI shows
 *                    it with the failure so "which side broke" is no longer
 *                    a guessing game.
 *   ownerIce         v1.15.1: the owner's `{"iceServers":[...]}` TURN
 *                    credential JSON, shared through the doc. When the kid's
 *                    network blocks the credential endpoint itself (its own
 *                    fetch fails), it can still relay through the owner's
 *                    copy — the creds are not IP-bound, only 12 h short-lived.
 *   kidIce           v1.21.11: the MIRROR — the kid's own credential JSON,
 *                    shared back so the OWNER can answer with relay
 *                    candidates when ITS network blocks the credential
 *                    endpoint (the previously unfixable owner-relay=0 case:
 *                    the owner answered with zero relay candidates and every
 *                    relay-only pair died). Same trust domain as ownerIce.
 *   stopReason       v1.23.6: the kid side's honest reason for ending the
 *                    session — written together with the terminal status by
 *                    [endSession]. Before this, every teardown wrote a bare
 *                    "stop" and the owner's UI could only say "The other
 *                    phone ended the session." with NO cause — the 10-min
 *                    safety cap, a ROM-killed service, a replacement command
 *                    and a camera failure all looked identical. Rules note:
 *                    stopReason is NOT in the kid-frozen field list, so no
 *                    rules deploy is needed.
 *
 * The document carries no media and no personal data; it is tiny (a few KB)
 * and only lives for the duration of a session.
 */
data class RtSession(
    val kind: String = "",
    val offerSdp: String? = null,
    val answerSdp: String? = null,
    val kidCandidates: List<String> = emptyList(),
    val ownerCandidates: List<String> = emptyList(),
    val status: String = "pending",
    val kidDiag: String? = null,
    val ownerIce: String? = null,
    val kidIce: String? = null,
    val stopReason: String? = null,
)

object RealtimeSignaling {

    private const val COL = "rt_sessions"

    /**
     * v1.23.34 (post-mortem of the 2026-11-07/09 CLK-LX2 "could not start
     * the connection" failures): EVERY one-shot signaling read/write is
     * bounded by this deadline. WHY: a Firestore gRPC channel can stall
     * SILENTLY (aggressive carrier/Wi-Fi NAT — the stream stays
     * "established", no error ever fires, yet RPCs never complete). The
     * v1.23.26 polling safety nets were built for exactly that network
     * class, but they called these functions with NO deadline — so the
     * FIRST hung get() froze the kid's 5 s answer poll forever, and a hung
     * publishAnswer() meant the owner's "one retry then honest fail"
     * NEVER ran (the first write simply never returned). The kid's 40 s
     * answer watchdog then fired with kidDiag frozen at its first line —
     * the misleading "The other phone could not start the connection"
     * while both sides held healthy TURN relays. A bounded call surfaces
     * the stall as an ordinary [Result.failure] / null, so every existing
     * retry ladder finally gets to run. The zombie Firestore task behind
     * a timed-out call may still commit late — harmless: a late answer
     * beats no answer, and terminal statuses are single-field writes.
     */
    private const val RPC_BOUND_MS = 8_000L

    /** v1.23.34: the deadline class every bounded wrapper reports. */
    private fun rpcTimeout(): TimeoutException =
        TimeoutException("signaling rpc timed out (Firestore channel stalled?)")

    /** v1.23.34: run one signaling WRITE with a hard deadline.
     *  v1.23.57 (full audit R-4): caller cancellation is RETHROWN, not
     *  folded into a failure — the old `catch (Throwable)` swallowed it,
     *  so a cancelled caller kept running its ladder one more step on a
     *  dead coroutine. */
    private suspend fun runBounded(
        ms: Long = RPC_BOUND_MS,
        block: suspend () -> Unit,
    ): Result<Unit> = try {
        withTimeoutOrNull(ms) { block() }
            ?.let { Result.success(Unit) }
            ?: Result.failure(rpcTimeout())
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        Result.failure(t)
    }

    /** v1.23.34: run one signaling READ with a hard deadline (null = no
     *  answer in time / read failed / doc gone — callers already treat
     *  all three as "nothing new"). */
    private suspend fun <T> readBounded(
        ms: Long = RPC_BOUND_MS,
        block: suspend () -> T?,
    ): T? = try {
        withTimeoutOrNull(ms) { block() }
    } catch (t: Throwable) {
        // v1.23.57 (full audit R-4): caller cancellation propagates.
        if (t is CancellationException) throw t
        null
    }

    /**
     * v1.23.34: force the Firestore gRPC channel to reconnect — the
     * channel-level medicine for a SILENT stall. `disableNetwork()` /
     * `enableNetwork()` are LOCAL SDK operations (they complete without
     * touching the network): together they tear down every socket, listen
     * stream and pending RPC of this Firestore instance and re-dial from
     * scratch. Called by the kid's A3 poll when consecutive bounded reads
     * time out while the owner's answer is still outstanding, and by the
     * offer/answer publish ladders after a timeout (not a fast failure):
     * a plain retry over the SAME dead channel would hang the same way,
     * but the retry AFTER this kick rides a fresh connection. Listeners
     * (signals + session observers) resume automatically when the network
     * comes back; queued writes flush on the new channel.
     */
    suspend fun kickChannel(): Boolean = runCatching {
        val fs = FirebaseFirestore.getInstance()
        fs.disableNetwork().await()
        delay(400)
        fs.enableNetwork().await()
    }.isSuccess

    /** v1.23.34: was this failure the bounded-wrapper deadline (vs. a
     *  fast Firestore error)? Retry ladders use it to decide whether a
     *  [kickChannel] before the next attempt can help. */
    fun isRpcTimeout(res: Result<*>): Boolean =
        res.exceptionOrNull() is TimeoutException

    private fun doc(sessionId: String) =
        FirebaseFirestore.getInstance().collection(COL).document(sessionId)

    /**
     * v1.23.33 (audit M-27): THE shared setup+wake path. The exact same
     * ~40-line dance (create the session doc, push the wake signal with a
     * 10 s timeout, delete the doc again when the wake could not be sent —
     * never-started sessions used to linger for the TTL cron) existed as
     * two drifting private copies in SenderViewModel and
     * ScreenControlViewModel; their divergence was the birth of M-20's
     * wake-retry bugs. One implementation now; both VMs call it with their
     * kind/type/title. [sendWake] is a lambda so this object keeps its
     * Firestore-only dependencies (no FirestoreRepository coupling).
     */
    suspend fun setupWake(
        sessionId: String,
        kind: String,
        targetDeviceId: String,
        wakeTitle: String,
        wakeType: com.signal.receiver.model.SignalType,
        sendWake: suspend (
            title: String,
            message: String,
            type: com.signal.receiver.model.SignalType,
            targetDeviceId: String,
        ) -> Result<String>,
    ): Boolean {
        // v1.22.3 (audit H1): the session doc records its TARGET device so
        // the rules can bind kid access to exactly that phone.
        val cs = createSession(sessionId, kind, targetDeviceId)
        if (cs.isFailure) {
            // v1.23.37 (signals-path stall train): a deadline TIMEOUT on the
            // FIRST session write means the owner's Firestore gRPC channel is
            // silently stalled — the check/start fails honestly either way,
            // but without this kick every re-tap rides the same dead channel
            // and the failure repeats forever (the 2026-11-09 field shape:
            // "check realtime failed" on every attempt after a long-idle
            // success). A fast Firestore error does NOT kick — the server
            // answered, the channel is alive.
            if (isRpcTimeout(cs)) {
                runCatching { kickChannel() }
                    .onFailure { /* best-effort medicine */ }
            }
            return false
        }
        val sent = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            sendWake(wakeTitle, sessionId, wakeType, targetDeviceId)
        }
        if (sent == null || sent.isFailure) {
            // v1.21.4 (audit): the wake send failed — the kid will NEVER
            // answer, so the freshly-created session doc is garbage. The
            // TTL cron sweeps signals and LIVE sessions but never-started
            // rt_sessions docs used to linger for 2 h. Delete it now.
            runCatching { deleteSession(sessionId) }
            return false
        }
        return true
    }

    /** Owner creates the session doc BEFORE sending the wake signal.
     *
     *  v1.22.3 (audit H1): the doc now records WHICH kid device the
     *  session targets (targetDid). The rules bind every kid read/update/
     *  delete of the doc to that device and freeze the owner-owned
     *  signaling fields — until now any paired kid could answer or patch
     *  ANOTHER kid's session (offer/answer substitution = stream hijack
     *  / monitoring evasion). DEPLOY ORDER: the OWNER phone must run this
     *  version BEFORE the tightened rules go live (docs/SECURITY.md) —
     *  old-owner docs carry no targetDid and the new rules deny kid
     *  access to them.
     */
    suspend fun createSession(
        sessionId: String,
        kind: String,
        targetDid: String,
    ): Result<Unit> = runBounded {
        doc(sessionId).set(
            mapOf(
                "kind" to kind,
                "status" to "pending",
                "targetDid" to targetDid,
                "createdAt" to FieldValue.serverTimestamp(),
            )
        ).await()
    }

    suspend fun publishOffer(sessionId: String, sdp: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("offerSdp" to sdp)).await() }

    suspend fun publishAnswer(sessionId: String, sdp: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("answerSdp" to sdp)).await() }

    suspend fun addKidCandidate(sessionId: String, candidate: String): Result<Unit> =
        runBounded { doc(sessionId).update("kidCandidates", FieldValue.arrayUnion(candidate)).await() }

    suspend fun addOwnerCandidate(sessionId: String, candidate: String): Result<Unit> =
        runBounded { doc(sessionId).update("ownerCandidates", FieldValue.arrayUnion(candidate)).await() }

    /**
     * v1.21.10 (audit E): BATCHED candidate write — one arrayUnion carrying
     * a whole trickle burst. Each individual arrayUnion is a separate
     * Firestore write on the SAME doc, and Firestore sustains ~1 write/s/doc;
     * GATHER_CONTINUALLY bursts (network change mid-session) could trip
     * contention, and every swallowed write was a silently LOST candidate.
     * The kid + owner engines now buffer candidates for ~0.5 s and flush
     * through here, cutting the write rate on the session doc by ~5-10x.
     * arrayUnion dedupes server-side, so a re-flushed batch is harmless.
     */
    suspend fun addKidCandidates(sessionId: String, candidates: List<String>): Result<Unit> =
        runBounded {
            if (candidates.isEmpty()) return@runBounded
            doc(sessionId)
                .update("kidCandidates", FieldValue.arrayUnion(*candidates.toTypedArray()))
                .await()
        }

    suspend fun addOwnerCandidates(sessionId: String, candidates: List<String>): Result<Unit> =
        runBounded {
            if (candidates.isEmpty()) return@runBounded
            doc(sessionId)
                .update("ownerCandidates", FieldValue.arrayUnion(*candidates.toTypedArray()))
                .await()
        }

    /** Best-effort status write used by BOTH sides (live / stop / failed). */
    suspend fun setStatus(sessionId: String, status: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("status" to status)).await() }

    /**
     * v1.23.6: end a session with its HONEST reason, in ONE Firestore write
     * so the owner's observer sees status + stopReason in the same snapshot
     * (two separate writes could deliver "stop" first and the reason a beat
     * later — or never, when the doc is deleted right after). Null reason
     * writes only the status, exactly like the old [setStatus].
     */
    suspend fun endSession(
        sessionId: String,
        status: String,
        stopReason: String?,
    ): Result<Unit> = runBounded {
        val updates = if (stopReason.isNullOrBlank()) {
            mapOf("status" to status)
        } else {
            mapOf(
                "status" to status,
                "stopReason" to stopReason.take(500),
            )
        }
        doc(sessionId).update(updates).await()
    }

    /**
     * v1.15.0: the kid side's rolling connection report. Overwritten at
     * every key moment (credentials resolved, attempt dead, retry started,
     * connected) so the LAST value is always the freshest diagnosis.
     * v1.23.52 (realtime audit RT-3): capped at the app side too — the
     * rules now bound kidDiag < 2000 chars and an honest writer must
     * never trip its own bound.
     */
    suspend fun setKidDiag(sessionId: String, text: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("kidDiag" to text.take(1800))).await() }

    /**
     * v1.15.1: the owner publishes its TURN credential JSON so the kid can
     * relay even when its OWN credential fetch fails (its network blocking
     * the workers.dev endpoint is one of the two possible relay=0 causes —
     * the 2026-10-18 23:49 failure showed exactly that signature).
     */
    suspend fun setOwnerIce(sessionId: String, json: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("ownerIce" to json)).await() }

    /**
     * v1.21.11 (connection audit): the kid publishes ITS TURN credential
     * JSON — the mirror of [setOwnerIce]. When the OWNER's network blocks
     * the credential endpoint, the owner's own fetch fails and it would
     * answer with ZERO relay candidates (owner relay=0), so relay-only
     * paths (same-WiFi client isolation etc.) could never pair. The creds
     * are not IP-bound and live 12 h, so the kid's copy works verbatim on
     * the owner's side. Only published when the kid's OWN fetch succeeded
     * (a kid that got its creds FROM the owner has nothing new to share).
     */
    suspend fun setKidIce(sessionId: String, json: String): Result<Unit> =
        runBounded { doc(sessionId).update(mapOf("kidIce" to json)).await() }

    /** v1.15.1: one-shot read of the owner-shared credential JSON.
     *  v1.23.53 (RT-A): wire-only ([Source.SERVER]) — see [readSession]. */
    suspend fun getOwnerIce(sessionId: String): String? = readBounded {
        doc(sessionId).get(Source.SERVER).await().getString("ownerIce")
    }

    /**
     * v1.19.3: one-shot status read for the CLOCK-FREE realtime staleness
     * check (SignalHandler + SignalsListener catch-up). The owner's client
     * writes a terminal status ("failed" / "stop") to the session doc the
     * moment it gives up (answer watchdog, user stop, connect timeout), so
     * reading the doc decides freshness WITHOUT comparing wall clocks — a
     * kid phone with a skewed clock (seen in the wild: hours ahead) used to
     * discard EVERY realtime wake as "stale" and realtime never connected.
     *
     * v1.21.10 (audit F): TRI-STATE — the old String? collapsed "read OK but
     * the doc is gone" (the session already ran and was deleted at its end,
     * v1.17.4 cleanup) into the same null as "read failed" (offline). The
     * FCM fast path treated both as optimistic, so a very-late duplicate
     * wake for an ended+deleted session built a ZOMBIE engine — ~40-60 s of
     * silent radio burn whose offer nobody was waiting for. Missing now
     * means "skip, it is over"; only Unknown (offline read) stays
     * optimistic, and the session's own watchdogs clean that case up.
     */
    sealed interface SessionDocStatus {
        /** Doc exists (status may be null on a half-written doc). */
        data class Found(val status: String?) : SessionDocStatus

        /** Read succeeded and the doc does NOT exist — session ended + deleted. */
        object Missing : SessionDocStatus

        /** The read itself failed (offline / permission) — unknown, stay optimistic. */
        object Unknown : SessionDocStatus
    }

    suspend fun readSessionDocStatus(
        sessionId: String,
        // v1.25.02 (the "phone jege nai" round): the DISPATCH-path caller
        // (SignalHandler's rt_ branch) passes a SHORT budget — the FCM
        // unfreeze window on the field's freeze-class ROM is ~10 s and the
        // old 8 s direct-stall bound + bridge fallback ate all of it, so
        // the rt dispatch died mid-read and the row sat 'pushed' forever.
        // 3 s direct (stalled channel → null) + ~1-2 s bridge still fits
        // the window with room for the service start.
        budgetMs: Long = RPC_BOUND_MS,
    ): SessionDocStatus {
        val snap = try {
            readBounded(budgetMs) { doc(sessionId).get(Source.SERVER).await() }
                ?: return bridgeStatus(sessionId) // stalled direct read
        } catch (t: Exception) {
            return bridgeStatus(sessionId)
        }
        if (snap.exists()) return SessionDocStatus.Found(snap.getString("status"))
        return SessionDocStatus.Missing
    }

    /**
     * v1.23.70 (audit #6): the BRIDGE fallback for a stalled/failed direct
     * session-doc read. The always-on slow poll (v1.23.68) serves commands
     * exactly when the Firestore channel is stalled — which is also when
     * this read fails — so the old code answered Unknown on the one path
     * that needed the verdict the most, and [dispatchFromCatchUp] dropped
     * every rt_ wake it served. One plain-HTTPS read through the Worker's
     * /api/read-bridge/get (a kid may read its OWN session docs; the
     * whitelist carries `status`). Still Unknown when the bridge cannot
     * answer either — the optimistic path in the caller covers that.
     */
    private suspend fun bridgeStatus(sessionId: String): SessionDocStatus = try {
        val doc = com.signal.receiver.firebase.ReadBridgeClient.getDoc(
            com.signal.receiver.SignalApp.get(), "rt_sessions/$sessionId",
        ) ?: return SessionDocStatus.Unknown
        // A present doc without a status field is a half-written doc —
        // Found(null), the same verdict the direct path gives.
        SessionDocStatus.Found(if (doc.isNull("status")) null else doc.optString("status"))
    } catch (t: Exception) {
        SessionDocStatus.Unknown
    }

    /**
     * v1.17.4: delete a finished session doc. Every realtime session left
     * a doc in /rt_sessions FOREVER (offer/answer SDP, candidate arrays,
     * diag text) — pure dead weight that never gets read again. The owner's
     * observer treats a vanished doc as a no-op (snapshot == null branch),
     * so deleting at session end is invisible to a live listener.
     */
    suspend fun deleteSession(sessionId: String): Result<Unit> =
        runBounded { doc(sessionId).delete().await() }

    /** Live session view. Emits the CURRENT doc immediately, then on change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(sessionId: String): Flow<RtSession?> = callbackFlow {
        val listener = doc(sessionId).addSnapshotListener { snapshot, error ->
            if (error != null) {
                // v1.21.4 (audit M6): close NORMALLY, not with the error —
                // the owner-side collectors had no catch, so a permanent
                // Firestore error crashed the app instead of just ending
                // the (already dead) observation.
                Log.w("RealtimeSignaling", "Session observer failed: ${error.message}")
                close()
                return@addSnapshotListener
            }
            if (snapshot != null && snapshot.exists()) {
                // Round 2 fix (rtclient#2): the doc parse is the ONE session
                // parse not already inside a runCatching (readSession rides
                // readBounded's catch). A field with an unexpected TYPE (a
                // hostile or buggy writer on the auth-gated doc, an SDK
                // behavior change) must never crash the Firestore listener
                // thread — the whole app goes down with it. A bad snapshot
                // is skipped like a missing one; the poll net's idempotent
                // re-read gets another chance.
                runCatching { snapshot.toRtSession() }
                    .onFailure {
                        Log.w("RealtimeSignaling", "session doc parse failed: ${it.message}")
                    }
                    .getOrNull()?.let { trySend(it) }
            }
        }
        awaitClose { listener.remove() }
    }

    /**
     * v1.23.26: the DocumentSnapshot -> RtSession mapping, shared by the
     * live observer and the new one-shot [readSession].
     */
    private fun com.google.firebase.firestore.DocumentSnapshot.toRtSession(): RtSession =
        RtSession(
            kind = getString("kind") ?: "",
            offerSdp = getString("offerSdp"),
            answerSdp = getString("answerSdp"),
            kidCandidates = (get("kidCandidates") as? List<*>)
                ?.filterIsInstance<String>() ?: emptyList(),
            ownerCandidates = (get("ownerCandidates") as? List<*>)
                ?.filterIsInstance<String>() ?: emptyList(),
            status = getString("status") ?: "pending",
            kidDiag = getString("kidDiag"),
            ownerIce = getString("ownerIce"),
            kidIce = getString("kidIce"),
            stopReason = getString("stopReason"),
        )

    /**
     * v1.23.26 — one-shot read of the WHOLE session doc: the polling
     * safety net behind the snapshot listener. WHY THIS EXISTS: a Firestore
     * listen stream can stall SILENTLY on aggressive carrier/Wi-Fi NATs —
     * the stream stays "established" locally, no error ever fires, WRITES
     * keep flowing, but snapshots stop arriving. Realtime's answer used to
     * have the listener as its ONLY delivery path, so one stalled stream
     * killed every session on that network with a misleading "network is
     * blocking the connection" verdict while both phones held perfectly
     * healthy TURN relays (the 2026-11-07 CLK-LX2 failures: kid relay=18,
     * owner relay=6, kidDiag frozen at its first line — the answer never
     * arrived). Both sides now ALSO poll this on a slow cadence and feed
     * the result through the exact same idempotent consume path as the
     * listener, so a dead stream delays the answer by one poll interval
     * instead of starving it for the whole 40 s watchdog.
     *
     * Null = unreadable right now (offline, transient) OR the doc is gone
     * (session ended + deleted) — callers treat both as "nothing new".
     *
     * v1.23.34: [timeoutMs] is a hard deadline (see [RPC_BOUND_MS]) — a
     * silently-stalled channel can no longer wedge the poll loop; the
     * 40 s answer watchdog's final pre-fail read uses a tighter 5 s.
     *
     * v1.23.53 (RT-A — THE FIELD ROOT CAUSE): every one-shot read here is
     * now WIRE-ONLY ([Source.SERVER]). The old default-source `get()` was
     * the hole the whole stall-train kept falling through: Firestore's
     * DEFAULT source happily serves the LOCAL CACHE whenever the SDK
     * believes it is offline — and the kid's cache ALWAYS holds the doc
     * (its own latency-compensated offer/candidate/diag writes), WITHOUT
     * the owner's answerSdp. So exactly when the A3 poll existed to catch
     * a stalled listen stream — the SDK offline, radio flapping on the
     * BD carrier NAT — the poll's `get()` came back "successful" with the
     * STALE cached doc: readStreak reset to 0, the kick ladder never
     * armed, kidDiag froze at its first line, the 40 s watchdog's
     * last-chance reads lied the same way, and the session died as "no
     * answer read / cloud stalled" while the answer sat on the server
     * (the 2026-11-12 CLK-LX2 owner reports: kid host=6 srflx=7 relay=36,
     * offer + candidates SEEN, answer never "read"). A cache-served
     * failure cannot be told apart from success by the caller — the only
     * correct fix is to never ask the cache: Source.SERVER either returns
     * the SERVER's doc (answer present) or fails the Task (offline), which
     * readBounded turns into null → readStreak++ → the kick ladder that
     * was built in v1.23.34/41 finally gets to run on every stall.
     *
     * Read-cost note: a SERVER-source get always bills one read — the A3
     * poll (5 s while the answer is outstanding, 15 s after) stays ~4-8
     * reads/min on a doc of a few KB, unchanged in order.
     */
    suspend fun readSession(sessionId: String, timeoutMs: Long = RPC_BOUND_MS): RtSession? =
        readBounded(timeoutMs) {
            val snap = doc(sessionId).get(Source.SERVER).await()
            if (snap.exists()) snap.toRtSession() else null
        }

    // ------------------------------------------------------------------
    // v1.23.54 (RT-C) — THE HTTPS SIGNALING BRIDGE.
    //
    // The 2026-11-12 CLK-LX2 field failures on v1.23.53 proved the
    // remaining hole is TRANSPORT-LEVEL: the kid's Firestore gRPC channel
    // died mid-handshake (27 relay candidates WRITTEN, zero reads
    // completed, and the honest "reads are timing out" diag could not
    // travel over the very channel it was reporting). v1.23.34/41/53
    // DETECT that stall perfectly — bounded RPCs, the kick ladder,
    // wire-only reads — but every cure rides the same dead transport.
    // These functions add the out-of-band path: plain HTTPS to the Worker
    // (same host as /api/turn — *.workers.dev is not ISP-blocked in BD),
    // one fresh request per call, no gRPC stream, no SDK channel state.
    // The kid uses them ONLY as a FALLBACK when the direct call fails, so
    // a healthy session never pays the extra hop.
    // ------------------------------------------------------------------

    /** v1.23.54 (RT-C): outer deadline for one bridge call — sits above
     *  the 4 s connect + 4 s read socket timeouts so the sockets govern
     *  and this only catches pathological hangs. */
    private const val BRIDGE_RPC_BOUND_MS = 9_000L

    /**
     * v1.23.54 (RT-C): parse the Worker's /api/rt-bridge/session response
     * into an [RtSession]. PURE (no Android deps) — covered by the JVM
     * RtBridgeParseTest. Null on any shape deviation; JSON nulls and
     * absent keys both map to the data class defaults.
     * v1.23.61 (RT-F): the field mapping now lives in [parseSessionDoc]
     * so the owner's read-bridge parse shares it (the anti-drift rule —
     * two copies of a wire parse are how M-27 was born).
     */
    fun parseBridgeSession(body: String): RtSession? = runCatching {
        val root = JSONObject(body)
        if (!root.optBoolean("ok", false)) return@runCatching null
        val s = root.optJSONObject("session") ?: return@runCatching null
        parseSessionDoc(s)
    }.getOrNull()

    /** v1.23.61 (RT-F): the session-doc field mapping shared by the
     *  kid-bridge and read-bridge parsers — one wire shape, one parse. */
    fun parseSessionDoc(s: JSONObject): RtSession {
        fun str(key: String): String? =
            if (s.isNull(key)) null else s.optString(key).ifEmpty { null }
        fun arr(key: String): List<String> {
            val a = s.optJSONArray(key) ?: return emptyList()
            return buildList {
                for (i in 0 until a.length()) {
                    if (!a.isNull(i)) a.optString(i).let { if (it.isNotEmpty()) add(it) }
                }
            }
        }
        return RtSession(
            kind = str("kind") ?: "",
            offerSdp = str("offerSdp"),
            answerSdp = str("answerSdp"),
            kidCandidates = arr("kidCandidates"),
            ownerCandidates = arr("ownerCandidates"),
            status = str("status") ?: "pending",
            kidDiag = str("kidDiag"),
            ownerIce = str("ownerIce"),
            kidIce = str("kidIce"),
            stopReason = str("stopReason"),
        )
    }

    /**
     * v1.23.54 (RT-C): one plain-HTTPS POST to the Worker bridge. Mirrors
     * [TurnCredentials]' auth shape exactly (Bearer ID token + best-effort
     * App Check header) — the same surface /api/turn already accepts from
     * kid phones, so no new credential path exists. Null = non-200 /
     * network error — the callers' ladders treat a failed bridge the same
     * honest way as a failed direct call.
     */
    private suspend fun bridgePost(url: String, jsonBody: String): String? {
        // Tokens FIRST (the TurnCredentials M-02 lesson: a mid-await
        // cancellation must not fire an auth-less request afterwards).
        val idToken = runCatching {
            com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
                ?.getIdToken(false)?.await()?.token
        }.getOrNull()
        // v1.23.57 (full audit R-4): the M-02 gate this function's own comment
        // promised — a caller cancelled mid-token-await must not fire the
        // blocking, auth-less HTTPS request afterwards (up to 8 s of socket
        // timeouts on an IO thread for the Worker to reject).
        currentCoroutineContext().ensureActive()
        // v1.23.61 (DA-3): the HttpURLConnection body moved to the shared
        // OkHttp transport — the write timeout HttpURLConnection cannot
        // express (a stalled TCP write used to park this lane's thread for
        // up to the kernel's ~15 min TCP ceiling, immune to coroutine
        // cancellation) plus call-level cancellation wiring. The lane's
        // client marker header and the 2xx-or-null contract are unchanged.
        return com.signal.receiver.firebase.BridgeTransport.postForBody(
            url,
            idToken,
            jsonBody,
            clientHeader = "X-Rt-Bridge-Client" to "signal-alarm",
            callTimeoutMs = BRIDGE_RPC_BOUND_MS,
        )
    }

    /**
     * v1.23.54 (RT-C): THE resilient session read for the kid's answer
     * paths (the A3 poll, the 40 s watchdog's last-chance read, the
     * owner-ICE credential poll). Direct wire-only Firestore first — the
     * healthy fast path, zero new cost; when that returns null (the
     * BD-NAT stall class), ONE out-of-band HTTPS bridge read. The result
     * feeds the caller's exact same idempotent consume path, so it does
     * not matter which transport delivered it.
     */
    suspend fun readSessionResilient(
        sessionId: String,
        timeoutMs: Long = RPC_BOUND_MS,
    ): RtSession? {
        readSession(sessionId, timeoutMs)?.let { return it }
        // v1.23.77 (deep-audit B-10): ROLE-AWARE HOP ORDER. The kid-bridge
        // below 403s any caller that is not the session's kid — for the
        // OWNER build (AppMode.KID == false) it was a guaranteed wasted
        // HTTPS round trip on every direct miss (poll tick, watchdog
        // last-chance read, owner-ICE poll), each paying the full bridge
        // bound before the lane that actually serves the owner even
        // started. The kid flavor keeps its proven lane EXACTLY as-is; the
        // full flavor goes straight to the role-agnostic read-bridge
        // (same targetDid/ownership binding, serves either role).
        if (AppMode.KID) {
            val viaKidBridge = readBounded(BRIDGE_RPC_BOUND_MS) {
                val body = bridgePost(
                    Constants.RT_BRIDGE_SESSION_URL,
                    JSONObject().put("sessionId", sessionId).toString(),
                )
                body?.let { parseBridgeSession(it) }
            }
            if (viaKidBridge != null) return viaKidBridge
        }
        return com.signal.receiver.firebase.ReadBridgeClient
            .getSession(com.signal.receiver.SignalApp.get(), sessionId)
    }

    /** v1.23.54 (RT-C): the owner-shared TURN credential read with the
     *  bridge fallback — same stall class, same cure. */
    suspend fun getOwnerIceResilient(sessionId: String): String? {
        getOwnerIce(sessionId)?.let { return it }
        // v1.23.77 (deep-audit B-10): same role split as
        // [readSessionResilient] — the kid flavor keeps its proven lane
        // byte-for-byte; the full flavor skips the guaranteed-403 kid-bridge
        // hop and reads through the role-agnostic read-bridge instead (the
        // session doc parse carries ownerIce — a strict improvement over
        // the old owner path, which had NO working fallback here at all).
        if (AppMode.KID) {
            return readBounded(BRIDGE_RPC_BOUND_MS) {
                val body = bridgePost(
                    Constants.RT_BRIDGE_SESSION_URL,
                    JSONObject().put("sessionId", sessionId).toString(),
                )
                body?.let { parseBridgeSession(it)?.ownerIce }
            }
        }
        return com.signal.receiver.firebase.ReadBridgeClient
            .getSession(com.signal.receiver.SignalApp.get(), sessionId)
            ?.ownerIce
    }

    /**
     * v1.23.54 (RT-C): kidDiag write with the out-of-band fallback. This
     * is THE fix for the frozen-first-line signature: the honest "reads
     * are timing out on this phone" diagnosis used to die with the very
     * channel it was reporting; now it rides HTTPS out of the rubble and
     * the owner's failure report finally names the real side.
     */
    suspend fun setKidDiagResilient(sessionId: String, text: String): Result<Unit> {
        val direct = setKidDiag(sessionId, text)
        if (direct.isSuccess) return direct
        return bridgeWrite(sessionId, "kidDiag" to text.take(1800))
    }

    /** v1.23.54 (RT-C): terminal/rolling status write with the bridge
     *  fallback — the kid's honest "failed" must reach the owner even
     *  when the direct channel is dead, or the owner burns its whole
     *  budget waiting on a phone that already gave up. */
    suspend fun setStatusResilient(sessionId: String, status: String): Result<Unit> {
        val direct = setStatus(sessionId, status)
        if (direct.isSuccess) return direct
        return bridgeWrite(sessionId, "status" to status)
    }

    /** v1.23.54 (RT-C): the honest end (status + stopReason in ONE write
     *  — same atomicity [endSession] guarantees) with the bridge fallback. */
    suspend fun endSessionResilient(
        sessionId: String,
        status: String,
        stopReason: String?,
    ): Result<Unit> {
        val direct = endSession(sessionId, status, stopReason)
        if (direct.isSuccess) return direct
        val fields = JSONObject().put("status", status)
        if (!stopReason.isNullOrBlank()) fields.put("stopReason", stopReason.take(500))
        return bridgeWriteJson(sessionId, fields)
    }

    private suspend fun bridgeWrite(
        sessionId: String,
        vararg fields: Pair<String, String>,
    ): Result<Unit> = bridgeWriteJson(
        sessionId,
        JSONObject().apply { fields.forEach { put(it.first, it.second) } },
    )

    private suspend fun bridgeWriteJson(sessionId: String, fields: JSONObject): Result<Unit> {
        val body = JSONObject().put("sessionId", sessionId)
        for (k in fields.keys()) body.put(k, fields.get(k))
        val res = readBounded(BRIDGE_RPC_BOUND_MS) {
            bridgePost(Constants.RT_BRIDGE_WRITE_URL, body.toString())
        }
        return if (res != null) Result.success(Unit)
        else Result.failure(IOException("rt-bridge write failed"))
    }

    // ------------------------------------------------------------------
    // v1.23.59 (RT-D) — THE BRIDGE BECOMES THE LANE.
    //
    // The v1.23.54 bridge let a gRPC-dead kid READ the session and REPORT
    // its own death — but publishOffer, the candidate flush and the
    // kidIce share were still DIRECT-ONLY, so the session could never
    // COMPLETE over the rescue lane (the kid shipped its honest
    // "offer publish attempt 1/3 failed" diag to the owner through the
    // very bridge that was refusing to carry the offer itself). These
    // three resilient variants close that: same direct-first shape as
    // the v1.23.54 set, with the Worker's rt-bridge/write now accepting
    // offerSdp / kidIce / kidCandidates (kid-aware-9 caps mirrored, the
    // candidate append an atomic appendMissingElements commit).
    //
    // DOUBLE-FAILURE HONESTY: when BOTH lanes fail, the DIRECT result is
    // returned (not the bridge's IOException) — the caller's kick ladder
    // and the owner's failure report keep seeing the REAL Firestore
    // error (isRpcTimeout still arms the channel kick exactly as
    // before), instead of a generic bridge failure that would mask the
    // stall class this whole ladder exists to detect.
    // ------------------------------------------------------------------

    /** v1.23.59 (RT-D): the SDP offer, with the out-of-band fallback —
     *  the single write that decides whether a dead-channel session can
     *  still be BORN. */
    suspend fun publishOfferResilient(sessionId: String, sdp: String): Result<Unit> {
        val direct = publishOffer(sessionId, sdp)
        if (direct.isSuccess) return direct
        val viaBridge = bridgeWrite(sessionId, "offerSdp" to sdp)
        return if (viaBridge.isSuccess) viaBridge else direct
    }

    /** v1.23.59 (RT-D): the kid's TURN-credential share, with the
     *  out-of-band fallback — the mirror-write that rescues an
     *  owner-relay=0 session when the kid's channel is the healthy one. */
    suspend fun setKidIceResilient(sessionId: String, json: String): Result<Unit> {
        val direct = setKidIce(sessionId, json)
        if (direct.isSuccess) return direct
        val viaBridge = bridgeWrite(sessionId, "kidIce" to json)
        return if (viaBridge.isSuccess) viaBridge else direct
    }

    /**
     * v1.23.59 (RT-D): a whole trickle BATCH, with the out-of-band
     * fallback. The bridge body carries kidCandidates as a JSON ARRAY —
     * the Worker appends it atomically (appendMissingElements, the
     * server-side arrayUnion) under the same < 128 merged-list cap the
     * rules enforce on the direct path.
     */
    suspend fun addKidCandidatesResilient(
        sessionId: String,
        candidates: List<String>,
    ): Result<Unit> {
        if (candidates.isEmpty()) return Result.success(Unit)
        val direct = addKidCandidates(sessionId, candidates)
        if (direct.isSuccess) return direct
        val fields = JSONObject().put(
            "kidCandidates",
            org.json.JSONArray(candidates),
        )
        val viaBridge = bridgeWriteJson(sessionId, fields)
        return if (viaBridge.isSuccess) viaBridge else direct
    }
}
