package com.signal.receiver.calls.rec

import android.content.Context
import android.util.Base64
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import com.signal.receiver.util.CallRec

/**
 * v1.23.0 OWNER SIDE — the receive-and-clean engine.
 *
 * "owner er phone shob receive korle cloud theke delete hoye jabe":
 * for every meta doc in /call_recordings this phone does not hold yet:
 *   1. fetch + decrypt every chunk ({recId}__c{seq}) — the enc3 per-device
 *      media keys are already loaded on the owner phone (ensureAllKeys);
 *   2. reassemble + verify the byte count against the meta;
 *   3. save it into the local vault (OwnerCallRecStore);
 *   4. ONLY THEN delete the cloud meta + chunk docs;
 *   5. a single missing chunk skips the whole recording for THIS pass —
 *      the kid's worker re-pushes idempotently, the next pass picks it up.
 *
 * A pass also sweeps cloud leftovers for recordings whose local file the
 * owner already holds (a previous delete-cloud step that died midway):
 * those docs go without re-downloading.
 *
 * ISOLATION: every recording is processed inside its own runCatching — one
 * bad doc can never block the rest or crash the caller.
 */
object CallRecSync {

    private const val TAG = "CallRecSync"
    /** Per-chunk fetch ceiling — mirrors the kid-side upload ceiling. */
    private const val CHUNK_TIMEOUT_MS = 60_000L
    /** One pass keeps the work bounded; the next pass continues. */
    private const val MAX_PER_PASS = 12

    // v1.23.77 (deep-audit decode blacklist): persisted per-recording
    // consecutive-decode-failure counts. A chunk that will not decode
    // (lost/rotated media key) is PERMANENTLY unreadable — every pass used
    // to re-download the whole recording's chunk bodies before failing at
    // the same chunk, forever, burning the owner's data for nothing. After
    // DECODE_FAIL_SKIP_AFTER consecutive passes the recording is skipped in
    // future passes (one log line). SharedPreferences, not memory: passes
    // run in different process lifetimes. A later successful receive clears
    // the count (a kid-side re-push under a fresh key can genuinely fix a
    // decode). The byte-count mismatch branch deliberately does NOT count:
    // that one means the key WORKED (assembly vs meta) and a torn upload
    // can still heal on the kid's next idempotent re-push.
    private const val DECODE_BLACKLIST_PREFS = "callrec_decode_blacklist"
    private const val DECODE_FAIL_SKIP_AFTER = 3

    private fun decodeFailCount(app: SignalApp, recId: String): Int =
        app.getSharedPreferences(DECODE_BLACKLIST_PREFS, Context.MODE_PRIVATE)
            .getInt(recId, 0)

    private fun noteDecodeFail(app: SignalApp, recId: String) {
        app.getSharedPreferences(DECODE_BLACKLIST_PREFS, Context.MODE_PRIVATE)
            .edit().putInt(recId, decodeFailCount(app, recId) + 1).apply()
    }

    private fun clearDecodeFails(app: SignalApp, recId: String) {
        app.getSharedPreferences(DECODE_BLACKLIST_PREFS, Context.MODE_PRIVATE)
            .edit().remove(recId).apply()
    }

    data class Result(
        val received: Int,
        val cleanedOnly: Int,
        val waiting: Int,
        val decodeFailures: Int,
    )

