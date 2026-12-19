package au.com.webauth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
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
}
