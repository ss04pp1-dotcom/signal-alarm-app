package com.signal.receiver.realtime

/**
 * v1.25.03 (round-7, the "1.23.99 obdi khubi smooth silo" round): the
 * pure decision half of the ADAPTIVE SCTP-OPEN watchdog.
 *
 * Field shape this decides for: the v1.24.00 DC-open watchdog gave a
 * session whose pc reached CONNECTED a hard 30 s window for the data
 * channel to open, and 1.23.99 (which had NO bound) used to hang 40-60 s
 * and then CONNECT anyway on the slow BD-NAT relay paths — the owner's
 * "realtime is not like before". The watchdog was right that an infinite
 * hang is a bug (mic + CPU lock held, owner on a black screen), but its
 * flat 30 s also killed every slow-handshake session whose rescue was
 * still in flight.
 *
 * The adaptive rule: when the 30 s base window expires, look at what the
 * link is DOING (one getStats snapshot pair, ~5 s apart, cached by
 * RealtimeEngine.pollDcProgress):
 *
 *  - dtlsState == "connecting"  -> the DTLS handshake is actively
 *    retrying (its flights retransmit with backoff on a lossy relay);
 *    this is exactly the session class 1.23.99 eventually delivered.
 *    EXTEND.
 *  - selected-pair bytesReceived GREW between the two snapshots ->
 *    packets are still arriving (DTLS retransmits at minimum, ICE
 *    consent otherwise). The link is alive and slow, not dead. EXTEND.
 *  - anything else (dtls "new"/"failed"/"closed", or bytes frozen —
 *    a half-dead path where our retransmits leave but nothing ever
 *    comes back) -> no extension; the honest timeout fires at the
 *    current deadline, exactly as v1.24.00 intended.
 *
 * Extensions come in [Realtime.RT_DC_OPEN_EXTEND_SLICE_MS] slices up to
 * [Realtime.RT_DC_OPEN_EXTEND_CAP_MS], so a path that keeps making
 * progress gets 1.23.99's patience while a stalled one still ends
 * honestly — and never later than the cap.
 *
 * Pure JVM (no Android imports) so the slice policy is unit-testable —
 * the same extraction discipline as round-6's rtCatchUpDecision.
 */
object RtDcOpenDecision {

    /**
     * One cached getStats reading of the link's handshake state.
     * [dtlsState] is the transport's DTLS state ("new" / "connecting" /
     * "connected" / "closed" / "failed", null when the build exposes no
     * transport report). [pairBytesReceived] is the selected candidate
     * pair's cumulative received-byte counter (-1 when unavailable) —
     * monotonic for the life of one engine.
     */
    data class Snapshot(val dtlsState: String?, val pairBytesReceived: Long)

    /**
     * Should the DC-open deadline be extended one more slice?
     *
     * @param prev the snapshot ~one poll earlier (null = only one sample)
     * @param now the snapshot at the deadline itself
     */
    fun shouldExtend(prev: Snapshot?, now: Snapshot): Boolean {
        // The handshake is mid-flight and retrying — the classic slow
        // relay that 1.23.99 waited out.
        if (now.dtlsState == "connecting") return true
        // No DTLS evidence: fall back to raw liveness — bytes arrived on
        // the selected pair between the two samples. Both counters must be
        // REAL readings (>= 0): a -1 "never polled" predecessor followed by
        // a first-ever landing is new INFORMATION, not ongoing traffic, and
        // must not buy a slice on its own.
        if (prev != null && prev.pairBytesReceived >= 0L &&
            now.pairBytesReceived > prev.pairBytesReceived
        ) return true
        // "connected" DTLS with a still-closed channel is the
        // DTLS/SCTP glitch the watchdog was built for — no extension.
        // "new" means the handshake never even started. "failed" /
        // "closed" mean it is over. Frozen bytes mean a dead downlink.
        return false
    }
}
