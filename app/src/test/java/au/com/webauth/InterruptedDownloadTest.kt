package au.com.webauth

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * D-23 / D-15: document downloads interrupted over a real HTTP connection
 * (local raw ServerSocket) must never replace the previous copy or leave a
 * temporary file behind; a complete, valid download replaces it atomically.
 */
class InterruptedDownloadTest {
    private lateinit var server: ServerSocket
    private lateinit var serverThread: Thread
    private val serverFailure = AtomicReference<Throwable?>(null)
    private lateinit var dir: File
    private lateinit var target: File
    private val previous = pdf("previous copy")
    private val fresh = pdf("fresh copy " + "x".repeat(4000))

    private fun pdf(body: String): ByteArray =
        ("%PDF-1.4\n1 0 obj\n<< /Note ($body) >>\nendobj\ntrailer\n<<>>\n%%EOF\n").toByteArray()

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("download").toFile()
        target = File(dir, "document.pdf")
        target.writeBytes(previous)
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverThread = thread(start = true, name = "local-http") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = BufferedInputStream(socket.getInputStream())
                    val requestLine = readHttpLine(input)
                    while (true) {
                        if (readHttpLine(input).isEmpty()) break
                    }
                    val path = requestLine.split(" ").getOrNull(1) ?: "/"
                    respond(path, socket.getOutputStream())
                }
            } catch (_: IOException) {
                // Closing the listener or dropping the client connection is expected.
            } catch (t: Throwable) {
                serverFailure.set(t)
            }
        }
    }

    @After
    fun tearDown() {
        server.close()
        serverThread.join(5_000)
        dir.deleteRecursively()
        serverFailure.get()?.let { throw AssertionError("local HTTP server failed", it) }
    }

    private fun readHttpLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) line.append(b.toChar())
        }
        return line.toString()
    }

    private fun writeHeaders(out: OutputStream, vararg extra: String) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Connection: close\r\n")
            for (h in extra) append(h).append("\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
    }

    private fun respond(path: String, out: OutputStream) {
        when (path) {
            // Full body declared, half sent, then the TCP connection is dropped.
            "/drop-fixed" -> {
                writeHeaders(out, "Content-Length: ${fresh.size}")
                out.write(fresh, 0, fresh.size / 2)
                out.flush()
            }
            // Chunked transfer cut off inside the first chunk, no terminating chunk.
            "/drop-chunked" -> {
                writeHeaders(out, "Transfer-Encoding: chunked")
                val half = fresh.copyOfRange(0, fresh.size / 2)
                out.write("${Integer.toHexString(half.size)}\r\n".toByteArray(Charsets.US_ASCII))
                out.write(half)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
            // Complete body whose advertised digest is wrong (e.g. truncated at a proxy).
            "/bad-digest" -> {
                writeHeaders(
                    out,
                    "Content-Length: ${fresh.size}",
                    "X-WebAuth-Document-SHA256: ${sha256(previous)}",
                )
                out.write(fresh)
                out.flush()
            }
            // Complete HTML error page served with 200 (captive portal style).
            "/html" -> {
                val body = "<html>Sign in to Wi-Fi</html>".toByteArray()
                writeHeaders(out, "Content-Length: ${body.size}")
                out.write(body)
                out.flush()
            }
            "/ok" -> {
                writeHeaders(
                    out,
                    "Content-Length: ${fresh.size}",
                    "X-WebAuth-Document-SHA256: ${sha256(fresh)}",
                )
                out.write(fresh)
                out.flush()
            }
            else -> throw IllegalArgumentException("Unknown path $path")
        }
    }

    private fun download(path: String): Result<File> = runCatching {
        val url = URL("http://127.0.0.1:${server.localPort}$path")
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 10_000
        try {
            val code = connection.responseCode
            VaultApi.receiveDocument(code, { connection.getHeaderField(it) }, connection.inputStream, target, 1_000_000L)
        } finally {
            connection.disconnect()
        }
    }

    private fun assertPreviousIntactAndNoTemps() {
        assertArrayEquals("previous copy must survive", previous, target.readBytes())
        assertEquals(listOf("document.pdf"), dir.list()!!.sorted())
    }

    @Test
    fun droppedFixedLengthTransferPreservesPreviousCopy() {
        assertTrue(download("/drop-fixed").isFailure)
        assertPreviousIntactAndNoTemps()
    }

    @Test
    fun droppedChunkedTransferPreservesPreviousCopy() {
        assertTrue(download("/drop-chunked").isFailure)
        assertPreviousIntactAndNoTemps()
    }

    @Test
    fun digestMismatchPreservesPreviousCopy() {
        val result = download("/bad-digest")
        assertTrue(result.exceptionOrNull() is VaultApiException)
        assertPreviousIntactAndNoTemps()
    }

    @Test
    fun nonPdfBodyPreservesPreviousCopy() {
        val result = download("/html")
        assertTrue(result.exceptionOrNull() is VaultApiException)
        assertPreviousIntactAndNoTemps()
    }

    @Test
    fun completeValidDownloadReplacesAtomically() {
        assertTrue(download("/ok").isSuccess)
        assertArrayEquals(fresh, target.readBytes())
        assertEquals(listOf("document.pdf"), dir.list()!!.sorted())
    }
}
