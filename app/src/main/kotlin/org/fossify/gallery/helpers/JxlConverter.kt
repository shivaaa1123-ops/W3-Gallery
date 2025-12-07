package org.fossify.gallery.helpers

import android.content.Context
import android.media.MediaScannerConnection
import android.util.Log
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlDecodingSpeed
import com.awxkee.jxlcoder.JxlEffort
import org.fossify.gallery.jxl.JxlNative
import java.io.File
import kotlin.math.roundToInt

object JxlConverter {
    private const val TAG = "JxlPerf"

    private const val MAX_SIZE = 2000               // Long edge for full encode
    private const val PREVIEW_MAX_SIZE = 400        // Preview generation (unused currently but timed)
    private const val MAX_DECODE_DIM = 4000         // Cap initial decode size for memory safety
    private const val DEFAULT_QUALITY = 90

    /**
     * Convert a single image to JXL.
     * Internally wraps into an array and calls convertMultiple so single + batch codepaths are unified.
     */
    @JvmStatic
    fun convertToJxl(context: Context, inputPath: String, useNative: Boolean = true): Boolean {
        val list = listOf(inputPath)
        val res = convertMultiple(context, list, useNative)
        // If native returned an array, check result for this input index.
        if (res != null && res.isNotEmpty()) {
            // res layout: [input1, output1, input2, output2, ...]
            // Find first input and corresponding output
            val idx = res.indexOf(inputPath)
            if (idx >= 0 && idx % 2 == 0 && idx + 1 < res.size) {
                val out = res[idx + 1]
                return out.isNotEmpty()
            }
        }
        // otherwise assume fallback handled deletion and return whether output exists
        val outPath = inputPath.substringBeforeLast('.') + "_HD.jxl"
        return File(outPath).exists()
    }

