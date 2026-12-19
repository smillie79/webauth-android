package au.com.webauth

import au.com.webauth.io.DocumentValidation
import au.com.webauth.io.DocumentValidationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class DocumentValidationTest {
    private val directory = File(
        System.getProperty("java.io.tmpdir"),
        "webauth-docvalidate-${UUID.randomUUID()}",
    )

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun file(name: String, content: ByteArray): File {
        directory.mkdirs()
        return File(directory, name).apply { writeBytes(content) }
    }

    private fun validPdf(extra: String = ""): ByteArray =
        ("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n$extra\ntrailer\n<<>>\n%%EOF\n").toByteArray()

    @Test
    fun rejectsEmptyHtmlAndTruncatedPdfButAcceptsValidPdf() {
        assertThrows(DocumentValidationException::class.java) {
            DocumentValidation.requirePdf(file("empty.pdf", ByteArray(0)))
        }
        assertThrows(DocumentValidationException::class.java) {
            DocumentValidation.requirePdf(file("error.pdf", "<html><body>error</body></html>".toByteArray()))
        }
        assertThrows(DocumentValidationException::class.java) {
            DocumentValidation.requirePdf(file("truncated.pdf", "%PDF-1.4\n1 0 obj\n".toByteArray()))
        }
        DocumentValidation.requirePdf(file("valid.pdf", validPdf()))
    }

    @Test
    fun checksExpectedLengthAndDigest() {
        val bytes = validPdf("payload")
        val pdf = file("doc.pdf", bytes)
        DocumentValidation.requireExpectedLength(pdf, bytes.size.toLong())
        DocumentValidation.requireExpectedLength(pdf, null)
        assertThrows(DocumentValidationException::class.java) {
            DocumentValidation.requireExpectedLength(pdf, bytes.size + 1L)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        DocumentValidation.requireSha256(pdf, digest)
        assertThrows(DocumentValidationException::class.java) {
            DocumentValidation.requireSha256(pdf, "0".repeat(64))
        }
    }
}
