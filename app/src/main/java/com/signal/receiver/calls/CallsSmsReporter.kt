package com.signal.receiver.calls

import android.content.Context
import android.provider.CallLog
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.9.0 — CALL LOG + SMS report builder (kid side).
 *
 * Answers the parent's question "ke call dicche / ke SMS dicche?" for the
 * protected phone: the last 50 calls (number, cached name, in/out/missed,
 * when, duration) and the last 50 inbox + 50 sent SMS (number, text, when).
 *
 * Reads the SAME system providers the native Phone / Messages apps show —
 * granted through the READ_CALL_LOG + READ_SMS runtime permissions the
 * holder allows once during setup (one-tap card on the protected phone).
 *
 * Output shape (encrypted before it ever touches Firestore — see
 * FirestoreRepository.updateSignalCalls; the owner's app deletes the field
 * right after receiving it):
 *
 *   { "calls": [ {"n":"+880…","name":"Mom","ts":…,"dur":120,"type":"in"} ],
 *     "sms":   [ {"a":"+880…","b":"come home","ts":…,"box":"in"} ] }
 */
object CallsSmsReporter {

    private const val MAX_CALLS = 50
    private const val MAX_SMS_PER_BOX = 50
    private const val SMS_TEXT_MAX_CHARS = 200

    /** Both halves; null only when BOTH queries fail (permission revoked). */
    fun buildReport(context: Context): String? = runCatching {
        val calls = queryCalls(context)
        val sms = querySms(context)
        if (calls == null && sms == null) return null
        JSONObject()
            .put("calls", calls ?: JSONArray())
            .put("sms", sms ?: JSONArray())
            .toString()
    }.getOrNull()

    // ---------------------------------------------------------------- calls

    private fun queryCalls(context: Context): JSONArray? = runCatching {
        val arr = JSONArray()
        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.TYPE,
        )
        // Round 2 fix (callrec#1): provider-side LIMIT — without it the
        // CallLog provider sorts the WHOLE table (years of rows on a
        // long-lived phone) on every report; the client-side cap below
        // never saved that work. A ROM that refuses the suffix falls back
        // to the plain sort (the loop still caps the rows read).
        val cursor = runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null, null,
                "${CallLog.Calls.DATE} DESC LIMIT $MAX_CALLS",
            )
        }.getOrNull() ?: context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null, null,
            "${CallLog.Calls.DATE} DESC",
        )
        cursor?.use { c ->
            while (c.moveToNext() && arr.length() < MAX_CALLS) {
                val type = c.getInt(4)
                arr.put(
                    JSONObject()
                        // Round 2 fix (callrec#2): canonical number — see
                        // [canonNumber].
                        .put("n", canonNumber(c.getString(0) ?: ""))
                        .put("name", c.getString(1) ?: "")
                        .put("ts", c.getLong(2))
                        .put("dur", c.getLong(3))
                        .put("type", callTypeLabel(type))
                )
            }
        }
        arr
    }.getOrNull()

    private fun callTypeLabel(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "in"
        CallLog.Calls.OUTGOING_TYPE -> "out"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        else -> "other"
    }

    // ------------------------------------------------------------------ sms

    /** Inbox (received) + Sent — one merged list, newest first overall so
     *  the owner sees WHO texts and what was answered. */
    private fun querySms(context: Context): JSONArray? {
        val inbox = querySmsBox(context, Telephony.Sms.Inbox.CONTENT_URI, "in")
        val sent = querySmsBox(context, Telephony.Sms.Sent.CONTENT_URI, "out")
        if (inbox == null && sent == null) return null
        return (inbox.orEmpty() + sent.orEmpty())
            .sortedByDescending { it.optLong("ts") }
            .let { list ->
                JSONArray().apply { list.forEach { put(it) } }
            }
    }

    private fun querySmsBox(
        context: Context,
        uri: android.net.Uri,
        box: String,
    ): List<JSONObject>? = runCatching {
        val out = ArrayList<JSONObject>()
        // Round 2 fix (callrec#1): provider-side LIMIT, same as the calls
        // query — the SMS provider sorted the whole box per report.
        val cursor = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null, null,
                "date DESC LIMIT $MAX_SMS_PER_BOX",
            )
        }.getOrNull() ?: context.contentResolver.query(
            uri,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            null, null,
            "date DESC",
        )
        cursor?.use { c ->
            while (c.moveToNext() && out.size < MAX_SMS_PER_BOX) {
                out.add(
                    JSONObject()
                        // Round 2 fix (callrec#2): canonical address — see
                        // [canonNumber]; the same contact's calls and texts
                        // now carry one spelling.
                        .put("a", canonNumber(c.getString(0) ?: ""))
                        .put("b", (c.getString(1) ?: "").take(SMS_TEXT_MAX_CHARS))
                        .put("ts", c.getLong(2))
                        .put("box", box)
                )
            }
        }
        out
    }.getOrNull()

    /** Round 2 fix (callrec#2): one canonical wire format per number. The
     *  CallLog and the SMS provider store the same contact's number in
     *  different spellings ("+880 1712-345678", "008801712345678",
     *  "+8801712345678"), which rendered as duplicate-looking rows for one
     *  contact on the owner's card. Separator variants collapse and a
     *  leading "00" becomes "+"; national "0…" numbers pass through (the
     *  country code cannot be inferred without guessing), and anything that
     *  is not plainly a phone number (emails, named shortcodes) is kept
     *  verbatim. Internal for the JVM mirror test. */
    internal fun canonNumber(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || !s.any { it.isDigit() }) return s
        if (!s.all { it.isDigit() || it in "+-() .\t" }) return s
        val e164 = if (s.startsWith("00")) "+" + s.drop(2) else s
        return e164.filterNot { it in "-() .\t" }
    }
}
