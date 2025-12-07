package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Robust ESPCN enhancer for INT8 tflite models (fixed input/output buffer usage).
 * - Uses direct ByteBuffers for multi-dimensional tensor inputs/outputs (fixes "input->dims->size != 4" errors)
 * - Detects model input shape (RGB or Y-channel)
 * - Supports GPU delegate if available
 * - Tiled processing with overlap blending to avoid seams
 * - Graceful fallbacks on errors
 */
class ESPCNenhancer(private val context: Context, modelPath: String = "AIModels/ESPCN-x2-int8.tflite") {

    companion object {
        private const val TAG = "ESPCN"
        private const val MAX_INPUT_SIDE_BEFORE_SHRINK = 800
        private const val TILE_SIZE = 128
        private const val TILE_OVERLAP = 16
    }

    private val modelBuffer: MappedByteBuffer = loadModelFile(context, modelPath)
    private val interpreter: Interpreter
    private var gpuDelegate: Delegate? = null

    // Model properties discovered at init
    private val inputShape: IntArray
    private val inputChannels: Int
    private val scaleFactor = 2 // ESPCN x2 model

    init {
        val opts = Interpreter.Options().apply {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(2)
            setNumThreads(cores)
        }

        gpuDelegate = createGpuDelegateOrNull()
        if (gpuDelegate != null) {
            opts.addDelegate(gpuDelegate)
            Log.d(TAG, "GPU delegate added")
        } else {
            Log.d(TAG, "No GPU delegate, using CPU interpreter")
        }

        interpreter = Interpreter(modelBuffer, opts)

        // Inspect model input
        inputShape = interpreter.getInputTensor(0).shape() // typically [1, H, W, C]
        inputChannels = if (inputShape.size >= 4) inputShape[3] else 1
        Log.d(TAG, "Model input shape=${inputShape.contentToString()}, channels=$inputChannels")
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

    private fun createGpuDelegateOrNull(): Delegate? {
        return try {
            val delegateClass = Class.forName("org.tensorflow.lite.gpu.GpuDelegate")
            val optionsClass = Class.forName("org.tensorflow.lite.gpu.GpuDelegate\$Options")
            val options = optionsClass.getConstructor().newInstance()
            val ctor = delegateClass.getConstructor(optionsClass)
            val delegate = ctor.newInstance(options) as Delegate
            Log.d(TAG, "GPU delegate created successfully")
            delegate
        } catch (t: Throwable) {
            Log.d(TAG, "GPU delegate not available -> using CPU. Reason: ${t.message}")
            null
        }
    }

    fun upscale(input: Bitmap): Bitmap {
        val start = System.nanoTime()

        var src = maybeShrink(input)
        // ensure even dims
        val safeW = ensureEven(src.width)
        val safeH = ensureEven(src.height)
        if (safeW != src.width || safeH != src.height) {
            src = Bitmap.createBitmap(src, 0, 0, safeW, safeH)
        }

        Log.d(TAG, "Upscaling src=${src.width}x${src.height}, channels=$inputChannels")

        val result = if (src.width <= TILE_SIZE && src.height <= TILE_SIZE) {
            upscaleSingle(src)
        } else {
            upscaleTiledWithOverlap(src)
        }

        val ms = ((System.nanoTime() - start) / 1_000_000).toInt()
        Log.d(TAG, "Upscale done in ${ms} ms, in=${src.width}x${src.height}, out=${result.width}x${result.height}")


        return result
    }

    private fun ensureEven(v: Int): Int = if (v % 2 == 0) v else v - 1

    private fun maybeShrink(input: Bitmap): Bitmap {
        val maxSide = maxOf(input.width, input.height)
        if (maxSide <= MAX_INPUT_SIDE_BEFORE_SHRINK) return input
        val scale = MAX_INPUT_SIDE_BEFORE_SHRINK.toFloat() / maxSide
        val w = (input.width * scale).toInt()
        val h = (input.height * scale).toInt()
        Log.d(TAG, "Shrinking ${input.width}x${input.height} -> ${w}x${h} before ESPCN")
        return Bitmap.createScaledBitmap(input, w, h, true)
    }

    private fun upscaleSingle(src: Bitmap): Bitmap {
        return try {
            val rgba = if (src.config != Bitmap.Config.ARGB_8888) src.copy(Bitmap.Config.ARGB_8888, false) else src

            if (inputChannels == 3) {
                runRgbModel(rgba)
            } else {
                runYModelAndMerge(rgba)
            }
        } catch (e: Exception) {
            Log.e(TAG, "upscaleSingle failed: ${e.message}", e)
            Bitmap.createScaledBitmap(src, src.width * scaleFactor, src.height * scaleFactor, true)
        }
    }

    private fun upscaleTiledWithOverlap(src: Bitmap): Bitmap {
        try {
            val outW = src.width * scaleFactor
            val outH = src.height * scaleFactor
            val finalBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)

            var y = 0
            while (y < src.height) {
                var x = 0
                while (x < src.width) {
                    val tileW = minOf(TILE_SIZE, src.width - x)
                    val tileH = minOf(TILE_SIZE, src.height - y)
                    val evenW = ensureEven(tileW)
                    val evenH = ensureEven(tileH)
                    if (evenW <= 0 || evenH <= 0) { x += TILE_SIZE - TILE_OVERLAP; continue }

                    val tile = Bitmap.createBitmap(src, x, y, evenW, evenH)
                    val upTile = upscaleSingle(tile)

                    // draw with overlap blending
                    val drawX = x * scaleFactor
                    val drawY = y * scaleFactor
                    blendTileInto(finalBitmap, upTile, drawX, drawY)

                    Log.d(TAG, "Tile processed at $x,$y -> ${evenW}x${evenH} -> ${upTile.width}x${upTile.height}")

                    x += TILE_SIZE - TILE_OVERLAP
                }
                y += TILE_SIZE - TILE_OVERLAP
            }

            return finalBitmap
        } catch (e: Exception) {
            Log.e(TAG, "Tiled upscale failed: ${e.message}", e)
            return Bitmap.createScaledBitmap(src, src.width * scaleFactor, src.height * scaleFactor, true)
        }
    }

