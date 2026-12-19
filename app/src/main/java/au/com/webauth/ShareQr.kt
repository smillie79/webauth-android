package au.com.webauth

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * QR codec for WebAuth document shares.
 *
 * A share QR contains only a random opaque token in the form
 * `webauth://share/<token>`. No document title, owner email, filename or
 * plaintext ever travels in the QR code itself.
 */
object ShareQr {
    private val TOKEN_RE = Regex("[A-Za-z0-9_-]{32,128}")

    /** Extract the opaque share token from a WebAuth share QR or link. */
    fun parsePayload(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("webauth://", ignoreCase = true)) {
            val rest = text.substringAfter("://")
            val host = rest.substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
            if (host != "share") return null
            val token = rest.substringAfter('/', "").substringBefore('?').substringBefore('#')
            return token.takeIf { TOKEN_RE.matches(it) }
        }
        if (text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true)) {
            return try {
                val uri = URI(text)
                val host = (uri.host ?: "").lowercase()
                if (host != "auth.webauth.com.au" && host != "webauth.com.au" && host != "www.webauth.com.au") {
                    return null
                }
                val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
                if (segments.size >= 2 && segments[0] == "share") {
                    val token = URLDecoder.decode(segments[1], StandardCharsets.UTF_8.name())
                    token.takeIf { TOKEN_RE.matches(it) }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    /** Build a high-contrast local QR bitmap for screen display. */
    fun encode(payload: String, sizePx: Int = 720): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }
}
