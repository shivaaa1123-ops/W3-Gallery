package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class ESPCNHelperrr(private val context: Context) {

    companion object {
        private const val TAG = "SwinIR-NNAPI"
        private const val MODEL = "AIModels/swinir_lite_fp16.tflite"

        // For some models you might need multiples of 4 or 8; adjust if needed
        private const val SCALE_FACTOR = 2
    }

    private var delegate: Delegate? = null
    private val model: MappedByteBuffer = loadModel(MODEL)
    private val interpreter: Interpreter

    init {
        val options = Interpreter.Options().apply {
            // Let NNAPI / CPU use several cores
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
            setNumThreads(cores)
        }

        delegate = tryCreateNnApi()
        if (delegate != null) {
            options.addDelegate(delegate)
            Log.d(TAG, "NNAPI ACCELERATED")
        } else {
            Log.d(TAG, "NNAPI unavailable → CPU")
        }

        interpreter = Interpreter(model, options)
    }

    private fun loadModel(path: String): MappedByteBuffer {
        val fd = context.assets.openFd(path)
        return FileInputStream(fd.fileDescriptor).channel.map(
            FileChannel.MapMode.READ_ONLY,
            fd.startOffset,
            fd.declaredLength
        )
    }

    private fun tryCreateNnApi(): Delegate? {
        return try {
            NnApiDelegate().also {
                Log.d(TAG, "NNAPI delegate created")
            }
        } catch (e: Throwable) {
            Log.d(TAG, "NNAPI disabled: ${e.message}")
            null
        }
    }

    /**
     * Core SwinIR upscale: input Bitmap → enhanced Bitmap.
     * Call from BACKGROUND thread.
     */
    fun upscale(input: Bitmap): Bitmap {
        // Make sure width/height divisible by SCALE_FACTOR
        val safeW = input.width - (input.width % SCALE_FACTOR)
        val safeH = input.height - (input.height % SCALE_FACTOR)

        val src = if (safeW == input.width && safeH == input.height) {
            input
        } else {
            Bitmap.createBitmap(input, 0, 0, safeW, safeH)
        }

        Log.d(TAG, "SwinIR input: ${src.width}x${src.height}")

        // 1) Normalize to [0,1] (0..255 → /255) for float model
        val processor = ImageProcessor.Builder()
            .add(NormalizeOp(0f, 255f))   // (x - 0) / 255
            .build()

        val img = TensorImage(DataType.FLOAT32)
        img.load(src)
        val normalized = processor.process(img)

        // 2) Resize model input dynamically
        interpreter.resizeInput(0, intArrayOf(1, safeH, safeW, 3))
        interpreter.allocateTensors()

        // 3) Prepare output buffer (use model’s actual output shape & type)
        val outTensor = interpreter.getOutputTensor(0)
        val outShape = outTensor.shape()      // usually [1, H*scale, W*scale, 3]
        val outType = outTensor.dataType()    // often FLOAT32 even for FP16 weights

        val output = TensorBuffer.createFixedSize(outShape, outType)

        // 4) Run inference
        interpreter.run(normalized.buffer, output.buffer)

        // 5) Convert TensorBuffer → Bitmap
        val outImage = TensorImage(outType)
        outImage.load(output)
        val outBmp = outImage.bitmap

        Log.d(
            TAG,
            "SwinIR output: ${outBmp.width}x${outBmp.height} (scaleX=${outBmp.width.toFloat() / safeW}, scaleY=${outBmp.height.toFloat() / safeH})"
        )

        return outBmp
    }

    /**
     * Convenience API:
     *  - loads bitmap from [inputPath]
     *  - runs SwinIR upscale(...)
     *  - saves enhanced copy in SAME FOLDER
     *
     * If [overwriteOriginal] == false:
     *   /path/img.jpg → /path/img_AI.jpg
     *
     * If [overwriteOriginal] == true:
     *   /path/img.jpg → overwrites the original file.
     *
     * Returns: absolute path of saved file, or null on failure.
     *
     * ⚠️ Call from BACKGROUND thread.
     */
    fun upscaleAndSave(inputPath: String, overwriteOriginal: Boolean = false): String? {
        val srcFile = File(inputPath)
        if (!srcFile.exists() || !srcFile.isFile) {
            Log.e(TAG, "Input file does not exist: $inputPath")
            return null
        }

        // Decode original
        val original = BitmapFactory.decodeFile(srcFile.absolutePath)
        if (original == null) {
            Log.e(TAG, "Failed to decode bitmap from: $inputPath")
            return null
        }

        return try {
            val enhanced = upscale(original)

            // Decide output file
            val outFile = if (overwriteOriginal) {
                srcFile
            } else {
                val parent = srcFile.parentFile ?: File(".")
                val name = srcFile.nameWithoutExtension
                val ext = srcFile.extension.ifEmpty { "jpg" }
                File(parent, "${name}_AI.$ext")
            }

            // Choose format based on extension
            val format = when (outFile.extension.lowercase()) {
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> Bitmap.CompressFormat.WEBP
                else -> Bitmap.CompressFormat.JPEG
            }

            FileOutputStream(outFile).use { fos ->
                // quality 95 as a decent default
                enhanced.compress(format, 95, fos)
            }

            Log.d(TAG, "Enhanced image saved at: ${outFile.absolutePath}")
            outFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upscale & save: ${e.message}", e)
            null
        } finally {
            // Free memory
            // (Only recycle if not used elsewhere; here we assume helper owns them)
            // original.recycle()   // comment out if you still use it outside
        }
    }

    /**
     * Free native resources when viewer / app is done with this helper.
     */
    fun close() {
        try {
            interpreter.close()
        } catch (_: Exception) {
        }
        try {
            delegate?.close()
        } catch (_: Exception) {
        }
    }
}
