package au.com.webauth.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Debug/test-only document provider used by instrumentation tests to exercise
 * DocumentFileStore.stageDocument() with real ContentResolver metadata,
 * MIME detection and stream failure paths.
 */
class StageTestProvider : ContentProvider() {
    companion object {
        @Volatile var displayName: String? = "document.pdf"
        @Volatile var reportedSize: Long? = 0L
        @Volatile var mimeType: String? = "application/pdf"
        @Volatile var content: ByteArray? = null

        fun reset() {
            displayName = "document.pdf"
            reportedSize = 0L
            mimeType = "application/pdf"
            content = null
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(arrayOf<Any?>(displayName, reportedSize))
        }
    }

    override fun getType(uri: Uri): String? = mimeType

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val data = content ?: return null
        val dir = context?.cacheDir ?: return null
        val file = File(dir, "stage-provider-${System.nanoTime()}.bin")
        file.writeBytes(data)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
