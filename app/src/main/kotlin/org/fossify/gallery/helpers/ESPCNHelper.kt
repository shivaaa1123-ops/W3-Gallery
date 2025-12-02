package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
//import org.tensorflow.lite.support.image.TensorImage
//import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class ESPCNHelper(private val context: Context) {

    private val interpreter: Interpreter

    init {
        val model = loadModelFile(context, "AIModels/ESPCN-x2.tflite")
        interpreter = Interpreter(
            model,
            Interpreter.Options().apply {
                // XNNPACK will use these threads internally
                setNumThreads(4)
            }
        )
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

    /**
     * Public SAFE upscale:
     * - Optional shrink huge images
     * - Split into tiles
     * - Process tiles SEQUENTIALLY (no multi-thread on interpreter)
     */
    fun upscale(input: Bitmap): Bitmap {
        // Optional: shrink *very* big images to avoid OOM
        val src = if (input.width > 2000 || input.height > 2000) {
            Bitmap.createScaledBitmap(
                input,
                input.width / 2,
                input.height / 2,
                true
            )
        } else {
            input
        }

        //Log.d("ESPCN", "INPUT = ${src.width}x${src.height}")

        val maxTile = 512
        val tiles = ArrayList<Tile>()

        // Build tiles
        for (y in 0 until src.height step maxTile) {
            for (x in 0 until src.width step maxTile) {
                val w = minOf(maxTile, src.width - x)
                val h = minOf(maxTile, src.height - y)

                val tileBmp = Bitmap.createBitmap(src, x, y, w, h)
                tiles.add(Tile(tileBmp, x, y))
            }
        }

        // Final 2x canvas
        val finalBitmap = Bitmap.createBitmap(
            src.width * 2,
            src.height * 2,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(finalBitmap)

        // IMPORTANT: process tiles sequentially on THIS thread
        tiles.forEachIndexed { index, tile ->
            val up = try {
                upscaleTile(tile.bmp)
            } catch (e: Exception) {
                // Log.e("ESPCN", "Tile ${index} failed: ${e.message}", e)
                // fallback: just scale 2x using Bicubic
                Bitmap.createScaledBitmap(
                    tile.bmp,
                    tile.bmp.width * 2,
                    tile.bmp.height * 2,
                    true
                )
            }

            canvas.drawBitmap(
                up,
                tile.x * 2f,
                tile.y * 2f,
                null
            )
        }

        // Log.d("ESPCN", "OUTPUT = ${finalBitmap.width}x${finalBitmap.height}")
        return finalBitmap
    }

    /**
     * Upscale a SINGLE tile by 2x.
     * - Uses dynamic input size
     * - Keeps channels = 3 (RGB)
     * - DataType = FLOAT32 → matches your model
     */
    private fun upscaleTile(src: Bitmap): Bitmap {
        // Ensure width/height are multiples of 2 (ESPCN x2)
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val cropped = Bitmap.createBitmap(src, 0, 0, safeW, safeH)

        // Log.e("ESPCN", "Tile IN  = ${safeW}x${safeH}")

        // Prepare TensorImage as FLOAT32
        val inputImage = TensorImage(DataType.FLOAT32)
        inputImage.load(cropped)

        // Resize model input to this tile size
        interpreter.resizeInput(0, intArrayOf(1, safeH, safeW, 3))
        interpreter.allocateTensors()

        // Log.e("ESPCN", "Tensor ready for = ${safeW}x${safeH}")

        // Prepare output buffer (2x)
        val outputBuffer = TensorBuffer.createFixedSize(
            intArrayOf(1, safeH * 2, safeW * 2, 3),
            DataType.FLOAT32
        )

        // Run model
        interpreter.run(inputImage.buffer, outputBuffer.buffer)

        // Convert back to Bitmap
        val outputImage = TensorImage(DataType.FLOAT32)
        outputImage.load(outputBuffer)

        val outBmp = outputImage.bitmap
        // Log.e("ESPCN", "Tile OUT = ${outBmp.width}x${outBmp.height}")

        return outBmp
    }
}
