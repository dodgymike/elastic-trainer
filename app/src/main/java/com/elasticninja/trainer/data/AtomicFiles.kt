package com.elasticninja.trainer.data

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** The file steps storage relies on, as a seam so tests can fail or "crash" between them. */
interface FileOps {
    /** Writes [text] to [file] and fsyncs it. */
    fun writeSynced(file: File, text: String)
    /** One atomic rename, replacing [to]. */
    fun moveAtomic(from: File, to: File)
    /** Makes the last renames in [dir] durable. */
    fun syncDir(dir: File)
}

object RealFileOps : FileOps {
    override fun writeSynced(file: File, text: String) {
        FileOutputStream(file).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    override fun moveAtomic(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    // Best effort: Linux (Android) syncs a directory opened for read; some desktop JVMs refuse.
    override fun syncDir(dir: File) {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: java.io.IOException) {
            // The rename itself already happened; only its durability across power loss is weaker.
        }
    }
}

/** Temp file + fsync + one rename + directory fsync, so a reader sees the old or the new file, never half. */
class AtomicFiles(private val ops: FileOps = RealFileOps) {
    fun write(target: File, text: String) {
        val tmp = writeTemp(target, text)
        try {
            commit(tmp, target)
        } finally {
            tmp.delete()
        }
    }

    /** Writes [text] to a synced temp file next to [target]; the caller commits or deletes it. */
    fun writeTemp(target: File, text: String): File {
        val tmp = File.createTempFile(target.name, ".tmp", target.parentFile)
        try {
            ops.writeSynced(tmp, text)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return tmp
    }

    /** Renames [tmp] onto [target] and syncs the directory. */
    fun commit(tmp: File, target: File) {
        ops.moveAtomic(tmp, target)
        ops.syncDir(target.absoluteFile.parentFile)
    }

    /** Deletes [file] and syncs its directory; true if it is gone. */
    fun delete(file: File): Boolean {
        if (!file.exists()) return true
        val gone = file.delete()
        if (gone) ops.syncDir(file.absoluteFile.parentFile)
        return gone
    }
}
