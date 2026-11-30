package com.zenotv.app.data

import java.io.File
import java.io.FileOutputStream

/**
 * T-097 — corruption protection for bulk user-data writes.
 *
 * The rule: never write directly over the live file. Write the new
 * content to a pending file in the same directory, fsync it, then
 * rename it over the target (rename is atomic on the same
 * filesystem — a crash mid-write leaves either the old file or
 * the new one, never a half-written file). On failure the target
 * is untouched and the pending file is deleted.
 *
 * [writeWithBackup] additionally keeps a `.bak` copy of the
 * previous target, so a bad write can be undone by hand.
 *
 * Used by the user backup (T-130) and any future bulk export.
 * Never throws.
 */
object SafeFileWriter {

    /** Write [bytes] to [target] via pending → fsync → rename. */
    fun write(target: File, bytes: ByteArray): Boolean {
        val pending = File(target.parentFile, target.name + ".part")
        return try {
            FileOutputStream(pending).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!pending.renameTo(target)) {
                // renameTo can fail across filesystems (same dir here,
                // so this is a fallback, not the norm): copy instead.
                pending.copyTo(target, overwrite = true)
                pending.delete()
            }
            true
        } catch (_: Throwable) {
            try {
                pending.delete()
            } catch (_: Throwable) {
            }
            false
        }
    }

    /** [write] + keep the previous target as `<name>.bak`. */
    fun writeWithBackup(target: File, bytes: ByteArray): Boolean {
        return try {
            if (target.exists()) {
                target.copyTo(File(target.parentFile, target.name + ".bak"), overwrite = true)
            }
            write(target, bytes)
        } catch (_: Throwable) {
            false
        }
    }
}
