package au.com.webauth

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Bounded stream helpers for document and photograph I/O.
 *
 * File sizes are checked while streaming, so an unknown or dishonest content
 * provider size cannot cause an unbounded read into memory.
 */
object BoundedIo {
    const val MAX_DOCUMENT_BYTES = 30L * 1024 * 1024
    const val MAX_PHOTO_BYTES = 10L * 1024 * 1024
    const val MAX_RESPONSE_BYTES = 50L * 1024 * 1024
    const val MAX_JSON_BYTES = 4L * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    class TooLargeException(val limitBytes: Long) :
        IOException("The selected file is larger than ${limitBytes / (1024 * 1024)} MB.")

    fun readBytes(input: InputStream, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative." }
        val output = ByteArrayOutputStream()
        copy(input, output, maxBytes)
        return output.toByteArray()
    }

    /** Copy until EOF and return the byte count, failing before exceeding [maxBytes]. */
    fun copy(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        require(maxBytes >= 0) { "maxBytes must not be negative." }
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw TooLargeException(maxBytes)
            output.write(buffer, 0, read)
        }
        return total
    }

    fun readFile(file: File, maxBytes: Long): ByteArray =
        file.inputStream().use { readBytes(it, maxBytes) }

    /**
     * Stream to [target] up to [maxBytes]. A partial file is deleted if the
     * source is too large or fails mid-read.
     */
    fun copyToFile(input: InputStream, target: File, maxBytes: Long): Long {
        target.parentFile?.mkdirs()
        try {
            target.outputStream().use { output -> return copy(input, output, maxBytes) }
        } catch (exc: Exception) {
            runCatching { target.delete() }
            throw exc
        }
    }
}
