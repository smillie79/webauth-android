package au.com.webauth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class BoundedIoTest {
    @Test
    fun readsWithinTheLimit() {
        val payload = ByteArray(1024) { it.toByte() }
        val result = ByteArrayInputStream(payload).use { BoundedIo.readBytes(it, payload.size.toLong()) }
        assertArrayEquals(payload, result)
    }

    @Test
    fun rejectsInputThatExceedsTheLimit() {
        val payload = ByteArray(65) { 1 }
        try {
            ByteArrayInputStream(payload).use { BoundedIo.readBytes(it, 64) }
            fail("Expected TooLargeException")
        } catch (exc: BoundedIo.TooLargeException) {
            assertEquals(64, exc.limitBytes)
        }
    }

    @Test
    fun readsAFileWithinTheLimit() {
        val file = Files.createTempFile("bounded-io-", ".bin").toFile()
        try {
            file.writeBytes(ByteArray(128) { 7 })
            assertEquals(128, BoundedIo.readFile(file, 128).size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun copyToFileDeletesAPartialTargetWhenTooLarge() {
        val dir = Files.createTempDirectory("bounded-copy-").toFile()
        val target = File(dir, "too-large.bin")
        try {
            try {
                ByteArrayInputStream(ByteArray(33) { 3 }).use {
                    BoundedIo.copyToFile(it, target, 32)
                }
                fail("Expected TooLargeException")
            } catch (_: BoundedIo.TooLargeException) {
                assertFalse(target.exists())
            }
        } finally {
            target.delete()
            dir.delete()
        }
    }

    @Test
    fun jsonLimitIsSmallerThanTheDocumentDownloadLimit() {
        assertTrue(BoundedIo.MAX_JSON_BYTES < BoundedIo.MAX_RESPONSE_BYTES)
        assertTrue(BoundedIo.MAX_PHOTO_BYTES <= BoundedIo.MAX_DOCUMENT_BYTES)
    }
}
