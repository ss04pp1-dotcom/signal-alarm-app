package com.signal.receiver.util

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.signal.receiver.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * v1.23.18 — CRASH DIAGNOSIS & SURVIVABILITY.
 *
 * THE INCIDENT (owner request: "Akhon amar wner app khali ektu por por
 * crash kortese" — the OWNER app started crashing every little while).
 * A full forensic pass over every owner-side periodic path (SignalApp
 * startup chain, heartbeat alarm + worker, FCM service, SignalsListener,
 * SenderViewModel's 60 s device refresh + all watch ladders, RealtimeClient
 * watchdogs) found every one of them already runCatching-guarded, and a
 * descriptor-level dex diff of the shipped v1.23.15-full vs v1.23.17-full
 * APKs proved the v1.23.16 shrink removed NOTHING the full flavor needs
 * (removed-in-FULL-but-KEPT-in-KID = 0; our package / WebRTC / workers /
 * serializers all intact). So the crash leaves no paper trail we can read
 * from here — the phone has the answer and nobody can see it.
 *
 * THIS FILE CHANGES THAT. Two layers:
 *
 * 1) SEE IT — the default uncaught-exception handler is chained in front of
 *    the previous one (Crashlytics stays fully functional). Every uncaught
 *    exception, on any thread, is serialized to
 *    filesDir/last_crash.txt — time, app version + flavor, Android SDK,
 *    thread, full stack (capped), and a small breadcrumb ring of what the
 *    app was doing — BEFORE the previous handler runs. On the next start
 *    the report is archived (crash_history.log keeps the last 20 headers)
 *    and Settings -> App Health shows the full text with Copy / Share, so
 *    the exact cause can finally travel from the phone to a fix.
 *
 * 2) SURVIVE IT — [handler] is a CoroutineExceptionHandler for the app's
 *    long-lived background scopes (appScope, SignalsListener, FcmService,
 *    heartbeat alarm, realtime client + service). An exception that used
 *    to tear the whole process down (the "app crashed while I wasn't even
 *    touching it" class) is now CAUGHT: it is logged, recorded into the
 *    same report file marked SURVIVED, and the scope keeps running. The
 *    failure is still visible in App Health — but the app no longer dies
 *    from it. UI-thread exceptions still end the process as Android
 *    requires; those are covered by layer 1 instead.
 *
 * DELIBERATELY NOT DONE: swallowing main-thread exceptions to fake
 * survival (the Looper is already unwound — the process is dying no matter
 * what the handler returns) and any network upload of the report (no new
 * rules, no new endpoints — the report is local; Share carries it).
 */
object CrashGuard {

    private const val TAG = "CrashGuard"

    /** The fresh report written by the dying process. */
    private const val FRESH = "last_crash.txt"
    /** The archived copy the Settings viewer reads (stable across restarts). */
    private const val VIEW = "last_crash_view.txt"
    /** One line per crash header; capped to the newest [HISTORY_MAX] lines. */
    private const val HISTORY = "crash_history.log"
    private const val HISTORY_MAX = 20
    /** Stack frames kept in a report — enough for any diagnosis, bounded IO. */
    private const val MAX_FRAMES = 120
    /** Breadcrumb ring size — "what was it doing" context, cheap to keep. */
    private const val CRUMBS_MAX = 48
    /** Soft (survived) errors recorded per process — one is a clue, 500 is noise. */
    @Volatile private var softRecordedThisProcess = false

    // ---------------------------------------------------------------- state

    private val crumbs = ArrayDeque<String>()
    private val crumbFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private var appContext: Context? = null

    /** The handler chain this one replaced (Crashlytics / the system's). */
    private var previous: Thread.UncaughtExceptionHandler? = null

    /**
     * v1.23.18: the background-scope shield. Install on every long-lived
     * CoroutineScope the app owns (SupervisorJob + dispatcher + THIS).
     * An uncaught exception in a child coroutine lands here instead of
     * killing the process: recorded, logged, scope lives on.
     */
    val handler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Background coroutine failure (SURVIVED): ${t.javaClass.simpleName}: ${t.message}", t)
        recordSoftOnce(t)
    }

    // ------------------------------------------------------------- install

    /**
     * SignalApp.onCreate calls this FIRST. Chains our writer in front of
     * whatever default handler is already installed (Crashlytics installs
     * via its ContentProvider, which runs before Application.onCreate).
     */
    fun install(context: Context) {
        appContext = context.applicationContext
        runCatching {
            previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, t ->
                record(t, thread, survived = false)
                previous?.uncaughtException(thread, t)
            }
        }.onFailure { Log.w(TAG, "install failed: ${it.message}") }
        // Archive any report the previous process died writing.
        // v1.23.33 (kid ANR batch): the archive's five file ops used to run
        // INLINE on the MAIN thread of every process start — and the kid
        // process cold-starts constantly (FCM wakes, the 15-min heartbeat
        // alarm, OEM restarts). It is order-independent from the rest of
        // onCreate, so a small daemon thread keeps it off the main looper.
        Thread {
            runCatching { archivePending() }
                .onFailure { Log.w(TAG, "archive failed: ${it.message}") }
        }.apply { isDaemon = true; name = "crash-archive" }.start()
        crumb("app start ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.FLAVOR}")
    }

    /**
     * A one-line "what was happening" note. Cheap by construction: one
     * string build + one synchronized add, no IO. Call it at strategic
     * points only (never per-frame / per-chunk).
     */
    fun crumb(s: String) {
        val line = synchronized(crumbFmt) { crumbFmt.format(Date()) } + " " + s
        synchronized(crumbs) {
            crumbs.addLast(line)
            while (crumbs.size > CRUMBS_MAX) crumbs.removeFirst()
        }
    }

    // -------------------------------------------------------------- record

    /**
     * Serialize the failure to [FRESH] (tmp + rename so a crash mid-write
     * can never leave a half-written report behind — same contract as
     * OwnerMediaStore). Runs on the crashing thread while the process is
     * dying: strictly local, strictly bounded, never network, never throws.
     */
    private fun record(t: Throwable, thread: Thread?, survived: Boolean) {
        runCatching {
            val ctx = appContext ?: return
            val sb = StringBuilder(4096)
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
            sb.append("=== signal-alarm report ===\n")
            sb.append("time: ").append(ts).append('\n')
            sb.append("app: ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE)
                .append(") flavor=").append(BuildConfig.FLAVOR).append('\n')
            sb.append("android: SDK ").append(Build.VERSION.SDK_INT)
                // Round 2 fix (spine#6): Build.MANUFACTURER / Build.MODEL are
                // non-null platform Strings — the old `?: "?"` elvis twins
                // were dead code (the same L-72 class round 1 fixed in
                // SettingsStore); ifBlank covers the only real edge.
                .append(' ').append(Build.MANUFACTURER.ifBlank { "?" })
                .append(' ').append(Build.MODEL.ifBlank { "?" }).append('\n')
            sb.append("process uptime: ")
                .append(millisToClock(SystemClock.uptimeMillis())).append('\n')
            sb.append("survived: ").append(survived).append('\n')
            sb.append("thread: ")
                .append(thread?.name ?: "coroutine").append('\n')
            sb.append("exception: ").append(t.javaClass.name)
                .append(": ").append(t.message ?: "").append('\n')
            sb.append("stack:\n")
            var frames = 0
            var e: Throwable? = t
            while (e != null && frames < MAX_FRAMES) {
                if (frames > 0) sb.append("Caused by: ")
                    .append(e.javaClass.name).append(": ")
                    .append(e.message ?: "").append('\n')
                for (el in e.stackTrace) {
                    if (frames++ >= MAX_FRAMES) break
                    sb.append("  at ").append(el.toString()).append('\n')
                }
                e = e.cause
            }
            val ring = synchronized(crumbs) { crumbs.toList() }
            if (ring.isNotEmpty()) {
                sb.append("--- breadcrumbs (oldest first) ---\n")
                for (c in ring) sb.append(c).append('\n')
            }
            val target = File(ctx.filesDir, FRESH)
            // v1.23.33 (audit M-62): the shared atomic write.
            com.signal.receiver.storage.AtomicWrite.write(target, sb.toString())
        }
    }

    /**
     * Survived-report throttle: a flapping background failure records its
     * FIRST occurrence per process — the history line + App Health entry
     * carry it; a repeat in the same process only logs (the logcat already
     * has the full stack from [handler]).
     */
    @Synchronized
    private fun recordSoftOnce(t: Throwable) {
        if (softRecordedThisProcess) return
        softRecordedThisProcess = true
        record(t, thread = null, survived = true)
    }

    // ------------------------------------------------------------- archive

    /**
     * Called at install (process start): if the previous process died with
     * a report, append its header line to the history (capped) and keep a
     * stable copy for the Settings viewer.
     */
    private fun archivePending() {
        val ctx = appContext ?: return
        val fresh = File(ctx.filesDir, FRESH)
        if (!fresh.exists() || fresh.length() == 0L) return
        val text = fresh.readText()
        val time = text.lineSequence()
            .firstOrNull { it.startsWith("time: ") }
            ?.removePrefix("time: ") ?: "unknown time"
        // one compact line: time + survived + exception summary
        val exc = text.lineSequence()
            .firstOrNull { it.startsWith("exception: ") } ?: "unknown exception"
        val survived = text.lineSequence()
            .firstOrNull { it.startsWith("survived: ") } ?: ""
        val hist = File(ctx.filesDir, HISTORY)
        val lines = (if (hist.exists()) hist.readLines() else emptyList()) +
            listOf("$time | $survived | ${exc.take(160)}")
        hist.writeText(lines.takeLast(HISTORY_MAX).joinToString("\n") + "\n")
        File(ctx.filesDir, VIEW).writeText(text)
        fresh.delete()
    }

    // -------------------------------------------------------------- viewer

    /** The archived full report text, or null when nothing was recorded. */
    fun lastReport(context: Context): String? = runCatching {
        val f = File(context.filesDir, VIEW)
        if (f.exists() && f.length() > 0L) f.readText() else null
    }.getOrNull()

    /** The crash-header history (oldest first), for the App Health card. */
    fun history(context: Context): List<String> = runCatching {
        val f = File(context.filesDir, HISTORY)
        if (f.exists()) f.readLines().filter { it.isNotBlank() } else emptyList()
    }.getOrDefault(emptyList())

    /** User-requested wipe of every report file. */
    fun clear(context: Context) {
        runCatching {
            File(context.filesDir, VIEW).delete()
            File(context.filesDir, FRESH).delete()
            File(context.filesDir, HISTORY).delete()
        }
        crumb("crash reports cleared by user")
    }

    private fun millisToClock(ms: Long): String {
        val s = ms / 1000
        return String.format(
            Locale.ROOT, "%02d:%02d:%02d",
            s / 3600, (s % 3600) / 60, s % 60,
        )
    }
}
