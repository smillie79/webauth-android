package au.com.webauth.io

import au.com.webauth.BoundedIo
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AtomicReplaceUnavailableException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Atomic file replacement. A completed file is fully written and fsynced to a
 * temporary file in the destination directory, then atomically renamed over the
 * destination. If atomic replacement cannot be guaranteed, the existing file is
 * preserved and the operation fails; there is no delete-then-copy fallback.
 */
object AtomicFiles {
    private const val BUFFER_BYTES = 64 * 1024
    private const val CLOCK_BACKWARDS_TOLERANCE_MS = 5 * 60 * 1000L

    fun replaceFromInput(
        input: InputStream,
        target: File,
        maxBytes: Long,
        validate: (File) -> Unit = {},
    ): File = writeAtomically(target, validate) { out -> BoundedIo.copy(input, out, maxBytes) }

    fun writeAtomically(
        target: File,
        validate: (File) -> Unit = {},
        write: (OutputStream) -> Unit,
    ): File {
        val absoluteTarget = target.absoluteFile
        val parent = absoluteTarget.parentFile
            ?: throw IOException("Destination has no parent directory: $target")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create destination directory: $parent")
        }
        val prefix = "." + absoluteTarget.name.take(32).ifBlank { "file" } + "."
        val temp = File.createTempFile(prefix, ".tmp", parent)
        try {
            FileOutputStream(temp).use { fileOut ->
                val buffered = BufferedOutputStream(fileOut, BUFFER_BYTES)
                write(buffered)
                buffered.flush()
                fileOut.fd.sync()
            }
            // Validate the completed temporary file before it can replace anything.
            validate(temp)
            moveAtomically(temp, absoluteTarget)
            return absoluteTarget
        } catch (exc: Throwable) {
            runCatching { temp.delete() }
            throw exc
        }
    }

    internal fun moveAtomically(
        temp: File,
        target: File,
        move: (File, File) -> Unit = { from, to ->
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        },
    ) {
        try {
            move(temp, target)
        } catch (exc: AtomicMoveNotSupportedException) {
            throw AtomicReplaceUnavailableException(
                "Atomic replacement is not supported for this destination; the existing file was preserved.",
                exc,
            )
        } catch (exc: IOException) {
            throw AtomicReplaceUnavailableException(
                "Atomic replacement failed; the existing file was preserved.",
                exc,
            )
        }
    }

    /**
     * Delete only unowned stale temp files. Files referenced by active operations
     * are never deleted by age (even if the clock moves forward by years), and
     * files whose timestamps are in the future after a clock rollback are skipped.
     */
    fun cleanupStaleTemps(
        directory: File,
        nowMillis: Long,
        maxAgeMillis: Long,
        protectedPaths: Set<String> = emptySet(),
    ): Int {
        if (!directory.isDirectory) return 0
        val canonicalProtected = protectedPaths.mapNotNullTo(mutableSetOf()) { path ->
            runCatching { File(path).canonicalPath }.getOrNull()
        }
        var deleted = 0
        directory.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.endsWith(".tmp")) return@forEach
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (canonical in canonicalProtected) return@forEach
            val modified = file.lastModified()
            if (modified > nowMillis + CLOCK_BACKWARDS_TOLERANCE_MS) return@forEach
            if (nowMillis - modified >= maxAgeMillis) {
                if (file.delete()) deleted++
            }
        }
        return deleted
    }
}
