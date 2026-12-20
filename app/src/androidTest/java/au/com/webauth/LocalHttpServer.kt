package au.com.webauth

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Minimal in-process HTTP/1.1 server for instrumentation tests. It stands in
 * for the real WebAuth API so screen flows can be exercised deterministically
 * without touching the live server.
 */
class LocalHttpServer(
    private val handler: (Request) -> Response,
) : Closeable {
    data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun bodyText(): String = String(body, StandardCharsets.UTF_8)
    }

    data class Response(
        val status: Int = 200,
        val body: ByteArray = "{}".toByteArray(StandardCharsets.UTF_8),
        val contentType: String = "application/json",
        val headers: Map<String, String> = emptyMap(),
    )

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val requests = Collections.synchronizedList(mutableListOf<Request>())
    private val acceptThread = thread(start = true, name = "local-http-accept") {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            thread(start = true, name = "local-http-conn") {
                handle(socket)
            }
        }
    }

    val port: Int get() = server.localPort
    val url: String get() = "http://127.0.0.1:$port"
    val recorded: List<Request> get() = requests.toList()

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            if (headers["expect"].equals("100-continue", ignoreCase = true)) {
                socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (length > 0) readExactly(input, length) else ByteArray(0)
            val request = Request(method, path, headers, body)
            requests.add(request)
            val response = try {
                handler(request)
            } catch (exc: Exception) {
                Response(
                    500,
                    """{"detail":"test handler failed: ${exc.message?.replace("\"", "'")}"}""".toByteArray(),
                )
            }
            writeResponse(socket.getOutputStream(), response)
        } catch (_: IOException) {
            // Client disconnected or test teardown closed the socket.
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun writeResponse(out: OutputStream, response: Response) {
        val reason = when (response.status) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            422 -> "Unprocessable Entity"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Response"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ${response.status} $reason\r\n")
        sb.append("Content-Type: ${response.contentType}\r\n")
        sb.append("Content-Length: ${response.body.size}\r\n")
        sb.append("Connection: close\r\n")
        for ((key, value) in response.headers) {
            sb.append("$key: $value\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        out.write(response.body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else String(out.toByteArray(), StandardCharsets.UTF_8)
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) bytes else bytes.copyOf(offset)
    }

    override fun close() {
        runCatching { server.close() }
        acceptThread.join(3_000)
    }
}
