package au.com.webauth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

/**
 * D-23 / D-15: document downloads interrupted over a real HTTP connection
 * (local JDK HttpServer) must never replace the previous copy or leave a
 * temporary file behind; a complete, valid download replaces it atomically.
 */
class InterruptedDownloadTest {
    private lateinit var server: HttpServer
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
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // Full body declared, half sent, then the connection is dropped.
        server.createContext("/drop-fixed") { ex -> sendPartial(ex, chunked = false) }
        server.createContext("/drop-chunked") { ex -> sendPartial(ex, chunked = true) }
        // Complete body whose advertised digest is wrong (e.g. truncated at a proxy).
        server.createContext("/bad-digest") { ex ->
            ex.responseHeaders.add("X-WebAuth-Document-SHA256", sha256(previous))
            send(ex, fresh)
        }
        // Complete HTML error page served with 200 (captive portal style).
        server.createContext("/html") { ex -> send(ex, "<html>Sign in to Wi-Fi</html>".toByteArray()) }
        server.createContext("/ok") { ex ->
            ex.responseHeaders.add("X-WebAuth-Document-SHA256", sha256(fresh))
            send(ex, fresh)
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun send(ex: HttpExchange, bytes: ByteArray) {
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun sendPartial(ex: HttpExchange, chunked: Boolean) {
        ex.sendResponseHeaders(200, if (chunked) 0 else fresh.size.toLong())
        val out = ex.responseBody
        out.write(fresh, 0, fresh.size / 2)
        out.flush()
        // Drop the TCP connection without finishing the body.
        ex.httpContext.server.stop(0)
    }

    private fun download(path: String): Result<File> = runCatching {
        val url = URL("http://127.0.0.1:${server.address.port}$path")
        val connection = url.openConnection() as HttpURLConnection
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
