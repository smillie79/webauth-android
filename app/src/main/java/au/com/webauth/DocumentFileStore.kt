package au.com.webauth

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import au.com.webauth.consistency.DocumentIdentifierPolicy
import au.com.webauth.consistency.OperationScope
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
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

    /** Unique temporary download target; moved to its immutable path only after validation. */
    fun newDownloadTempFile(): File {
        val dir = File(cacheDir, SIGNED_DIR).apply { mkdirs() }
        return File(dir, ".download-${UUID.randomUUID()}.part")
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

    /**
     * D-55/D-57: every downloaded revision has its own immutable path derived
     * from the complete account scope, document identifier and revision. Two
     * identifiers such as "abc.123" and "abc123" cannot collide, and an older
     * revision is never overwritten by a newer publication.
     */
    fun publishedDocumentFile(scope: OperationScope, documentId: String, revision: Int): File {
        require(revision > 0) { "revision must be positive" }
        val relative = publishedDocumentRelativePath(scope, documentId, revision)
        val target = File(File(cacheDir, SIGNED_DIR), relative).canonicalFile
        val parent = target.parentFile ?: throw IllegalStateException("Invalid document path.")
        return targetInside(parent, target.name)
    }

    /** Account-isolated path for a downloaded shared PDF. */
    fun sharedDocumentFile(accountId: String?, shareId: String): File {
        val relative = sharedDocumentRelativePath(accountId, shareId)
        val target = File(File(cacheDir, SIGNED_DIR), relative).canonicalFile
        val parent = target.parentFile ?: throw IllegalStateException("Invalid shared document path.")
        return targetInside(parent, target.name)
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

    /**
     * D-55: remove stale files under signed-documents/ only when no committed
     * publication record references them. Referenced immutable revision files
     * are preserved regardless of age; orphans from an interrupted publication
     * are removed independently on a later pass.
     */
    fun cleanStaleDocuments(
        nowMillis: Long,
        ageMillis: Long = ONE_DAY_MS,
        referencedPaths: Set<String> = emptySet(),
    ) {
        val root = File(cacheDir, SIGNED_DIR)
        if (!root.isDirectory) return
        val referenced = referencedPaths.mapNotNull { path ->
            runCatching { File(path).canonicalPath }.getOrNull()
        }.toSet()
        val cutoff = nowMillis - ageMillis
        val candidates = mutableListOf<File>()
        root.walkTopDown().forEach { file ->
            if (file.isFile && (file.name.endsWith(".pdf") || file.name.endsWith(".part"))) {
                candidates.add(file)
            }
        }
        // Folders this pass emptied (and their parents) may be removed now.
        val emptiedHere = mutableSetOf<File>()
        for (file in candidates) {
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
            if (canonical in referenced) continue
            if (file.lastModified() <= cutoff && file.delete()) {
                var parent = file.parentFile
                while (parent != null && parent != root) {
                    emptiedHere.add(parent)
                    parent = parent.parentFile
                }
            }
        }
        // Any other empty folder must itself be stale. A folder created moments
        // ago by a download that is about to move its file in must survive, or
        // that publication fails with a missing directory.
        root.walkBottomUp().forEach { file ->
            if (file.isDirectory && file != root &&
                (file in emptiedHere || file.lastModified() <= cutoff) &&
                file.listFiles()?.isEmpty() == true
            ) {
                file.delete()
            }
        }
    }

    companion object {
        const val PENDING_DIR = "pending-signing"
        const val SIGNED_DIR = "signed-documents"
        private const val ONE_HOUR_MS = 60 * 60 * 1000L
        private const val ONE_DAY_MS = 24 * 60 * 60 * 1000L

        private fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun accountDirectoryName(accountId: String, vaultId: String): String =
            "account-" + sha256Hex("${accountId.trim().lowercase()}\u0000$vaultId")

        fun documentDirectoryName(documentId: String): String =
            "document-" + sha256Hex(documentId)

        fun publishedDocumentRelativePath(
            scope: OperationScope,
            documentId: String,
            revision: Int,
        ): String {
            DocumentIdentifierPolicy.requireValid(documentId)
            require(revision > 0) { "revision must be positive" }
            return "accounts/${accountDirectoryName(scope.accountId, scope.vaultId)}/" +
                "documents/${documentDirectoryName(documentId)}/revision-$revision.pdf"
        }

        fun sharedDocumentRelativePath(accountId: String?, shareId: String): String {
            require(shareId.isNotBlank()) { "shareId must not be blank" }
            return "accounts/${accountDirectoryName(accountId.orEmpty(), "shares")}/" +
                "shared/${sha256Hex(shareId)}.pdf"
        }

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
