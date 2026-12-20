package au.com.webauth

import au.com.webauth.io.AtomicFiles
import au.com.webauth.io.AtomicReplaceUnavailableException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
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

    @Test
    fun parentlessAndUncreatableDestinationsFailBeforeWriting() {
        val parentless = runCatching {
            AtomicFiles.writeAtomically(File("/")) { }
        }.exceptionOrNull()
        assertTrue(parentless is IOException)

        val uncreatable = File("/dev/null/webauth-${UUID.randomUUID()}/target.pdf")
        val directoryError = runCatching {
            AtomicFiles.writeAtomically(uncreatable) { }
        }.exceptionOrNull()
        assertTrue(directoryError is IOException)
        assertTrue(directoryError!!.message.orEmpty().contains("destination directory"))
    }

    @Test
    fun moveFailurePreservesExistingDestinationAndCleansTemp() {
        directory.mkdirs()
        val targetDir = File(directory, "existing-target").apply { mkdirs() }
        val keeper = File(targetDir, "keep.txt").apply { writeText("keep") }
        val error = runCatching {
            AtomicFiles.writeAtomically(targetDir) { out -> out.write("new".toByteArray()) }
        }.exceptionOrNull()
        assertTrue("expected atomic replacement failure, got $error", error is AtomicReplaceUnavailableException)
        assertTrue(keeper.exists())
        assertEquals("keep", keeper.readText())
        assertFalse(directory.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun moveAtomicallyClassifiesUnsupportedAndIoFailures() {
        val temp = File(directory.apply { mkdirs() }, "temp.tmp").apply { writeText("x") }
        val target = File(directory, "target.pdf")
        val unsupported = runCatching {
            AtomicFiles.moveAtomically(temp, target) { _, _ ->
                throw AtomicMoveNotSupportedException(null, null, "simulated")
            }
        }.exceptionOrNull()
        assertTrue(unsupported is AtomicReplaceUnavailableException)
        assertTrue(unsupported!!.message.orEmpty().contains("not supported"))

        val failed = runCatching {
            AtomicFiles.moveAtomically(temp, target) { _, _ ->
                throw IOException("simulated move failure")
            }
        }.exceptionOrNull()
        assertTrue(failed is AtomicReplaceUnavailableException)
        assertTrue(failed!!.message.orEmpty().contains("failed"))
    }

    @Test
    fun cleanupIgnoresNonDirectoryAndUsesDefaultProtectedPaths() {
        assertEquals(0, AtomicFiles.cleanupStaleTemps(File(directory, "missing"), 10_000L, 1_000L))
        directory.mkdirs()
        val now = 10_000_000_000L
        val stale = File(directory, "default-protected.tmp").apply {
            writeText("stale")
            setLastModified(now - 10_000L)
        }
        assertEquals(1, AtomicFiles.cleanupStaleTemps(directory, now, 1_000L))
        assertFalse(stale.exists())
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        AtomicFiles.replaceFromInput(ByteArrayInputStream(bytes), file, maxBytes = bytes.size.toLong().coerceAtLeast(1L))
    }
}
