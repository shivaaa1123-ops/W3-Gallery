package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import com.davemorrissey.labs.subscaleview.ImageDecoder
import kotlin.math.pow

class MyGlideImageDecoder(val degrees: Int, val signature: ObjectKey) : ImageDecoder {

    override fun decode(context: Context, uri: Uri): Bitmap {

        val options = RequestOptions()
            .format(DecodeFormat.PREFER_ARGB_8888)
            .signature(signature)
            .fitCenter()

        // Standard Glide decode
        val builder = Glide.with(context)
            .asBitmap()
            .load(uri.toString().substringAfter("file://"))
            .apply(options)
            .transform(RotateTransformation(-degrees))
            .submit(Target.SIZE_ORIGINAL, Target.SIZE_ORIGINAL)

        val bmp = builder.get()

        // FIX: JXL often comes in linear RGB or wrong gamma → convert to sRGB
        return ensureSrgb(bmp)
    }


    /**
     * Converts a possibly-linear bitmap (JXL decode) into proper sRGB gamma-corrected bitmap.
     */
    private fun ensureSrgb(input: Bitmap): Bitmap {
        val w = input.width
        val h = input.height

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        val pixels = IntArray(w * h)
        input.getPixels(pixels, 0, w, 0, 0, w, h)

        for (i in pixels.indices) {
            val p = pixels[i]

            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF

            // Convert from linear RGB → sRGB
            val rr = gammaEncode(r / 255f)
            val gg = gammaEncode(g / 255f)
            val bb = gammaEncode(b / 255f)

            pixels[i] = Color.argb(
                255,
                (rr * 255).toInt(),
                (gg * 255).toInt(),
                (bb * 255).toInt()
            )
        }

        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun gammaEncode(v: Float): Float {
        return if (v <= 0.0031308f) {
            v * 12.92f
        } else {
            1.055f * v.pow(1f / 2.4f) - 0.055f
        }
    }
}
