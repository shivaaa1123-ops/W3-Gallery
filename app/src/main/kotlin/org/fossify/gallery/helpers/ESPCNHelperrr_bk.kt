package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

class ESPCNHelperrr_bk(context: Context) {

    // Shared read-only model buffer
    private val modelBuffer: MappedByteBuffer = loadModelFile(context, "AIModels/ESPCN-x2.tflite")

    // Just a small tag for logging
    private val tag = "ESPCN"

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
    private data class UpscaledTile(val bmp: Bitmap, val x: Int, val y: Int)

    /**
     * Create a *fresh* Interpreter instance from the shared MappedByteBuffer.
     * Each worker thread gets its own interpreter (thread-safe).
     */
    private fun newInterpreter(): Interpreter {
        val options = Interpreter.Options().apply {
            // 1–2 threads per interpreter is usually enough, we already parallelize by tiles
            setNumThreads(2)
        }
        return Interpreter(modelBuffer, options)
    }

    /**
     * Public multi-threaded upscale:
     *  - optionally shrinks very large images to avoid OOM
     *  - splits into tiles
     *  - processes tiles in parallel with multiple Interpreters
     *  - stitches result into a 2× bitmap
     */
    fun upscale(input: Bitmap): Bitmap {
        // Optional safety: shrink huge images first

        //Log.d(tag, "Multi-thread upscale INPUT = ${input.width}x${input.height}")

        val src = if (input.width > 2500 || input.height > 2500) {
            Bitmap.createScaledBitmap(
                input,
                input.width / 2,
                input.height / 2,
                true
            )
        } else {
            input
        }

        Log.d(tag, "Multi-thread upscale INPUT = ${src.width}x${src.height}")

        val maxTile = 384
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

        if (tiles.isEmpty()) {
            // fallback: just return 2× bicubic
            return Bitmap.createScaledBitmap(src, src.width * 2, src.height * 2, true)
        }

        // Decide worker count: not more than tiles
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val workerCount = minOf(cores, tiles.size)
        Log.d(tag, "Using $workerCount worker(s) for ${tiles.size} tile(s)")

        val executor = Executors.newFixedThreadPool(workerCount)

        // For each tile: submit a job that creates its own Interpreter, runs model, then closes it.
        val futures = ArrayList<Future<UpscaledTile>>()

        tiles.forEachIndexed { index, tile ->
            val job = Callable<UpscaledTile> {
                var interpreter: Interpreter? = null
                try {
                    interpreter = newInterpreter()
                    val upBmp = upscaleTileWithInterpreter(interpreter, tile.bmp)
                    UpscaledTile(upBmp, tile.x, tile.y)
                } catch (e: Exception) {
                    Log.e(tag, "Tile $index failed, fallback to bicubic: ${e.message}", e)
                    val upBmp = Bitmap.createScaledBitmap(
                        tile.bmp,
                        tile.bmp.width * 2,
                        tile.bmp.height * 2,
                        true
                    )
                    UpscaledTile(upBmp, tile.x, tile.y)
                } finally {
                    interpreter?.close()
                    // we can recycle tile.bmp here to save RAM
                    tile.bmp.recycle()
                }
            }
            futures.add(executor.submit(job))
        }

        // Prepare final 2× bitmap
        val finalBitmap = Bitmap.createBitmap(
            src.width * 2,
            src.height * 2,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(finalBitmap)

        // Collect results and draw them
        futures.forEachIndexed { index, future ->
            val t = future.get()   // blocks until tile is ready
            canvas.drawBitmap(
                t.bmp,
                t.x * 2f,
                t.y * 2f,
                null
            )
            t.bmp.recycle()
            Log.d(tag, "Tile $index placed at (${t.x}, ${t.y})")
        }

        executor.shutdown()

        Log.d(tag, "Multi-thread upscale OUTPUT = ${finalBitmap.width}x${finalBitmap.height}")
        return finalBitmap
    }

    /**
     * Run the model on a single tile with a *given* Interpreter.
     * This function is called in parallel from several threads.
     */
    private fun upscaleTileWithInterpreter(interpreter: Interpreter, src: Bitmap): Bitmap {
        // Make sure width/height are multiples of 2 (ESPCN x2 constraint)
        val safeW = src.width - (src.width % 2)
        val safeH = src.height - (src.height % 2)
        val cropped = Bitmap.createBitmap(src, 0, 0, safeW, safeH)

        // Prepare input tensor
        val inputImage = TensorImage(DataType.FLOAT32)
        inputImage.load(cropped)

        // Resize input for this tile
        interpreter.resizeInput(0, intArrayOf(1, safeH, safeW, 3))
        interpreter.allocateTensors()

        // Prepare output tensor (2×)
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

        return outBmp
    }
}