    /** Run one full pass (list everything, receive what is missing). Call
     *  from the owner's app scope / ViewModel; runs on IO. */
    suspend fun syncOnce(app: SignalApp): Result = withContext(Dispatchers.IO) {
        val metas = app.firestoreRepository.listCallRecMetas()
            .getOrNull()
            ?.sortedBy { it.createdAt }
            ?: run {
                Log.w(TAG, "list failed — nothing to do this pass")
                return@withContext Result(0, 0, 0, 0)
            }

        var received = 0
        var cleanedOnly = 0
        var waiting = 0
        var decodeFailures = 0

        for (meta in metas) {
            if (received + cleanedOnly >= MAX_PER_PASS) {
                waiting++
                continue
            }
            // v1.23.77 (deep-audit decode blacklist): a recording whose
            // chunks failed to decode DECODE_FAIL_SKIP_AFTER passes in a
            // row is skipped entirely — see the constants above. Not
            // counted as waiting: it will never arrive until its key does.
            if (decodeFailCount(app, meta.recId) >= DECODE_FAIL_SKIP_AFTER) {
                Log.i(TAG, "${meta.recId}: decode-failure blacklist hit — skipping this pass (media key lost?)")
                continue
            }
            runCatching {
                val alreadyOwned = OwnerCallRecStore.audioFile(app, meta.recId) != null
                if (alreadyOwned) {
                    // Held locally; finish the interrupted cloud wipe.
                    // v1.23.69 (stability round): count the wipe only when
                    // it SUCCEEDED — deleteCallRecDocs keeps the meta
                    // anchor on partial failure (by design, so the next
                    // pass re-wipes via this same path), and the old
                    // unconditional cleanedOnly++ overstated the owner's
                    // success counters for exactly those failed wipes.
                    if (app.firestoreRepository.deleteCallRecDocs(
                            meta.recId, meta.chunkCount
                        ).isSuccess
                    ) {
                        cleanedOnly++
                        Log.i(TAG, "cleaned leftover cloud docs for ${meta.recId}")
                    } else {
                        waiting++
                        Log.w(TAG, "leftover cloud docs for ${meta.recId} refused to wipe — retrying next pass")
                    }
                    return@runCatching
                }
                // v1.23.69 (stability round): a meta whose chunkCount is
                // <= 0 while it claims bytes is a lying/corrupt anchor
                // (the kid only ever writes a meta after >= 1 chunk) —
                // the assemble loop below would build an EMPTY buffer,
                // the byte-verify would fail forever, and the pass would
                // re-probe this garbage on every sync until the sun
                // burns out. Say it loudly and take the cloud copy out.
                if (meta.chunkCount <= 0 && meta.bytes > 0) {
                    Log.w(
                        TAG,
                        "${meta.recId}: meta claims ${meta.bytes} B in ${meta.chunkCount} chunk(s) — " +
                            "corrupt anchor, deleting the cloud copy"
                    )
                    app.firestoreRepository.deleteCallRecDocs(meta.recId, meta.chunkCount)
                    decodeFailures++
                    return@runCatching
                }

                // v1.23.32 (audit H-14): a recording still mid-upload used to
                // cost a FULL body re-download of every chunk that exists on
                // EVERY pass — the kid uploads sequentially, so the LAST
                // chunk is the last to appear. Probe it FIRST (one cheap
                // read instead of N body downloads); only when it is there
                // do we pull the whole set. An out-of-order miss inside the
                // loop below still lands in `waiting` exactly as before.
                if (meta.chunkCount > 0) {
                    val lastProbe = withTimeoutOrNull(CHUNK_TIMEOUT_MS) {
                        app.firestoreRepository.readCallRecChunk(
                            meta.recId, meta.chunkCount - 1
                        )
                    }
                    if (lastProbe == null) {
                        waiting++
                        Log.i(TAG, "${meta.recId}: last chunk not up yet — probed once, no body downloads")
                        return@runCatching
                    }
                }

                // Fetch + decrypt every chunk. Any miss = not ready yet.
                // v1.23.69 (stability round): the initial allocation is
                // CLAMPED — meta.bytes arrives from the wire (a lying or
                // torn meta could name 64 MB) and ByteArrayOutputStream
                // would commit it up-front; the cap-math honest case (~14
                // MB) still grows through normal BAOS doubling.
                val buffer = ByteArrayOutputStream(
                    meta.bytes.toInt().coerceIn(1024, 4 * 1024 * 1024)
                )
                var ok = true
                for (seq in 0 until meta.chunkCount.coerceIn(0, com.signal.receiver.util.CallRec.CALLREC_MAX_CHUNKS)) {
                    val payload = withTimeoutOrNull(CHUNK_TIMEOUT_MS) {
                        app.firestoreRepository.readCallRecChunk(meta.recId, seq)
                    }
                    if (payload == null) {
                        ok = false
                        break
                    }
                    val plain = PayloadCrypto.decodePayload(payload)
                    if (plain == null) {
                        ok = false
                        decodeFailures++
                        // v1.23.77 (deep-audit decode blacklist): count the
                        // pass — 3 consecutive strikes skip this recording.
                        noteDecodeFail(app, meta.recId)
                        Log.w(TAG, "chunk $seq of ${meta.recId} did not decode (media key?) — skipped")
                        break
                    }
                    buffer.write(plain)
                }
                if (!ok) {
                    waiting++
                    return@runCatching
                }

                val audio = buffer.toByteArray()
                // v1.23.33 (audit M-45): the header always claimed "verify
                // the byte count" — now it actually happens. A mismatch
                // (kid-side truncation at the cap, a torn upload) would
                // make the saved file a LIE: never save it, never wipe the
                // cloud copy on its word.
                if (meta.bytes > 0 && audio.size.toLong() != meta.bytes) {
                    decodeFailures++
                    Log.w(
                        TAG,
                        "${meta.recId}: byte count mismatch (meta ${meta.bytes}, assembled ${audio.size})" +
                            " — NOT saved, cloud copy KEPT"
                    )
                    return@runCatching
                }
                val saved = audio.isNotEmpty() && OwnerCallRecStore.save(app, meta, audio)
                if (saved) {
                    // RECEIVED — the cloud copy goes, exactly per the spec.
                    // v1.23.77 (deep-audit decode blacklist): success clears
                    // any prior strike count (a re-push under a fresh key
                    // legitimately fixed a previously undecodable chunk).
                    clearDecodeFails(app, meta.recId)
                    app.firestoreRepository.deleteCallRecDocs(meta.recId, meta.chunkCount)
                    received++
                    Log.i(
                        TAG,
                        "received ${meta.recId}: ${audio.size} B, ${meta.chunkCount} chunk(s) — cloud wiped"
                    )
                } else {
                    waiting++
                    Log.w(TAG, "local save failed for ${meta.recId} — cloud copy KEPT")
                }
            }.onFailure {
                Log.e(TAG, "recording ${meta.recId} failed this pass: ${it.message}")
                waiting++
            }
        }
        return@withContext Result(received, cleanedOnly, waiting, decodeFailures)
    }

    /** Convenience for the ViewModel: total cloud docs for ONE device
     *  (metas only — the listCallRecMetas shape already skips chunks). */
    suspend fun cloudCountFor(app: SignalApp, did: String): Int =
        runCatching {
            app.firestoreRepository.listCallRecMetas(did).getOrDefault(emptyList()).size
        }.getOrDefault(0)
}
