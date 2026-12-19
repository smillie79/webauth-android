package au.com.webauth

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.util.UUID

data class StagedDocument(
    val path: String,
    val name: String,
    val mime: String,
)

/**
 * Owns private file staging, download targets and stale-file cleanup for the
 * documents screen. All methods that touch provider/file I/O must be called
 * from a background dispatcher.
 */
class DocumentFileStore(private val context: Context) {
    private val cacheDir: File get() = context.cacheDir

    fun pendingDirectory(): File = File(cacheDir, PENDING_DIR)

    fun newPendingFile(prefix: String): File {
        val dir = pendingDirectory().apply { mkdirs() }
        return File(dir, "$prefix${System.currentTimeMillis()}-${UUID.randomUUID()}.bin")
    }

    fun stageDocument(uri: Uri): StagedDocument {
        val resolver = context.contentResolver
        var name = "document.pdf"
        var size = 0L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
            }
        }
        if (size > BoundedIo.MAX_DOCUMENT_BYTES) {
            throw BoundedIo.TooLargeException(BoundedIo.MAX_DOCUMENT_BYTES)
        }
        val mime = resolver.getType(uri)
            ?: if (name.lowercase().endsWith(".pdf")) "application/pdf" else "image/*"
        val target = newPendingFile("upload-")
        val input = resolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read that document.")
        input.use { BoundedIo.copyToFile(it, target, BoundedIo.MAX_DOCUMENT_BYTES) }
        return StagedDocument(target.absolutePath, name, mime)
    }

    fun stageStream(input: InputStream, name: String, mime: String): StagedDocument {
        val target = newPendingFile("upload-")
        input.use { BoundedIo.copyToFile(it, target, BoundedIo.MAX_DOCUMENT_BYTES) }
        return StagedDocument(target.absolutePath, name, mime)
    }

    /** Return a path inside signed-documents/; traversal outside it is rejected. */
    fun signedDocumentFile(filename: String): File {
        val dir = File(cacheDir, SIGNED_DIR)
        return targetInside(dir, filename)
    }

    fun deletePendingFile(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val dir = pendingDirectory().canonicalFile
            val file = File(path).canonicalFile
            if (file.path.startsWith(dir.path + File.separator)) file.delete()
        }
    }

    fun deleteSelfieFile(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val dir = cacheDir.canonicalFile
            val file = File(path).canonicalFile
            if (file.parentFile?.path == dir.path &&
                file.name.startsWith("signing-") &&
                file.name.endsWith(".jpg")
            ) {
                file.delete()
            }
        }
    }

    fun cleanStaleSelfies(nowMillis: Long, ageMillis: Long = ONE_HOUR_MS) {
        val cutoff = nowMillis - ageMillis
        cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith("signing-") &&
                file.name.endsWith(".jpg") && file.lastModified() < cutoff
        }?.forEach { it.delete() }
    }

    fun cleanStalePendingUploads(nowMillis: Long, ageMillis: Long = ONE_HOUR_MS) {
        val cutoff = nowMillis - ageMillis
        pendingDirectory().listFiles { file ->
            file.isFile && file.lastModified() < cutoff
        }?.forEach { it.delete() }
    }

    fun cleanStaleDocuments(nowMillis: Long, ageMillis: Long = ONE_DAY_MS) {
        val cutoff = nowMillis - ageMillis
        File(cacheDir, SIGNED_DIR).listFiles { file ->
            file.isFile && file.name.endsWith(".pdf") && file.lastModified() < cutoff
        }?.forEach { it.delete() }
    }

    companion object {
        const val PENDING_DIR = "pending-signing"
        const val SIGNED_DIR = "signed-documents"
        private const val ONE_HOUR_MS = 60 * 60 * 1000L
        private const val ONE_DAY_MS = 24 * 60 * 60 * 1000L

        fun safeComponent(value: String, fallback: String): String =
            value.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                .take(80)
                .ifBlank { fallback }

        fun targetInside(directory: File, filename: String): File {
            directory.mkdirs()
            val canonicalDir = directory.canonicalFile
            val target = File(canonicalDir, filename).canonicalFile
            if (target.parentFile?.path != canonicalDir.path) {
                throw IllegalStateException("Invalid document name.")
            }
            return target
        }
    }
}
