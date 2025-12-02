package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class ESPCNHelperrr_bk2(private val context: Context) {

    companion object {
        private const val TAG = "ESPCN"

        // Don’t feed absurdly huge images directly – shrink first
        private const val MAX_INPUT_SIDE_BEFORE_SHRINK = 2000

        // Tile size for large images (good balance of speed & memory)
        private const val TILE_SIZE = 512
    }

    private val modelBuffer: MappedByteBuffer = loadModelFile(context, "AIModels/ESPCN-x2.tflite")
    private val interpreter: Interpreter
    private var gpuDelegate: Delegate? = null
    private val useGpu: Boolean

    init {
        val options = Interpreter.Options().apply {
            // Let XNNPACK / CPU kernels use multiple cores
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
            setNumThreads(cores)
        }

        // Try GPU via reflection → if anything missing, stay on CPU
        gpuDelegate = createGpuDelegateOrNull()
        if (gpuDelegate != null) {
            options.addDelegate(gpuDelegate)
            useGpu = true
            Log.d(TAG, "ESPCN interpreter created with GPU delegate")
        } else {
            useGpu = false
            Log.d(TAG, "ESPCN interpreter created with CPU (GPU not available)")
        }

        interpreter = Interpreter(modelBuffer, options)
    }

    private fun loadModelFile(context: Context, path: String): MappedByteBuffer {
        val fd = context.assets.openFd(path)
        val input = FileInputStream(fd.fileDescriptor)
        return input.channel.map(
            FileChannel.MapMode.READ_ONLY,
            fd.startOffset,
            fd.declaredLength
        )
    }

    /**
     * Try to create org.tensorflow.lite.gpu.GpuDelegate with reflection.
     * If anything fails (class not in Dex, unsupported device, etc) → return null.
     */
    private fun createGpuDelegateOrNull(): Delegate? {
        return try {
            val delegateClass = Class.forName("org.tensorflow.lite.gpu.GpuDelegate")
            val optionsClass = Class.forName("org.tensorflow.lite.gpu.GpuDelegate\$Options")

            val options = optionsClass.getConstructor().newInstance()
            // You *can* tweak options via reflection if you want, but defaults are fine

            val ctor = delegateClass.getConstructor(optionsClass)
            val delegate = ctor.newInstance(options) as Delegate
            Log.d(TAG, "GPU delegate created successfully")
            delegate
        } catch (t: Throwable) {
            Log.d(TAG, "GPU delegate not available → using CPU. Reason: ${t.message}")
            null
        }
    }

    private data class Tile(val bmp: Bitmap, val x: Int, val y: Int)

    /**
     * Public entry point.
     * - Shrinks extremely large inputs.
     * - For small/medium images: run whole frame in one go (best for GPU).
     * - For larger: use tiling on a single interpreter.
     */
    fun upscale(input: Bitmap): Bitmap {
        val start = System.nanoTime()

        // 1) Optional pre-shrink for crazy-big images
        val src = maybeShrink(input)

        // 2) Decide tiled vs full-frame
        val result = if (src.width <= TILE_SIZE && src.height <= TILE_SIZE) {
            // Small image → single pass (perfect for GPU)
            upscaleSingle(src)
        } else {
            // Bigger image → tile; still single interpreter, but each tile uses multi-threaded kernels
            upscaleTiled(src)
        }

        val ms = (System.nanoTime() - start) / 1_000_000
        Log.d(TAG, "Upscale done in ${ms} ms, mode=${if (useGpu) "GPU/CPU hybrid" else "CPU"}, " +
            "in=${src.width}x${src.height}, out=${result.width}x${result.height}")
        return result
    }

    /**
     * Shrink very large images to keep memory & time reasonable.
     * You can tune this if you want higher quality instead of speed.
     */
    private fun maybeShrink(input: Bitmap): Bitmap {
        val maxSide = maxOf(input.width, input.height)
        if (maxSide <= MAX_INPUT_SIDE_BEFORE_SHRINK) {
            return input
        }

        val scale = MAX_INPUT_SIDE_BEFORE_SHRINK.toFloat() / maxSide
        val newW = (input.width * scale).toInt()
        val newH = (input.height * scale).toInt()
        Log.d(TAG, "Shrinking ${input.width}x${input.height} → ${newW}x${newH} before ESPCN")
        return Bitmap.createScaledBitmap(input, newW, newH, true)
    }

    /**
     * Fast path: upscale a single frame without tiling.
     * Good for ≤ ~512x512 input (can be more if device is strong).
     */
    private fun upscaleSingle(src: Bitmap): Bitmap {
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val cropped = if (safeW == src.width && safeH == src.height) {
            src
        } else {
            Bitmap.createBitmap(src, 0, 0, safeW, safeH)
        }

        // Prepare normalized input in FLOAT32; model expects float like in your Python test.
        val inputImage = TensorImage(DataType.FLOAT32)
        inputImage.load(cropped)

        val processor = ImageProcessor.Builder()
            .add(NormalizeOp(0f, 255f))   // [0,255] → [0,1]
            .build()

        val processed = processor.process(inputImage)

        // Resize model input and allocate
        interpreter.resizeInput(0, intArrayOf(1, safeH, safeW, 3))
        interpreter.allocateTensors()

        // Prepare output tensor (2x size)
        val outputBuffer = TensorBuffer.createFixedSize(
            intArrayOf(1, safeH * 2, safeW * 2, 3),
            DataType.FLOAT32
        )

        // Run model
        interpreter.run(processed.buffer, outputBuffer.buffer)

        // Convert back to Bitmap
        val outputImage = TensorImage(DataType.FLOAT32)
        outputImage.load(outputBuffer)
        return outputImage.bitmap
    }

    /**
     * Tiled path for larger images:
     * - Splits into TILE_SIZE×TILE_SIZE chunks
     * - Runs each tile through ESPCN
     * - Stitches back onto one big 2x canvas
     *
     * Using a single interpreter, but each call uses multi-threaded kernels
     * (because we setNumThreads(..) in Options).
     */
    private fun upscaleTiled(src: Bitmap): Bitmap {
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val base = if (safeW == src.width && safeH == src.height) {
            src
        } else {
            Bitmap.createBitmap(src, 0, 0, safeW, safeH)
        }

        val tiles = ArrayList<Tile>()

        // Build tiles
        for (y in 0 until base.height step TILE_SIZE) {
            for (x in 0 until base.width step TILE_SIZE) {
                val w = minOf(TILE_SIZE, base.width - x)
                val h = minOf(TILE_SIZE, base.height - y)
                val tileBmp = Bitmap.createBitmap(base, x, y, w, h)
                tiles.add(Tile(tileBmp, x, y))
            }
        }

        // Final 2x canvas
        val finalBitmap = Bitmap.createBitmap(
            base.width * 2,
            base.height * 2,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(finalBitmap)

        // Process tiles sequentially on this thread.
        // Internally, each conv uses multiple CPU threads (XNNPACK) or GPU.
        tiles.forEachIndexed { index, tile ->
            try {
                val up = upscaleSingle(tile.bmp)
                canvas.drawBitmap(
                    up,
                    tile.x * 2f,
                    tile.y * 2f,
                    null
                )
                // Optional small log for debugging:
                // Log.d(TAG, "Tile $index placed at (${tile.x * 2}, ${tile.y * 2})")
            } catch (e: Exception) {
                Log.e(TAG, "Tile $index failed, falling back to bicubic: ${e.message}", e)
                val fallback = Bitmap.createScaledBitmap(
                    tile.bmp,
                    tile.bmp.width * 2,
                    tile.bmp.height * 2,
                    true
                )
                canvas.drawBitmap(
                    fallback,
                    tile.x * 2f,
                    tile.y * 2f,
                    null
                )
            }
        }

        return finalBitmap
    }

    /**
     * Call from onDestroy / when viewer is closed to free native memory.
     */
    fun close() {
        try {
            interpreter.close()
        } catch (_: Exception) {
        }
        try {
            gpuDelegate?.close()
        } catch (_: Exception) {
        }
    }
}
