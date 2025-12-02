package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class ESPCNHelperrr_nnapi(private val context: Context) {

    companion object {
        private const val TAG = "ESPCN"
        private const val MAX_INPUT_SIDE_BEFORE_SHRINK = 2000
        private const val TILE_SIZE = 512
    }

    private val modelBuffer = loadModelFile(context, "AIModels/ESPCN-x2-int8.tflite")
    private val interpreter: Interpreter
    private val useNNAPI: Boolean

    private var nnapi: NnApiDelegate? = null

    init {
        val options = Interpreter.Options().apply {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
            setNumThreads(cores)
        }

        nnapi = try {
            NnApiDelegate()
        } catch (e: Throwable) {
            null
        }

        if (nnapi != null) {
            options.addDelegate(nnapi)
            useNNAPI = true
            Log.d(TAG, "ESPCN using NNAPI delegate")
        } else {
            useNNAPI = false
            Log.d(TAG, "ESPCN using CPU (NNAPI unavailable)")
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

    private data class Tile(val bmp: Bitmap, val x: Int, val y: Int)


    fun upscale(input: Bitmap): Bitmap {
        val start = System.nanoTime()

        val src = maybeShrink(input)

        val result =
            if (src.width <= TILE_SIZE && src.height <= TILE_SIZE) {
                upscaleSingle(src)
            } else {
                upscaleTiled(src)
            }

        val ms = (System.nanoTime() - start) / 1_000_000
        Log.d(TAG, "Done in ${ms} ms using ${if (useNNAPI) "NNAPI" else "CPU"}")

        return result
    }


    private fun maybeShrink(input: Bitmap): Bitmap {
        val maxSide = maxOf(input.width, input.height)
        if (maxSide <= MAX_INPUT_SIDE_BEFORE_SHRINK) return input

        val scale = MAX_INPUT_SIDE_BEFORE_SHRINK.toFloat() / maxSide
        val newW = (input.width * scale).toInt()
        val newH = (input.height * scale).toInt()
        return Bitmap.createScaledBitmap(input, newW, newH, true)
    }


    private fun upscaleSingle(src: Bitmap): Bitmap {
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val cropped = Bitmap.createBitmap(src, 0, 0, safeW, safeH)

        val inputImage = TensorImage(DataType.FLOAT32)
        inputImage.load(cropped)

        val processor = ImageProcessor.Builder()
            .add(NormalizeOp(0f, 255f))
            .build()

        val processed = processor.process(inputImage)

        interpreter.resizeInput(0, intArrayOf(1, safeH, safeW, 3))
        interpreter.allocateTensors()

        val outputBuffer = TensorBuffer.createFixedSize(
            intArrayOf(1, safeH * 2, safeW * 2, 3),
            DataType.FLOAT32
        )

        interpreter.run(processed.buffer, outputBuffer.buffer)

        val outputImage = TensorImage(DataType.FLOAT32)
        outputImage.load(outputBuffer)
        return outputImage.bitmap
    }


    private fun upscaleTiled(src: Bitmap): Bitmap {
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val base = Bitmap.createBitmap(src, 0, 0, safeW, safeH)

        val finalBitmap = Bitmap.createBitmap(
            base.width * 2,
            base.height * 2,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(finalBitmap)

        for (y in 0 until base.height step TILE_SIZE) {
            for (x in 0 until base.width step TILE_SIZE) {
                val w = minOf(TILE_SIZE, base.width - x)
                val h = minOf(TILE_SIZE, base.height - y)

                val tile = Bitmap.createBitmap(base, x, y, w, h)

                val up = try {
                    upscaleSingle(tile)
                } catch (e: Exception) {
                    Bitmap.createScaledBitmap(tile, w * 2, h * 2, true)
                }

                canvas.drawBitmap(up, x * 2f, y * 2f, null)
            }
        }

        return finalBitmap
    }


    fun close() {
        interpreter.close()
        try { nnapi?.close() } catch (_: Exception) {}
    }
}
