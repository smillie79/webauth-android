package au.com.webauth

import android.content.Context
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.io.PdfRendererDocumentValidator
import au.com.webauth.io.DocumentValidationException
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PdfRendererDocumentValidatorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files = mutableListOf<File>()

    @After
    fun cleanUp() {
        files.forEach { it.delete() }
    }

    private fun tempFile(name: String): File =
        File(context.cacheDir, "pdf-validate-${UUID.randomUUID()}-$name").also { files.add(it) }

    private fun createValidPdf(): File {
        val file = tempFile("valid.pdf")
        val document = PdfDocument()
        try {
            val pageInfo = PdfDocument.PageInfo.Builder(200, 200, 1).create()
            val page = document.startPage(pageInfo)
            page.canvas.drawColor(Color.WHITE)
            document.finishPage(page)
            FileOutputStream(file).use { document.writeTo(it) }
        } finally {
            document.close()
        }
        return file
    }

    @Test
    fun acceptsRealPdfAndRejectsHeaderEofSpoofedOrTruncatedContent() {
        val valid = createValidPdf()
        PdfRendererDocumentValidator.validate(valid)

        val spoofed = tempFile("spoofed.pdf")
        spoofed.writeBytes("%PDF-1.4\n".toByteArray() + ByteArray(64) + "\n%%EOF\n".toByteArray())
        assertThrows(DocumentValidationException::class.java) {
            PdfRendererDocumentValidator.validate(spoofed)
        }

        val html = tempFile("error.pdf")
        html.writeBytes("<html><body>error</body></html>".toByteArray())
        assertThrows(DocumentValidationException::class.java) {
            PdfRendererDocumentValidator.validate(html)
        }

        val empty = tempFile("empty.pdf")
        empty.writeBytes(ByteArray(0))
        assertThrows(DocumentValidationException::class.java) {
            PdfRendererDocumentValidator.validate(empty)
        }
    }
}
