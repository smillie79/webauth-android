package au.com.webauth

import au.com.webauth.io.AtomicFiles
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID

class AtomicFilesTest {
    private val directory = File(
        System.getProperty("java.io.tmpdir"),
        "webauth-atomic-test-${UUID.randomUUID()}",
    )

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun target(): File {
        directory.mkdirs()
        return File(directory, "signed.pdf")
    }

    @Test
    fun successfulReplacementPublishesNewContentAndCleansTempFile() {
        val file = target()
        atomicWrite(file, "old".toByteArray())
        atomicWrite(file, "new-content".toByteArray())

        assertArrayEquals("new-content".toByteArray(), file.readBytes())
        assertFalse(directory.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun failedReplacementPreservesPreviousFileAndCleansTempFile() {
        val file = target()
        atomicWrite(file, "original".toByteArray())

        val error = runCatching {
            AtomicFiles.replaceFromInput(
                ByteArrayInputStream(ByteArray(64) { 9 }),
                file,
                maxBytes = 10,
            )
        }.exceptionOrNull()
        assertTrue(error is BoundedIo.TooLargeException)
        assertArrayEquals("original".toByteArray(), file.readBytes())
        assertFalse(directory.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun exceptionDuringWritePreservesPreviousFile() {
        val file = target()
        atomicWrite(file, "original".toByteArray())

        val error = runCatching {
            AtomicFiles.writeAtomically(file) { out ->
                out.write("partial".toByteArray())
                throw IOException("connection dropped")
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertArrayEquals("original".toByteArray(), file.readBytes())
        assertFalse(directory.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun validationFailureBeforeMovePreservesPreviousFileAndRemovesTemp() {
        val file = target()
        atomicWrite(file, "valid-previous".toByteArray())

        val error = runCatching {
            AtomicFiles.writeAtomically(
                target = file,
                validate = { throw au.com.webauth.io.DocumentValidationException("empty or invalid") },
            ) { out -> out.write("not-a-pdf".toByteArray()) }
        }.exceptionOrNull()

        assertTrue(error is au.com.webauth.io.DocumentValidationException)
        assertArrayEquals("valid-previous".toByteArray(), file.readBytes())
        assertFalse(directory.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun cleanupRemovesStaleUnownedTempsButPreservesProtectedAndFutureFiles() {
        directory.mkdirs()
        val now = 10_000_000_000L
        val stale = File(directory, "old.tmp").apply {
            writeText("old")
            setLastModified(now - 60 * 60 * 1000L)
        }
        val protected = File(directory, "active.tmp").apply {
            writeText("active")
            setLastModified(now - 60 * 60 * 1000L)
        }
        val future = File(directory, "future.tmp").apply {
            writeText("fresh")
            // Simulates a wall clock moved backwards by a day.
            setLastModified(now + 24 * 60 * 60 * 1000L)
        }
        val finalDoc = File(directory, "final.pdf").apply {
            writeText("keep")
            setLastModified(now - 24 * 60 * 60 * 1000L)
        }

        val deleted = AtomicFiles.cleanupStaleTemps(
            directory = directory,
            nowMillis = now,
            maxAgeMillis = 30 * 60 * 1000L,
            protectedPaths = setOf(protected.absolutePath),
        )

        assertEquals(1, deleted)
        assertFalse(stale.exists())
        assertTrue(protected.exists())
        assertTrue(future.exists())
        assertTrue(finalDoc.exists())
    }

    @Test
    fun activeProtectedTempsSurviveClockMovedForwardYears() {
        directory.mkdirs()
        val now = 10_000_000_000L
        val active = File(directory, "operation.tmp").apply {
            writeText("active")
            setLastModified(now)
        }
        val yearsLater = now + 10L * 365 * 24 * 60 * 60 * 1000L
        val deleted = AtomicFiles.cleanupStaleTemps(
            directory,
            nowMillis = yearsLater,
            maxAgeMillis = 60 * 60 * 1000L,
            protectedPaths = setOf(active.absolutePath),
        )
        assertEquals(0, deleted)
        assertTrue(active.exists())
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        AtomicFiles.replaceFromInput(ByteArrayInputStream(bytes), file, maxBytes = bytes.size.toLong().coerceAtLeast(1L))
    }
}
