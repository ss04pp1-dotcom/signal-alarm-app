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
 */
object AtomicWrite {

    fun write(target: File, text: String): Boolean = try {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (tmp.renameTo(target)) return true
        target.delete()
        if (tmp.renameTo(target)) return true
        target.writeText(text)
        runCatching { tmp.delete() }
        true
    } catch (t: Throwable) {
        false
    }

    fun writeBytes(target: File, bytes: ByteArray): Boolean = try {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (tmp.renameTo(target)) return true
        target.delete()
        if (tmp.renameTo(target)) return true
        target.writeBytes(bytes)
        runCatching { tmp.delete() }
        true
    } catch (t: Throwable) {
        false
    }
}
