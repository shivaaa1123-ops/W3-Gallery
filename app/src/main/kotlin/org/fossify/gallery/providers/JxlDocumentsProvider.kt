package org.fossify.gallery.providers

import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.util.Log
import com.awxkee.jxlcoder.JxlCoder
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream

class JxlDocumentsProvider : DocumentsProvider() {

    companion object {

        private const val TAG = "JxlDocumentsProvider"

        private const val ROOT_ID = "root_jxl"
        private const val MIME_JPEG = "image/jpeg"

        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }

    override fun onCreate(): Boolean = true

    // ---------------------------
    // Show the root in WhatsApp
    // ---------------------------
    override fun queryRoots(projection: Array<out String>?): Cursor {

        val result = MatrixCursor(
            arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID
            )
        )

        result.newRow().apply {
            add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
            add(DocumentsContract.Root.COLUMN_TITLE, "JXL Images")
            add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_ID)
            add(
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_SUPPORTS_CREATE
            )
        }

        return result
    }

    // ---------------------------
    // List all JXL images
    // ---------------------------
    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {

        val cursor = MatrixCursor(PROJECTION)

        val baseDir = File("/sdcard/Pictures")

        val files = baseDir.listFiles { f ->
            f.name.endsWith(".jxl", true)
        } ?: emptyArray()

        for (f in files) {
            cursor.newRow().apply {
                add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, f.absolutePath)
                add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, f.nameWithoutExtension + ".jpg")
                add(DocumentsContract.Document.COLUMN_MIME_TYPE, MIME_JPEG)
                add(DocumentsContract.Document.COLUMN_SIZE, f.length())
                add(
                    DocumentsContract.Document.COLUMN_FLAGS,
                    DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
                )
                add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, f.lastModified())
            }
        }

        return cursor
    }

    // ---------------------------
    // Metadata for one file
    // ---------------------------
    override fun queryDocument(
        documentId: String,
        projection: Array<out String>?
    ): Cursor {

        val cursor = MatrixCursor(PROJECTION)
        val f = File(documentId)

        cursor.newRow().apply {
            add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, documentId)
            add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, f.nameWithoutExtension + ".jpg")
            add(DocumentsContract.Document.COLUMN_MIME_TYPE, MIME_JPEG)
            add(DocumentsContract.Document.COLUMN_SIZE, f.length())
            add(
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
            )
            add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, f.lastModified())
        }

        return cursor
    }

    // ---------------------------
    // WhatsApp reads JPEG stream here
    // ---------------------------
    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {

        val file = File(documentId)

        if (!file.exists()) {
            throw FileNotFoundException("Missing $documentId")
        }

        val encoded = file.readBytes()
        val (readFd, writeFd) = ParcelFileDescriptor.createPipe()

        Thread {
            var bitmap: Bitmap? = null
            var os: OutputStream? = null
            try {
                bitmap = JxlCoder.decode(encoded)
                os = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
                bitmap!!.compress(Bitmap.CompressFormat.JPEG, 95, os)
                os.flush()
            } catch (e: Exception) {
                Log.e(TAG, "stream error", e)
            } finally {
                try { bitmap?.recycle() } catch (_: Exception) {}
                try { os?.close() } catch (_: Exception) {}
            }
        }.start()

        return readFd
    }

    // optional — required by some pickers
    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        signal: CancellationSignal?
    ): android.content.res.AssetFileDescriptor? {
        return null
    }
}
