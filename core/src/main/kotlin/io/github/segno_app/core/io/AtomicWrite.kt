package io.github.segno_app.core.io

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Replace [file]'s content with [bytes] atomically and durably: a reader sees the old or the new content, never a mix
 * (a temp file beside it, synced, then moved over it; a failed write removes the temp file). Blocking: call from an I/O
 * dispatcher. Used by the plays outbox and the local queue copy, which both hold what must not be lost.
 */
internal fun atomicWrite(file: File, bytes: ByteArray) {
    val temp = atomicTemp(file)
    try {
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: Exception) { temp.delete(); throw e }
}

/** [atomicWrite]'s temp file for [file] (left behind only by a crash mid-write). */
internal fun atomicTemp(file: File) = File(file.parentFile, file.name + ".tmp")
