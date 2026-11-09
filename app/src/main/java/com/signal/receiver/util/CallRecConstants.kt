package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object CallRec {
    // --- v1.23.0 AUTOMATIC CALL RECORDER (kid side) ---
    /** Firestore collection holding the store-and-forward recording docs
     *  (meta {recId} + chunks {recId}__c{seq}). NOT covered by the Worker's
     *  TTL sweep — a recording lives there until the OWNER's phone has
     *  received it (the owner's app then deletes the docs). */
    const val FS_COLLECTION_CALL_RECS = "call_recordings"
    /** Kid-side pending dir (filesDir/callrec): {recId}.amr + {recId}.meta
     *  (meta JSON encrypted at rest via PendingAudioCrypto, alias
     *  "callrec_wrap"). A file leaves this dir ONLY after every chunk of
     *  its upload was acked by Firestore — then both local files go. */
    const val DIR_CALLREC = "callrec"
    /** Owner-side local vault (filesDir/callrec_owned): {recId}.amr +
     *  index.json. The cloud copy is deleted only after the audio landed
     *  HERE; entries stay until the owner explicitly deletes them. */
    const val DIR_CALLREC_OWNED = "callrec_owned"
    const val WORK_NAME_CALLREC_UPLOAD = "callrec_upload"
    /** One upload chunk (raw audio bytes) before encryption + base64:
     *  512 KB -> ~683 KB base64 + enc3 envelope stays safely under both the
     *  900 KB rules bound and Firestore's 1 MB doc limit. Same size the
     *  file manager's downloads use. */
    const val CALLREC_CHUNK_BYTES = 512 * 1024
    /** Safety cap in chunks (64 x 512 KB = 32 MB ≈ 7 h of AMR-WB). */
    const val CALLREC_MAX_CHUNKS = 64
    /** Safety cap for a single recording — auto-stops after 2 h so a
     *  forgotten/off-hook-stuck modem can never fill the disk. */
    const val CALLREC_MAX_DURATION_SEC = 7200
    /** MediaRecorder.getMaxAmplitude() runs 0..32767. A whole call whose
     *  sampled max never crossed this floor produced digital silence — the
     *  ROM mutes the mic during calls for third-party apps (an EMUI/AOSP-10
     *  behavior). The kid then flags the meta "silent" so the owner sees
     *  an honest empty-file badge instead of a dead player. */
    const val CALLREC_SILENT_AMPLITUDE = 250
    /** How often the recorder samples maxAmplitude while a call runs. */
    const val CALLREC_AMPLITUDE_POLL_MS = 2_000L
    /** v1.23.11 IN-CALL RESCUE grace: when the current audio source has
     *  produced NOTHING above the silence floor for this long (measured
     *  from the attempt's start), the recorder stops it and re-arms the
     *  next chain source on the SAME call. 8 s = 4 amplitude samples —
     *  long enough that a working source on a connected call shows signal
     *  (someone speaks), short enough that a ROM-muted source costs only
     *  the first seconds of the call instead of the whole call. */
    const val CALLREC_RESCUE_GRACE_MS = 8_000L
}
