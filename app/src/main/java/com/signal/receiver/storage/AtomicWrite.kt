package com.signal.receiver.storage

import java.io.File

/**
 * v1.23.33 (audit M-62): THE atomic write. The tmp+rename dance existed in
 * eight hand-copied variants with drifting fallbacks (one store wrote
 * non-atomically as its primary path) — a future hardening fix now lands
 * here, once, for every store.
 *
 * Semantics (the strongest of the old variants): write the .tmp sibling,
 * rename over the target; a ROM that refuses rename-over-existing gets a
 * delete + one retry, and the last resort is a direct write (a persisted
 * store beats a lost one — the pre-v1.22.3 crash-postmortem rule).
 * Returns false only when even the direct write threw; callers log.
 *
 * v1.23.52 (realtime audit UG-10): the tmp name is now UNIQUE per call.
 * The old fixed "<target>.tmp" meant two concurrent writers of the same
 * target (the kid's own persist racing an owner-side import, both IO
 * dispatchers) interleaved their bytes into ONE file — the envelope
 * renamed over the store was half of each, and every later read died as
 * Corrupt (then pruned: silent data loss). With unique tmps the loser of
 * the rename race simply re-runs the delete+retry ladder and overwrites
 * with its OWN complete bytes — the file is always one writer's full
 * envelope, never a blend.
 */
object AtomicWrite {

    /** A never-colliding tmp sibling in [target]'s own directory. */
    private fun uniqueTmp(target: File): File = try {
        File.createTempFile(target.name + ".", ".tmp", target.parentFile)
    } catch (t: Throwable) {
        // Directory missing / ROM refusal — fall back to the legacy fixed
        // name; the caller's runCatching still guards the write itself.
        File(target.parentFile, target.name + ".tmp")
    }

    fun write(target: File, text: String): Boolean = try {
        val tmp = uniqueTmp(target)
        tmp.writeText(text)
        if (tmp.renameTo(target)) return true
        keepLastGoodAndRetryRename(target, tmp)?.let { return it }
        target.writeText(text)
        runCatching { tmp.delete() }
        true
    } catch (t: Throwable) {
        false
    }

    fun writeBytes(target: File, bytes: ByteArray): Boolean = try {
        val tmp = uniqueTmp(target)
        tmp.writeBytes(bytes)
        if (tmp.renameTo(target)) return true
        keepLastGoodAndRetryRename(target, tmp)?.let { return it }
        target.writeBytes(bytes)
        runCatching { tmp.delete() }
        true
    } catch (t: Throwable) {
        false
    }

    /**
     * v1.23.57 (full audit F-6): the delete-first retry ladder used to
     * destroy the LAST GOOD file before the replacement was guaranteed —
     * both renames refused (ROM quirk) + the direct write throwing (disk
     * full) left NOTHING, contradicting this file's own "a persisted store
     * beats a lost one" rule. The old file now moves to a .bak sibling
     * first and is restored if the replacement still fails.
     *
     * Returns null when the caller should fall through to its direct-write
     * last resort (the old file either never existed or could not be moved
     * aside); returns true when the retry rename succeeded; returns false
     * when the last good file was RESTORED instead (the new bytes are NOT
     * on disk — the caller must report the write as failed so it retries).
     */
    private fun keepLastGoodAndRetryRename(target: File, tmp: File): Boolean? {
        val bak = File(target.parentFile, target.name + ".bak")
        runCatching { bak.delete() } // a stale .bak from a crashed run
        val hadTarget = target.exists()
        if (hadTarget) runCatching { target.renameTo(bak) }
        if (tmp.renameTo(target)) {
            runCatching { bak.delete() }
            return true
        }
        if (hadTarget && bak.exists()) {
            // Last good file restored — nothing was lost, but the new bytes
            // did not land; report failure so the caller retries later.
            runCatching { bak.renameTo(target) }
            runCatching { tmp.delete() }
            return false
        }
        return null // no recoverable old file — direct write is the resort
    }

    /**
     * v1.23.52 (realtime audit UG-11): a mid-write crash leaves *.tmp
     * siblings behind forever — every store's list()/prune() only ever
     * looked at the real extension, so the junk accumulated unboundedly
     * across the app's lifetime. Age-based sweep (a concurrent live write's
     * own tmp is younger than the window, and even deleting it would only
     * demote that writer to its direct-write fallback — still correct).
     */
    fun sweepStaleTmps(dir: File, olderThanMs: Long = 60_000L) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isFile && f.name.endsWith(".tmp")) {
                runCatching { if (f.lastModified() < cutoff) f.delete() }
            }
        }
    }
}
