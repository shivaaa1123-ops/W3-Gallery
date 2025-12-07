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
import java.io.OutputStream
import java.util.Locale

class JxlDocumentsProvider : DocumentsProvider() {

    companion object {
        private const val TAG = "JxlDocumentsProvider"

        private const val ROOT_ID = "jxl_root"
        private const val ROOT_TITLE = "JXL Images"
        private const val MIME_JPEG = "image/jpeg"

        private var SCAN_DIR: File? = null

        // MUST be Array<String> (not out String) to avoid type errors
        private val ROOT_PROJECTION: Array<String> = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_MIME_TYPES
        )

        private val DOC_PROJECTION: Array<String> = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        private const val ROOT_FLAGS =
            DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD or
                    DocumentsContract.Root.FLAG_LOCAL_ONLY or
                    DocumentsContract.Root.FLAG_SUPPORTS_SEARCH

        private const val DOC_FLAGS =
            DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
    }

    override fun onCreate(): Boolean {
        val ctx = context ?: return true

        // The folder where your REAL JXL files live
        // (Your converter stores <name>_HD.jxl next to the original)
        val pictures = ctx.getExternalFilesDir(null)
        SCAN_DIR = File(pictures, "jxl_output")
        SCAN_DIR!!.mkdirs()

        return true
    }

    // ----------------------
    // ROOT ENTRY
    // ----------------------
    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection?.copyOf() ?: ROOT_PROJECTION
        val cursor = MatrixCursor(cols)

        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                DocumentsContract.Root.COLUMN_ROOT_ID -> row.add(ROOT_ID)
                DocumentsContract.Root.COLUMN_DOCUMENT_ID -> row.add(ROOT_ID)
                DocumentsContract.Root.COLUMN_TITLE -> row.add(ROOT_TITLE)
                DocumentsContract.Root.COLUMN_FLAGS -> row.add(ROOT_FLAGS)
                DocumentsContract.Root.COLUMN_ICON -> row.add(null)
                DocumentsContract.Root.COLUMN_MIME_TYPES -> row.add(MIME_JPEG)
                else -> row.add(null)
            }
        }

        return cursor
    }

    // ----------------------
    // SINGLE DOCUMENT
    // ----------------------
    override fun queryDocument(
        documentId: String,
        projection: Array<out String>?
    ): Cursor {

        val file = File(documentId)

        val cols = projection?.copyOf() ?: DOC_PROJECTION
        val cursor = MatrixCursor(cols)

        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(documentId)
                DocumentsContract.Document.COLUMN_DISPLAY_NAME ->
                    row.add(file.nameWithoutExtension + ".jpg")
                DocumentsContract.Document.COLUMN_SIZE -> row.add(file.length())
                DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add(MIME_JPEG)
                DocumentsContract.Document.COLUMN_FLAGS -> row.add(DOC_FLAGS)
                DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(file.lastModified())
                else -> row.add(null)
            }
        }

        return cursor
    }

    // ----------------------
    // LIST ALL JXL FILES
    // ----------------------
    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {

        val cols = projection?.copyOf() ?: DOC_PROJECTION
        val cursor = MatrixCursor(cols)

        val dir = SCAN_DIR ?: return cursor
        if (!dir.exists()) return cursor

        val files = dir.listFiles { f ->
            f.isFile && f.name.lowercase(Locale.ROOT).endsWith("_hd.jxl")
        } ?: emptyArray()

        for (file in files) {
            val row = cursor.newRow()
            for (col in cols) {
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(file.absolutePath)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME ->
                        row.add(file.nameWithoutExtension + ".jpg")
                    DocumentsContract.Document.COLUMN_SIZE -> row.add(file.length())
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add(MIME_JPEG)
                    DocumentsContract.Document.COLUMN_FLAGS -> row.add(DOC_FLAGS)
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(file.lastModified())
                    else -> row.add(null)
                }
            }
        }

        return cursor
    }

    // ----------------------
    // OPEN DOCUMENT → STREAM JXL AS HIGH-RES JPG
    // ----------------------
    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {

        val jxlFile = File(documentId)
        if (!jxlFile.exists()) throw java.io.FileNotFoundException("JXL missing: $documentId")

        val (readFd, writeFd) = ParcelFileDescriptor.createPipe()

        Thread {
            var os: OutputStream? = null
            var bmp: Bitmap? = null
            try {
                os = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)

                // Decode JXL
                bmp = JxlCoder.decode(jxlFile.readBytes())

                // Stream to caller (WhatsApp)
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, os)
                os.flush()

            } catch (e: Exception) {
                Log.e(TAG, "openDocument failed", e)
            } finally {
                try { bmp?.recycle() } catch (_: Exception) {}
                try { os?.close() } catch (_: Exception) {}
                try { writeFd.close() } catch (_: Exception) {}
            }
        }.start()

        return readFd
    }

    // No custom thumbnails for now
    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        signal: CancellationSignal?
    ) = null
}
