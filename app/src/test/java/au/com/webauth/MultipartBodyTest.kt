package au.com.webauth

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

class MultipartBodyTest {
    private val directory = File(
        System.getProperty("java.io.tmpdir"),
        "webauth-multipart-test-${UUID.randomUUID()}",
    )

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun streamsFieldsAndFilesWithMatchingSha256() {
        val document = File(directory, "input.pdf").apply {
            directory.mkdirs()
            writeBytes(ByteArray(200_000) { (it % 251).toByte() })
        }
        val expectedContent = "hello"
        val body = MultipartBody.write(directory, "body-") { out ->
            MultipartBody.writeField(out, "BOUNDARY", "title", expectedContent)
            MultipartBody.writeFilePart(
                out, "BOUNDARY", "file", "input.pdf", "application/pdf",
                document, BoundedIo.MAX_DOCUMENT_BYTES,
            )
            MultipartBody.writeClosing(out, "BOUNDARY")
        }
        try {
            val bytes = body.file.readBytes()
            val text = String(bytes, Charsets.UTF_8)
            assertTrue(text.contains("name=\"title\"\r\n\r\nhello\r\n"))
            assertTrue(text.contains("filename=\"input.pdf\""))
            assertTrue(text.endsWith("--BOUNDARY--\r\n"))
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            assertEquals(body.sha256Hex, digest.joinToString("") { "%02x".format(it) })
        } finally {
            body.delete()
        }
        assertFalse(body.file.exists())
    }

    @Test
    fun sanitisesHeaderValuesAndFilenames() {
        val photo = File(directory, "photo.jpg").apply {
            directory.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val body = MultipartBody.write(directory, "body-") { out ->
            MultipartBody.writeField(out, "B", "note", "a\r\nInjected: yes")
            MultipartBody.writeFilePart(out, "B", "photos", "bad\"name\r\n.jpg", "image/jpeg", photo, 100)
            MultipartBody.writeClosing(out, "B")
        }
        try {
            val text = String(body.file.readBytes(), Charsets.UTF_8)
            assertTrue(text.contains("Injected: yes\r\n")) // stays in the field value, not a new header
            assertTrue(text.contains("filename=\"bad'name.jpg\""))
            assertFalse(text.contains("Content-Disposition: form-data; name=\"x\""))
        } finally {
            body.delete()
        }
    }

    @Test
    fun rejectsFileLargerThanLimitWithoutLeavingTempFile() {
        val large = File(directory, "large.bin").apply {
            directory.mkdirs()
            writeBytes(ByteArray(64) { 7 })
        }
        val before = directory.listFiles()?.size ?: 0
        val error = runCatching {
            MultipartBody.write(directory, "body-") { out ->
                MultipartBody.writeFilePart(out, "B", "file", "large.bin", "application/octet-stream", large, 10)
            }
        }.exceptionOrNull()
        assertTrue(error is BoundedIo.TooLargeException)
        assertEquals(before, directory.listFiles()?.size ?: 0)
    }

    @Test
    fun writeFailureDeletesPartialTempFile() {
        val before = directory.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        val error = runCatching {
            MultipartBody.write(directory, "body-") { out ->
                out.write("partial".toByteArray())
                throw IOException("synthetic failure")
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        val after = directory.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        assertArrayEquals(before.toTypedArray(), after.toTypedArray())
    }
}
