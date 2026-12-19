package au.com.webauth.io

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

class DocumentValidationException(message: String) : IOException(message)

object DocumentValidation {
    private const val BUFFER_BYTES = 64 * 1024

    fun requireNonEmpty(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            throw DocumentValidationException("Downloaded document was empty.")
        }
    }

    fun requireExpectedLength(file: File, expectedLength: Long?) {
        if (expectedLength != null && expectedLength >= 0L && file.length() != expectedLength) {
            throw DocumentValidationException(
                "Downloaded document size did not match the server content length.",
            )
        }
    }

    fun requireSha256(file: File, expectedHex: String) {
        val expected = expectedHex.trim().lowercase()
        if (!Regex("[0-9a-f]{64}").matches(expected)) {
            throw DocumentValidationException("Server supplied an invalid document digest.")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) {
            throw DocumentValidationException("Downloaded document digest did not match.")
        }
    }

    /** Minimal structural check: PDF header and a trailing EOF marker. */
    fun requirePdf(file: File) {
        requireNonEmpty(file)
        val size = file.length()
        if (size < 8L) {
            throw DocumentValidationException("Downloaded document is not a valid PDF.")
        }
        val header = ByteArray(5)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < header.size) {
                val read = input.read(header, offset, header.size - offset)
                if (read < 0) break
                offset += read
            }
        }
        if (String(header, Charsets.US_ASCII) != "%PDF-") {
            throw DocumentValidationException("Downloaded document is not a valid PDF.")
        }
        val tailLength = minOf(size, 2048L).toInt()
        val tail = ByteArray(tailLength)
        FileInputStream(file).use { input ->
            input.channel.position(size - tailLength)
            var offset = 0
            while (offset < tail.size) {
                val read = input.read(tail, offset, tail.size - offset)
                if (read < 0) break
                offset += read
            }
        }
        if (!String(tail, Charsets.ISO_8859_1).contains("%%EOF")) {
            throw DocumentValidationException("Downloaded document is incomplete (missing PDF EOF).")
        }
    }
}