    /**
     * Convert multiple images to JXL.
     *
     * Tries to call native multi-file API first. If native fails, falls back to Kotlin per-file conversion.
     *
     * Returns:
     *   - If native was called: an Array<String> result as returned by JNI (layout: [in1,out1,in2,out2,...])
     *   - If native was not used and Kotlin succeeded: null
     *   - If everything failed: null
     */
    @JvmStatic
    fun convertMultiple(context: Context, paths: List<String>, useNative: Boolean = true): Array<String>? {
        if (paths.isEmpty()) return null

        val totalStart = System.nanoTime()
        Log.d(TAG, "======== BEGIN JXL BATCH CONVERSION ========")
        Log.d(TAG, "Batch size = ${paths.size}, mode = ${if (useNative) "native-first" else "kotlin-only"}")

        // Prepare arrays
        val inputs = paths.toTypedArray()
        val outputs = paths.map { it.substringBeforeLast('.') + "_HD.jxl" }.toTypedArray()

        // Try native multi-file call if requested
        if (useNative) {
            try {
                val t0 = System.nanoTime()
                Log.d(TAG, "NATIVE: convertMultipleFiles() starting (count=${inputs.size})")
                // Assumes JxlNative.convertMultipleFiles returns Array<String> (layout: [in1,out1,in2,out2,...])
                val nativeResult: Array<String> = JxlNative.convertMultipleFiles(inputs, outputs, MAX_SIZE, DEFAULT_QUALITY)
                val t1 = System.nanoTime()
                Log.d(TAG, "NATIVE: convertMultipleFiles() took ${(t1 - t0) / 1_000_000} ms")

                // Post-process native results: copy EXIF and delete originals where conversion succeeded
                try {
                    // nativeResult size should be inputs.size * 2
                    var i = 0
                    while (i + 1 < nativeResult.size) {
                        val inPath = nativeResult[i]
                        val outPath = nativeResult[i + 1]
                        if (!outPath.isNullOrEmpty()) {
                            try {
                                copyExifIfSupported(inPath, outPath)
                            } catch (e: Exception) {
                                Log.w(TAG, "EXIF copy failed for $inPath -> $outPath: ${e.message}")
                            }
                            try {
                                val deleted = safeDeleteAndScan(context, inPath)
                                if (!deleted) Log.w(TAG, "Failed to delete original after native conversion: $inPath")
                            } catch (e: Exception) {
                                Log.w(TAG, "Delete+scan failed for $inPath: ${e.message}")
                            }
                        } else {
                            Log.w(TAG, "Native conversion reported empty output for $inPath")
                        }
                        i += 2
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Post-process native results failed: ${e.message}")
                }

                val totalEnd = System.nanoTime()
                Log.d(TAG, "TOTAL NATIVE BATCH TIME: ${(totalEnd - totalStart) / 1_000_000} ms")
                Log.d(TAG, "======== END JXL BATCH CONVERSION ========")
                return nativeResult
            } catch (t: Throwable) {
                Log.e(TAG, "NATIVE BATCH FAILED: ${t.message}. Falling back to Kotlin per-file.", t)
                // fallthrough to kotlin fallback
            }
        }

        // Kotlin fallback — convert each file sequentially (can be parallelized later)
        var anySuccess = false
        for (p in paths) {
            try {
                val out = p.substringBeforeLast('.') + "_HD.jxl"
                val ok = runKotlin(context, p, out)
                if (ok) {
                    try { copyExifIfSupported(p, out) } catch (e: Exception) { Log.w(TAG, "EXIF copy failed: ${e.message}") }
                    try {
                        val deleted = safeDeleteAndScan(context, p)
                        if (!deleted) Log.w(TAG, "Failed to delete original after Kotlin conversion: $p")
                    } catch (e: Exception) {
                        Log.w(TAG, "Delete+scan failed for $p: ${e.message}")
                    }
                    anySuccess = true
                } else {
                    Log.w(TAG, "Kotlin conversion failed for $p")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception converting $p via Kotlin fallback: ${e.message}", e)
            }
        }

        val totalEnd = System.nanoTime()
        Log.d(TAG, "TOTAL KOTLIN BATCH TIME: ${(totalEnd - totalStart) / 1_000_000} ms")
        Log.d(TAG, "======== END JXL BATCH CONVERSION ========")

        return if (anySuccess) null else null
    }

    // ============================================================
    // Kotlin encoder implementation using JxlCoder library (unchanged)
    // ============================================================
    private fun runKotlin(context: Context, input: String, output: String): Boolean {
        var src: Bitmap? = null
        var resized: Bitmap? = null
        var preview: Bitmap? = null

        try {
            // STEP 1: bounds decode
            val tBoundsStart = System.nanoTime()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input, bounds)
            val tBoundsEnd = System.nanoTime()
            Log.d(TAG, "KT: Bounds decode = ${(tBoundsEnd - tBoundsStart) / 1_000_000} ms")

            // STEP 2: full decode with sampling for memory safety
            val tDecodeStart = System.nanoTime()
            val sample = calculateSample(bounds.outWidth, bounds.outHeight, MAX_DECODE_DIM)
            val decodeOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = false
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            src = BitmapFactory.decodeFile(input, decodeOptions)
            val tDecodeEnd = System.nanoTime()
            Log.d(TAG, "KT: Full decode = ${(tDecodeEnd - tDecodeStart) / 1_000_000} ms")

            if (src == null) {
                Log.e(TAG, "KT: Full decode failed (null bitmap)")
                return false
            }

            // STEP 3: preview resize (timed but optional)
            val tPreviewStart = System.nanoTime()
            preview = resizeBitmapIfNeeded(src, PREVIEW_MAX_SIZE)
            val tPreviewEnd = System.nanoTime()
            Log.d(TAG, "KT: Preview resize = ${(tPreviewEnd - tPreviewStart) / 1_000_000} ms")

            // STEP 4: full resize to MAX_SIZE
            val tResizeStart = System.nanoTime()
            resized = resizeBitmapIfNeeded(src, MAX_SIZE)
            val tResizeEnd = System.nanoTime()
            Log.d(TAG, "KT: Full resize = ${(tResizeEnd - tResizeStart) / 1_000_000} ms (-> ${resized.width} x ${resized.height})")
            Log.d(TAG, "KT resize result = ${resized.width} x ${resized.height}")

            // STEP 5: encode
            val tEncodeStart = System.nanoTime()
            val encoded = JxlCoder.encode(
                bitmap = resized,
                quality = DEFAULT_QUALITY,
                effort = JxlEffort.SQUIRREL,
                decodingSpeed = JxlDecodingSpeed.FASTEST
            )
            val tEncodeEnd = System.nanoTime()
            Log.d(TAG, "KT: JXL encode = ${(tEncodeEnd - tEncodeStart) / 1_000_000} ms (bytes=${encoded.size})")

            // STEP 6: write file
            val tWriteStart = System.nanoTime()
            File(output).writeBytes(encoded)
            val tWriteEnd = System.nanoTime()
            Log.d(TAG, "KT: Write JXL = ${(tWriteEnd - tWriteStart) / 1_000_000} ms")

            return true
        } catch (e: Exception) {
            Log.e(TAG, "KT: Exception during conversion: ${e.message}", e)
            return false
        } finally {
            try { preview?.recycle() } catch (_: Throwable) {}
            try { resized?.recycle() } catch (_: Throwable) {}
            try { src?.recycle() } catch (_: Throwable) {}
        }
    }

    // ============================================================
    // Helpers
    // ============================================================
    private fun calculateSample(width: Int, height: Int, max: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (width / sample > max || height / sample > max) sample *= 2
        return sample
    }

    private fun resizeBitmapIfNeeded(src: Bitmap, maxSize: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxSize && h <= maxSize) return src
        val ratio = w.toFloat() / h.toFloat()
        val newW: Int
        val newH: Int
        if (ratio > 1f) {
            newW = maxSize
            newH = (maxSize / ratio).roundToInt()
        } else {
            newH = maxSize
            newW = (maxSize * ratio).roundToInt()
        }
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun copyExifIfSupported(inputPath: String, outputPath: String) {
        // Historically you only copy EXIF for JPEG/PNG/WebP. JXL embedding of EXIF requires a different path,
        // so keep previous behaviour (safe) — only copy when destination is an image format that supports EXIF.
        val lowerOut = outputPath.lowercase()
        val outSupportsExif = lowerOut.endsWith(".jpg") ||
            lowerOut.endsWith(".jpeg") ||
            lowerOut.endsWith(".png") ||
            lowerOut.endsWith(".webp")

        if (!outSupportsExif) {
            // If you want to embed EXIF into JXL, you'd need libjxl UUID box writing. Skip for now.
            Log.d(TAG, "Skipping EXIF copy for $outputPath (not standard JPEG/PNG/WebP).")
            return
        }

        try {
            val src = ExifInterface(inputPath)
            val dst = ExifInterface(outputPath)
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
            for (t in tags) {
                src.getAttribute(t)?.let { dst.setAttribute(t, it) }
            }
            dst.saveAttributes()
        } catch (e: Exception) {
            Log.w(TAG, "EXIF copy failed: ${e.message}")
        }
    }

    private fun safeDeleteAndScan(context: Context, path: String): Boolean {
        return try {
            val f = File(path)
            val deleted = try { f.delete() } catch (t: Throwable) { false }
            // Use MediaScannerConnection so MediaStore is updated reliably
            try {
                MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, uri ->
                    Log.d(TAG, "Scanned $path -> $uri")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Media scan failed: ${t.message}")
            }
            deleted
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete original: ${e.message}")
            false
        }
    }
}
