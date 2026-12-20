package au.com.webauth

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.OperationScope
import au.com.webauth.debug.StageTestProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DocumentFileStoreInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun stageStreamWritesPrivateFileAndDeleteIsScopedToPendingDirectory() {
        val store = DocumentFileStore(context)
        val payload = ByteArray(2048) { (it % 251).toByte() }
        val staged = store.stageStream(ByteArrayInputStream(payload), "test.pdf", "application/pdf")
        val stagedFile = File(staged.path)
        assertTrue(stagedFile.isFile)
        assertArrayEquals(payload, stagedFile.readBytes())

        val outside = File(context.cacheDir, "keep-${UUID.randomUUID()}.txt").apply { writeText("keep") }
        try {
            store.deletePendingFile(outside.absolutePath)
            assertTrue("deletePendingFile must not delete outside pending dir", outside.exists())
            store.deletePendingFile(staged.path)
            assertFalse(stagedFile.exists())
        } finally {
            outside.delete()
        }
    }

    @Test
    fun stalePendingCleanupRemovesOldFilesAndKeepsFreshOnes() {
        val store = DocumentFileStore(context)
        val old = store.newPendingFile("old-").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        }
        val fresh = store.newPendingFile("fresh-").apply { writeBytes(byteArrayOf(2)) }
        try {
            store.cleanStalePendingUploads(System.currentTimeMillis())
            assertFalse(old.exists())
            assertTrue(fresh.exists())
        } finally {
            old.delete()
            fresh.delete()
        }
    }

    @Test
    fun signedDocumentTargetRejectsTraversal() {
        val store = DocumentFileStore(context)
        val error = runCatching { store.signedDocumentFile("../escape.pdf") }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }

    @Test
    fun publishedPathsAreDistinctOnDiskAndCleanupPreservesCommittedReference() {
        val store = DocumentFileStore(context)
        val account = OperationScope("files@example.test", "signing:v1")
        val dotted = store.publishedDocumentFile(account, "abc.123", 12)
        val plain = store.publishedDocumentFile(account, "abc123", 12)
        val otherAccount = store.publishedDocumentFile(
            OperationScope("other@example.test", "signing:v1"),
            "abc.123",
            12,
        )
        dotted.writeText("dotted")
        plain.writeText("plain")
        otherAccount.writeText("other")
        try {
            assertNotEquals(dotted.canonicalPath, plain.canonicalPath)
            assertNotEquals(dotted.canonicalPath, otherAccount.canonicalPath)
            val oldTime = System.currentTimeMillis() - 10_000L
            listOf(dotted, plain, otherAccount).forEach { it.setLastModified(oldTime) }
            store.cleanStaleDocuments(
                nowMillis = System.currentTimeMillis(),
                ageMillis = 0,
                referencedPaths = setOf(dotted.path),
            )
            assertTrue("committed reference must be kept regardless of age", dotted.exists())
            assertFalse("unreferenced colliding identifier file is cleaned", plain.exists())
            assertFalse("other account's unreferenced file is cleaned", otherAccount.exists())
            store.cleanStaleDocuments(
                nowMillis = System.currentTimeMillis(),
                ageMillis = 0,
                referencedPaths = emptySet(),
            )
            assertFalse(dotted.exists())
        } finally {
            dotted.delete()
            plain.delete()
            otherAccount.delete()
        }
    }

    @Test
    fun r11CleanupKeepsFreshEmptyFolderForAnInFlightPublication() {
        val store = DocumentFileStore(context)
        val scope = OperationScope("r11-folder@example.test", "signing:v1")
        // publishedDocumentFile creates the folder; the file is moved in later.
        val target = store.publishedDocumentFile(scope, "doc-in-flight", 1)
        val folder = target.parentFile!!
        try {
            assertTrue(folder.isDirectory)
            store.cleanStaleDocuments(nowMillis = System.currentTimeMillis())
            assertTrue("a fresh empty folder must survive a normal cleanup pass", folder.isDirectory)
            folder.setLastModified(System.currentTimeMillis() - 2 * 24 * 60 * 60 * 1000L)
            store.cleanStaleDocuments(nowMillis = System.currentTimeMillis())
            assertFalse("a stale empty folder is removed", folder.exists())
        } finally {
            target.delete()
            folder.delete()
        }
    }

    @Test
    fun stageDocumentReadsDisplayMetadataMimeAndRejectsOversizeOrMissingStream() {
        val payload = "%PDF-1.4 test".toByteArray()
        val uri = Uri.parse("content://${context.packageName}.stagetest/doc")
        StageTestProvider.reset()
        StageTestProvider.displayName = "report.pdf"
        StageTestProvider.reportedSize = payload.size.toLong()
        StageTestProvider.mimeType = "application/pdf"
        StageTestProvider.content = payload
        try {
            val staged = DocumentFileStore(context).stageDocument(uri)
            try {
                assertEquals("report.pdf", staged.name)
                assertEquals("application/pdf", staged.mime)
                assertArrayEquals(payload, File(staged.path).readBytes())
            } finally {
                File(staged.path).delete()
            }

            StageTestProvider.reportedSize = BoundedIo.MAX_DOCUMENT_BYTES + 1
            val tooLarge = runCatching {
                DocumentFileStore(context).stageDocument(uri)
            }.exceptionOrNull()
            assertTrue(tooLarge is BoundedIo.TooLargeException)

            StageTestProvider.reset()
            StageTestProvider.reportedSize = 0L
            StageTestProvider.mimeType = null
            val missing = runCatching {
                DocumentFileStore(context).stageDocument(uri)
            }.exceptionOrNull()
            assertTrue(missing is IllegalStateException)
        } finally {
            StageTestProvider.reset()
        }
    }

    @Test
    fun signedAndSharedDocumentFilePathsStayInsideStore() {
        val store = DocumentFileStore(context)
        val signed = store.signedDocumentFile("signed-${UUID.randomUUID()}.pdf")
        assertTrue(signed.canonicalPath.contains("signed-documents"))
        val shared = store.sharedDocumentFile("account@example.test", "share-${UUID.randomUUID()}")
        assertTrue(shared.canonicalPath.contains("signed-documents"))
        assertTrue(shared.name.endsWith(".pdf"))
    }
}