    private fun blendTileInto(dst: Bitmap, tile: Bitmap, dstX: Int, dstY: Int) {
        val srcW = tile.width
        val srcH = tile.height
        val dstW = dst.width
        val dstH = dst.height

        val writeW = minOf(srcW, dstW - dstX)
        val writeH = minOf(srcH, dstH - dstY)
        if (writeW <= 0 || writeH <= 0) return

        val dstPixels = IntArray(writeW * writeH)
        val tilePixels = IntArray(writeW * writeH)

        dst.getPixels(dstPixels, 0, writeW, dstX, dstY, writeW, writeH)
        tile.getPixels(tilePixels, 0, writeW, 0, 0, writeW, writeH)

        val out = IntArray(writeW * writeH)

        for (i in 0 until writeW * writeH) {
            val existing = dstPixels[i]
            val incoming = tilePixels[i]

            val aExisting = (existing ushr 24) and 0xFF
            val aIncoming = (incoming ushr 24) and 0xFF

            if (aExisting == 0) {
                out[i] = incoming or (0xFF shl 24)
            } else {
                val r = (((existing shr 16) and 0xFF) + ((incoming shr 16) and 0xFF)) / 2
                val g = (((existing shr 8) and 0xFF) + ((incoming shr 8) and 0xFF)) / 2
                val b = (((existing) and 0xFF) + ((incoming) and 0xFF)) / 2
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        dst.setPixels(out, 0, writeW, dstX, dstY, writeW, writeH)
    }

    // --- Model runners (fixed to use direct ByteBuffers) ---

    private fun runRgbModel(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height

        // prepare input ByteBuffer with shape [1, h, w, 3]
        val inputSize = 1L * h * w * 3
        val inputBuffer = ByteBuffer.allocateDirect(inputSize.toInt())
            .order(ByteOrder.nativeOrder())

        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val px = pixels[i]
            inputBuffer.put(((px shr 16) and 0xFF).toByte()) // R
            inputBuffer.put(((px shr 8) and 0xFF).toByte())  // G
            inputBuffer.put((px and 0xFF).toByte())          // B
        }
        inputBuffer.rewind()

        // ensure interpreter tensors are sized for this input
        interpreter.resizeInput(0, intArrayOf(1, h, w, 3))
        interpreter.allocateTensors()

        val outW = w * scaleFactor
        val outH = h * scaleFactor
        val outSize = 1L * outH * outW * 3
        val outputBuffer = ByteBuffer.allocateDirect(outSize.toInt()).order(ByteOrder.nativeOrder())

        // Run inference — pass ByteBuffers (fixes rank 1 vs 4 problem)
        interpreter.run(inputBuffer, outputBuffer)

        // convert outputBuffer -> Bitmap
        outputBuffer.rewind()
        val outPixels = IntArray(outW * outH)
        var p = 0
        while (p < outPixels.size && outputBuffer.remaining() >= 3) {
            val r = outputBuffer.get().toInt() and 0xFF
            val g = outputBuffer.get().toInt() and 0xFF
            val b = outputBuffer.get().toInt() and 0xFF
            outPixels[p++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bmp.setPixels(outPixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    private fun runYModelAndMerge(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        // Prepare Y input buffer
        val yInputBuffer = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
        val cb = FloatArray(w * h)
        val cr = FloatArray(w * h)

        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val y = (0.299 * r + 0.587 * g + 0.114 * b).toInt().coerceIn(0, 255)
            val cbv = (-0.168736 * r - 0.331264 * g + 0.5 * b)
            val crv = (0.5 * r - 0.418688 * g - 0.081312 * b)
            yInputBuffer.put(y.toByte())
            cb[i] = cbv.toFloat()
            cr[i] = crv.toFloat()
        }
        yInputBuffer.rewind()

        // resize/allocate
        interpreter.resizeInput(0, intArrayOf(1, h, w, 1))
        interpreter.allocateTensors()

        val outW = w * scaleFactor
        val outH = h * scaleFactor
        val outYBuffer = ByteBuffer.allocateDirect(outW * outH).order(ByteOrder.nativeOrder())

        // run
        interpreter.run(yInputBuffer, outYBuffer)
        outYBuffer.rewind()
        val outY = ByteArray(outW * outH)
        outYBuffer.get(outY)

        // Upscale cb/cr via Bitmap trick (encode floats to bytes around 128)
        val cbBmp = FloatArrayToBitmap(cb, w, h)
        val crBmp = FloatArrayToBitmap(cr, w, h)
        val cbUp = Bitmap.createScaledBitmap(cbBmp, outW, outH, true)
        val crUp = Bitmap.createScaledBitmap(crBmp, outW, outH, true)

        val cbPixels = IntArray(outW * outH)
        val crPixels = IntArray(outW * outH)
        cbUp.getPixels(cbPixels, 0, outW, 0, 0, outW, outH)
        crUp.getPixels(crPixels, 0, outW, 0, 0, outW, outH)

        val outPixels = IntArray(outW * outH)
        for (i in 0 until outPixels.size) {
            val yv = outY[i].toInt() and 0xFF
            val cbv = ((cbPixels[i] and 0xFF) - 128).toFloat()
            val crv = ((crPixels[i] and 0xFF) - 128).toFloat()

            var r = (yv + 1.402 * crv).toInt()
            var g = (yv - 0.344136 * cbv - 0.714136 * crv).toInt()
            var b = (yv + 1.772 * cbv).toInt()

            r = r.coerceIn(0, 255)
            g = g.coerceIn(0, 255)
            b = b.coerceIn(0, 255)

            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        outBmp.setPixels(outPixels, 0, outW, 0, 0, outW, outH)
        return outBmp
    }


    /**
     * Convert RGB UINT8 tensor data to ARGB bitmap
     */
    private fun convertRgbUint8ToArgbBitmap(rgbBuffer: TensorBuffer, width: Int, height: Int): Bitmap {
        try {
            val argbBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(width * height)

            val flatArray = rgbBuffer.intArray
            for (i in 0 until minOf(width * height, flatArray.size / 3)) {
                val baseIndex = i * 3
                if (baseIndex + 2 < flatArray.size) {
                    val r = flatArray[baseIndex] and 0xFF
                    val g = flatArray[baseIndex + 1] and 0xFF
                    val b = flatArray[baseIndex + 2] and 0xFF
                    // Preserve alpha channel (fully opaque)
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    pixels[i] = 0xFF000000.toInt() // Black pixel as fallback
                }
            }

            argbBitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            return argbBitmap
        } catch (e: Exception) {
            Log.e(TAG, "Error converting RGB to ARGB: ${e.message}", e)
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
    }

    private fun FloatArrayToBitmap(src: FloatArray, w: Int, h: Int): Bitmap {
        val pixels = IntArray(w * h)
        for (i in src.indices) {
            val v = (src[i] + 128f).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    fun close() {
        try { interpreter.close() } catch (_: Exception) {}
        try { gpuDelegate?.close() } catch (_: Exception) {}
    }
}
