package org.fossify.gallery.helpers

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlDecodingSpeed
import com.awxkee.jxlcoder.JxlEffort
import java.io.File
import kotlin.math.roundToInt

object JxlConverter {

    private const val MAX_SIZE = 3000

    private const val PREView_MAX_SIZE = 400
    private const val MAX_DECODE_DIM = 6000

    /**
     * Convert a JPEG/PNG at [inputPath] into:
     *  - JXL file:  <name>_HD.jxl
     *  - Preview JPG: <name>_HD.jxl.jpg (for Gallery / WhatsApp picker)
     *
     * Then deletes the original ONLY if both outputs are valid.
     */
    fun convertToJxl(context: Context, inputPath: String) {
        val inputFile = File(inputPath)
        if (!inputFile.exists()) return
        if (inputPath.endsWith(".jxl.jpg", true)) return    // check this FIRST
        if (inputPath.endsWith(".jxl", true)) return

        val outputPath = inputPath.substringBeforeLast(".") + "_HD.jxl"
        val outputJpgPath = inputPath.substringBeforeLast(".") + "_HD.jxl.jpg"

        val outputFile = File(outputPath)
        val outputJpgFile = File(outputJpgPath)

        // already converted once
        if (outputFile.exists() && outputFile.length() > 0L) return

        var srcBitmap: Bitmap? = null
        var resizedBitmap: Bitmap? = null
        var preBitmapresized: Bitmap? = null

        try {
            // ------------------------------------------------------------
            // STEP 1: read only image bounds (no pixels) for safe sampling
            // ------------------------------------------------------------
            val decodeOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(inputPath, decodeOptions)

            // avoid OOM on huge images
            decodeOptions.inSampleSize = calculateInSampleSize(
                decodeOptions.outWidth,
                decodeOptions.outHeight,
                MAX_DECODE_DIM
            )
            decodeOptions.inJustDecodeBounds = false
            decodeOptions.inPreferredConfig = Bitmap.Config.ARGB_8888

            srcBitmap = BitmapFactory.decodeFile(inputPath, decodeOptions)
            if (srcBitmap == null) {
                Log.e("JxlConverter", "Bitmap decode failed: $inputPath")
                return
            }

            // ------------------------------------------------------------
            // STEP 2: resize to final resolution if above MAX_SIZE
            // ------------------------------------------------------------

            preBitmapresized = resizeBitmap(srcBitmap, PREView_MAX_SIZE)

            resizedBitmap = resizeBitmap(srcBitmap, MAX_SIZE)

            // ------------------------------------------------------------
            // STEP 3: Encode to JXL memory buffer
            // ------------------------------------------------------------
            val encoded = JxlCoder.encode(
                bitmap = resizedBitmap,
                quality = 80,
                effort = JxlEffort.CHEETAH,
                decodingSpeed = JxlDecodingSpeed.FASTEST
            )

            // save JXL bytes
            outputFile.writeBytes(encoded)

            // ------------------------------------------------------------
            // STEP 4: Decode JXL → Bitmap (for preview JPEG)
            // ------------------------------------------------------------
            //decodedBitmap = JxlCoder.decode(encoded)



            // ------------------------------------------------------------
            // STEP 5: Save decoded image as JPEG (preview file)
            //         This is what WhatsApp / Gallery will see.
            // ------------------------------------------------------------
            outputJpgFile.outputStream().use {
                preBitmapresized.compress(Bitmap.CompressFormat.JPEG, 90, it)
            }

            // ------------------------------------------------------------
            // STEP 6: Try EXIF copy (never fatal if fails)
            // ------------------------------------------------------------
            copyExif(inputPath, outputPath)      // metadata for JXL file
            copyExif(inputPath, outputJpgPath)   // metadata for preview JPEG

            // ------------------------------------------------------------
            // STEP 7: Notify MediaStore about the preview JPEG
            //         So it appears in Gallery / WhatsApp picker.
            // ------------------------------------------------------------
            scanFile(context, outputJpgPath)

            // ------------------------------------------------------------
            // STEP 8: Delete original only if both outputs are valid
            // ------------------------------------------------------------
            if (outputFile.exists() && outputFile.length() > 0L &&
                outputJpgFile.exists() && outputJpgFile.length() > 0L
            ) {
                if (inputFile.delete()) {
                    Log.d("JxlConverter", "Original deleted: $inputPath")
                    // Also remove original from MediaStore so it disappears from Gallery
                    scanFile(context, inputPath)
                }
            }

            Log.d(
                "JxlConverter",
                "Converted to JXL and preview: $outputPath | $outputJpgPath"
            )

        } catch (e: Exception) {
            Log.e("JxlConverter", "Conversion failed: $inputPath", e)
        } finally {
            try { srcBitmap?.recycle() } catch (_: Exception) {}
            try { resizedBitmap?.recycle() } catch (_: Exception) {}
            try { preBitmapresized?.recycle() } catch (_: Exception) {}
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, max: Int): Int {
        var sample = 1
        while (width / sample > max || height / sample > max) {
            sample *= 2
        }
        return sample
    }

    private fun resizeBitmap(src: Bitmap, maxSize: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxSize && h <= maxSize) return src

        val ratio = w.toFloat() / h
        val newW: Int
        val newH: Int

        if (ratio > 1) {
            newW = maxSize
            newH = (maxSize / ratio).roundToInt()
        } else {
            newH = maxSize
            newW = (maxSize * ratio).roundToInt()
        }
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun copyExif(inputPath: String, outputPath: String) {
        try {
            val src = ExifInterface(inputPath)
            val dest = ExifInterface(outputPath)

            val tags = listOf(
                ExifInterface.TAG_MAKE,
                ExifInterface.TAG_MODEL,
                ExifInterface.TAG_DATETIME,
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.TAG_FLASH,
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_GPS_LATITUDE,
                ExifInterface.TAG_GPS_LONGITUDE,
                ExifInterface.TAG_GPS_ALTITUDE,
                ExifInterface.TAG_WHITE_BALANCE,
                ExifInterface.TAG_EXPOSURE_TIME
            )

            tags.forEach { tag ->
                src.getAttribute(tag)?.let { dest.setAttribute(tag, it) }
            }

            dest.saveAttributes()

        } catch (e: Exception) {
            Log.w("JxlConverter", "EXIF copy failed: $inputPath", e)
        }
    }

    /**
     * Ask the system media scanner to (re)scan a file.
     * Works across old and new Android, though deprecated on newer.
     */
    private fun scanFile(context: Context, path: String) {
        try {
            val uri = Uri.fromFile(File(path))
            val intent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri)
            context.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w("JxlConverter", "scanFile failed: $path", e)
        }
    }
}
