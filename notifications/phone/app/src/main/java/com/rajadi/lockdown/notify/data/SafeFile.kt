package com.rajadi.lockdown.notify.data

import androidx.core.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** What [SafeFile.read] found. */
internal sealed interface Saved<out T> {
    /** Nothing saved yet. */
    data object None : Saved<Nothing>

    data class Read<T>(val value: T) : Saved<T>

    /** Neither the file nor its backup could be read. Both are kept beside it for recovery. */
    data object Damaged : Saved<Nothing>
}

/**
 * A file the app keeps its state in, written so a crash, a power cut or a full phone never leaves
 * it half-written: the new version goes to a side file, is flushed to the storage, and only then
 * takes the old one's place (AtomicFile). The version it replaces is kept as a backup, in case the
 * newest one ever cannot be read.
 */
internal class SafeFile(dir: File, private val name: String) {
    private val main = AtomicFile(File(dir, name))
    private val backup = File(dir, "$name.backup")

    /** The newest version that can be read: the file itself, else its backup. */
    fun <T> read(parse: (String) -> T): Saved<T> {
        val newest = attempt(parse) { String(main.readFully(), Charsets.UTF_8) }
        if (newest is Attempt.Ok) return Saved.Read(newest.value)
        // Moved aside, so the next write can neither replace it nor turn it into the backup.
        if (newest is Attempt.Bad) keepAside(main.baseFile)
        return when (val older = attempt(parse) { backup.readText(Charsets.UTF_8) }) {
            is Attempt.Ok -> Saved.Read(older.value)
            is Attempt.Bad -> {
                keepAside(backup)
                Saved.Damaged
            }
            Attempt.Missing -> if (newest is Attempt.Bad) Saved.Damaged else Saved.None
        }
    }

    /** Replaces the saved version. Throws IOException when the new version did not reach the storage. */
    fun write(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = main.startWrite()
        try {
            out.write(bytes)
            // finishWrite only logs a failed flush; done here, a failure stops the write.
            out.fd.sync()
        } catch (e: IOException) {
            main.failWrite(out)
            throw e
        }
        val base = main.baseFile
        // The version being replaced becomes the backup. If this rename fails, the older backup stays.
        if (base.exists()) base.renameTo(backup)
        main.finishWrite(out)
        // finishWrite only logs a failed rename, so check that the new version took the old one's place.
        if (!base.exists() || File(base.path + ".new").exists()) throw IOException("$name was not saved")
    }

    private sealed interface Attempt<out T> {
        data object Missing : Attempt<Nothing>
        data class Ok<T>(val value: T) : Attempt<T>
        data object Bad : Attempt<Nothing>
    }

    private fun <T> attempt(parse: (String) -> T, load: () -> String): Attempt<T> = try {
        Attempt.Ok(parse(load()))
    } catch (e: FileNotFoundException) {
        Attempt.Missing
    } catch (e: Exception) {
        Attempt.Bad
    }

    private fun keepAside(f: File) {
        f.renameTo(File(f.parentFile, "${f.name}.broken-${System.currentTimeMillis()}"))
    }
}
