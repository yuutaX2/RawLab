package com.amano.rawlab

import android.graphics.Bitmap
import kotlin.math.pow

/**
 * Pixel-level edit application for the (already downscaled) working
 * bitmap, plus RGB histogram computation. Runs on a background thread
 * from the UI layer; all functions here are pure bitmap-in/bitmap-out.
 */
object ImageProcessor {

    fun apply(src: Bitmap, p: EditParams): Bitmap {
        if (p.isDefault()) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val exposureMul = 2.0.pow(p.exposure.toDouble())
        val contrastFactor = 1.0 + p.contrast / 100.0 * 0.7
        // White / black point mapping for the whites and blacks sliders.
        val blackPoint = -p.blacks / 100.0 * 0.15
        var whitePoint = 1.0 - p.whites / 100.0 * 0.25
        if (whitePoint < blackPoint + 0.1) whitePoint = blackPoint + 0.1
        val levelRange = whitePoint - blackPoint
        // Temperature: warm shifts red up / blue down. Tint: magenta/green.
        val tempR = 1.0 + p.temperature / 100.0 * 0.25
        val tempB = 1.0 - p.temperature / 100.0 * 0.25
        val tintG = 1.0 - p.tint / 100.0 * 0.15
        val tintRB = 1.0 + p.tint / 100.0 * 0.08
        val satBase = p.saturation / 100.0
        val vibBase = p.vibrance / 100.0
        val shadowAmt = p.shadows / 100.0 * 0.35
        val highlightAmt = p.highlights / 100.0 * 0.35

        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px shr 24) and 0xFF
            var r = ((px shr 16) and 0xFF) / 255.0
            var g = ((px shr 8) and 0xFF) / 255.0
            var b = (px and 0xFF) / 255.0

            // White balance.
            r *= tempR * tintRB
            g *= tintG
            b *= tempB * tintRB

            // Exposure.
            r *= exposureMul
            g *= exposureMul
            b *= exposureMul

            // Whites / blacks levels.
            r = (r - blackPoint) / levelRange
            g = (g - blackPoint) / levelRange
            b = (b - blackPoint) / levelRange

            // Shadows / highlights, weighted by luminance.
            val lum0 = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val shadowW = (1.0 - lum0.coerceIn(0.0, 1.0))
            val shadowW2 = shadowW * shadowW
            val lumC = lum0.coerceIn(0.0, 1.0)
            val highlightW2 = lumC * lumC
            r += shadowAmt * shadowW2 * (1.0 - r) * 0.6 + highlightAmt * highlightW2 * r * 0.6
            g += shadowAmt * shadowW2 * (1.0 - g) * 0.6 + highlightAmt * highlightW2 * g * 0.6
            b += shadowAmt * shadowW2 * (1.0 - b) * 0.6 + highlightAmt * highlightW2 * b * 0.6

            // Contrast around middle gray.
            r = (r - 0.5) * contrastFactor + 0.5
            g = (g - 0.5) * contrastFactor + 0.5
            b = (b - 0.5) * contrastFactor + 0.5

            // Saturation and vibrance (vibrance spares already-saturated pixels).
            val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val maxCh = maxOf(r, g, b)
            val minCh = minOf(r, g, b)
            val satNow = if (maxCh <= 0.0) 0.0 else (maxCh - minCh) / maxCh
            val amount = 1.0 + satBase + vibBase * (1.0 - satNow)
            r = lum + (r - lum) * amount
            g = lum + (g - lum) * amount
            b = lum + (b - lum) * amount

            val ri = (r.coerceIn(0.0, 1.0) * 255.0).toInt()
            val gi = (g.coerceIn(0.0, 1.0) * 255.0).toInt()
            val bi = (b.coerceIn(0.0, 1.0) * 255.0).toInt()
            pixels[i] = (a shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /** Returns 3 arrays of 256 bins (R, G, B). */
    fun histogram(src: Bitmap): Array<IntArray> {
        val result = arrayOf(IntArray(256), IntArray(256), IntArray(256))
        val sampleW = minOf(src.width, 256)
        val sampleH = minOf(src.height, 256)
        if (sampleW <= 0 || sampleH <= 0) return result
        val small = Bitmap.createScaledBitmap(src, sampleW, sampleH, false)
        val pixels = IntArray(sampleW * sampleH)
        small.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH)
        for (px in pixels) {
            result[0][(px shr 16) and 0xFF]++
            result[1][(px shr 8) and 0xFF]++
            result[2][px and 0xFF]++
        }
        if (small !== src) small.recycle()
        return result
    }

    fun downscaleTo(src: Bitmap, maxDim: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxDim) return src
        val scale = maxDim.toDouble() / longest.toDouble()
        val nw = (src.width * scale).toInt().coerceAtLeast(1)
        val nh = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }
}
