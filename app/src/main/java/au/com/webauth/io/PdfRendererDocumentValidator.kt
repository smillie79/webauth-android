package au.com.webauth.io

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/**
 * Android PDF parser validation for downloaded documents. Uses PdfRenderer to
 * verify the whole structure can be opened and pages can be parsed/rendered;
 * any exception is treated as inconclusive and preserves the previous file.
 */
object PdfRendererDocumentValidator {
    private const val VALIDATION_BITMAP_SIZE = 64

    fun validate(file: File) {
        DocumentValidation.requirePdf(file)
        val descriptor = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (exc: Exception) {
            throw DocumentValidationException("Downloaded PDF could not be opened for validation.")
        }
        try {
            val renderer = try {
                PdfRenderer(descriptor)
            } catch (exc: IOException) {
                throw DocumentValidationException("Downloaded PDF could not be parsed.")
            } catch (exc: SecurityException) {
                throw DocumentValidationException("Downloaded PDF could not be parsed.")
            } catch (exc: IllegalArgumentException) {
                throw DocumentValidationException("Downloaded PDF could not be parsed.")
            }
            try {
                val pages = renderer.pageCount
                if (pages <= 0) {
                    throw DocumentValidationException("Downloaded PDF has no readable pages.")
                }
                renderPage(renderer, 0)
                if (pages > 1) renderPage(renderer, pages - 1)
            } catch (exc: DocumentValidationException) {
                throw exc
            } catch (exc: IOException) {
                throw DocumentValidationException("Downloaded PDF pages could not be parsed.")
            } catch (exc: SecurityException) {
                throw DocumentValidationException("Downloaded PDF pages could not be parsed.")
            } catch (exc: IllegalArgumentException) {
                throw DocumentValidationException("Downloaded PDF pages could not be parsed.")
            } finally {
                runCatching { renderer.close() }
            }
        } finally {
            runCatching { descriptor.close() }
        }
    }

    private fun renderPage(renderer: PdfRenderer, index: Int) {
        val page = renderer.openPage(index)
        try {
            if (page.width <= 0 || page.height <= 0) {
                throw DocumentValidationException("Downloaded PDF has an invalid page.")
            }
            val bitmap = Bitmap.createBitmap(
                VALIDATION_BITMAP_SIZE,
                VALIDATION_BITMAP_SIZE,
                Bitmap.Config.ARGB_8888,
            )
            try {
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } finally {
                bitmap.recycle()
            }
        } finally {
            page.close()
        }
    }
}
