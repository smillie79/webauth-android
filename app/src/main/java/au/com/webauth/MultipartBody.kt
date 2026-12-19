package au.com.webauth

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * Builds a multipart request body in a private temporary file by streaming
 * source files through a fixed-size buffer, rather than holding documents in
 * byte arrays. The SHA-256 of the final body is computed while writing so the
 * request can be device-signed before it is sent.
 */
class MultipartBody private constructor(
    val file: File,
    val sha256Hex: String,
) {
    fun delete() {
        runCatching { file.delete() }
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private val CRLF = "\r\n".toByteArray(Charsets.UTF_8)

        fun write(
            directory: File,
            prefix: String,
            write: (OutputStream) -> Unit,
        ): MultipartBody {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Could not create the temporary upload directory.")
            }
            val file = File.createTempFile(prefix, ".tmp", directory)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                DigestOutputStream(
                    BufferedOutputStream(FileOutputStream(file), BUFFER_BYTES),
                    digest,
                ).use { out -> write(out) }
                return MultipartBody(file, digest.digest().toHex())
            } catch (exc: Exception) {
                runCatching { file.delete() }
                throw exc
            }
        }

        fun writeField(out: OutputStream, boundary: String, name: String, value: String) {
            val header = "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"${safe(name)}\"\r\n\r\n" +
                "${safe(value)}\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
        }

        fun writeFilePart(
            out: OutputStream,
            boundary: String,
            name: String,
            filename: String,
            mimeType: String,
            source: File,
            maxBytes: Long,
        ) {
            if (!source.isFile) {
                throw IllegalStateException("The selected file is no longer available.")
            }
            if (source.length() > maxBytes) {
                throw BoundedIo.TooLargeException(maxBytes)
            }
            val header = "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"${safe(name)}\"; filename=\"${safe(filename)}\"\r\n" +
                "Content-Type: ${safe(mimeType)}\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            source.inputStream().use { input ->
                BoundedIo.copy(input, out, maxBytes)
            }
            out.write(CRLF)
        }

        fun writeClosing(out: OutputStream, boundary: String) {
            out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        }

        private fun safe(value: String): String =
            value.replace("\r", "").replace("\n", "").replace("\"", "'")
    }
}

private fun ByteArray.toHex(): String {
    val out = StringBuilder(size * 2)
    for (byte in this) {
        out.append(HEX[(byte.toInt() ushr 4) and 0x0F])
        out.append(HEX[byte.toInt() and 0x0F])
    }
    return out.toString()
}

private const val HEX = "0123456789abcdef"
