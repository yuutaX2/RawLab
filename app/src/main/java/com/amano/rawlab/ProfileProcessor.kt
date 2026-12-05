package com.amano.rawlab

import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * The standard import profile (v0.13): the default "look"
 * applied to a RAW-developed image before any user edit, the
 * way full-size RAW editors open a photo already rendered
 * with a pleasing default profile instead of the flat,
 * near-linear output of a bare demosaic + white balance.
 *
 * The profile is deliberately mild and entirely pointwise, so
 * it is one 256-entry LUT plus a saturation mix in gamma
 * space:
 *
 * - A gentle filmic tone curve through the control points in
 *   [CURVE_POINTS]: shadows and midtones are lifted a little,
 *   highlights roll off smoothly, and both endpoints stay
 *   pinned (0 -> 0, 255 -> 255), so nothing clips that was
 *   not already clipped. The curve is applied per channel,
 *   which on its own slightly increases colour separation.
 * - A small saturation lift (x1.07 around the pixel's luma),
 *   which compensates the washed-out look of a linear
 *   rendering.
 *
 * It only applies to images developed from RAW data (the
 * caller decides); camera-rendered images (JPEG / PNG and
 * embedded previews) already carry the camera maker's own
 * rendering and are left alone. The user's sliders then work
 * on top of the profiled image, and turning the profile off
 * returns to the previous bare rendering exactly.
 */
object ProfileProcessor {

    // (input, output) pairs of the tone curve, both 0..1 and
    // strictly increasing, so the interpolated LUT is monotone
    // and order-preserving.
    private val CURVE_POINTS: List<Pair<Double, Double>> = listOf(
        0.0 to 0.0,
        0.125 to 0.145,
        0.25 to 0.278,
        0.5 to 0.525,
        0.75 to 0.772,
        0.875 to 0.885,
        1.0 to 1.0
    )

    private const val SATURATION = 1.07

    private val LUT: IntArray = buildLut()

    private fun buildLut(): IntArray {
        val lut = IntArray(256)
        for (x in 0 until 256) {
            lut[x] = (curveAt(x / 255.0) * 255.0).roundToInt().coerceIn(0, 255)
        }
        return lut
    }

    /** The tone curve at input [t] (0..1), piecewise linear. */
    private fun curveAt(t: Double): Double {
        var y = 1.0
        for (i in 0 until CURVE_POINTS.size - 1) {
            val (x0, y0) = CURVE_POINTS[i]
            val (x1, y1) = CURVE_POINTS[i + 1]
            if (t <= x1) {
                val f = if (x1 > x0) (t - x0) / (x1 - x0) else 0.0
                y = y0 + (y1 - y0) * f
                break
            }
        }
        return y
    }

    /**
     * 16-bit counterpart of [apply] for the high-bit-depth export
     * (v0.18): the same curve and saturation lift, evaluated on
     * all 65536 levels instead of through the 256-entry LUT.
     * Works IN PLACE on [img] and returns it.
     */
    fun apply16(img: Image16): Image16 {
        val lut = DoubleArray(65536) { v -> curveAt(v / 65535.0) * 65535.0 }
        val d = img.data
        ParallelRunner.runRanges(img.width * img.height) { from, until ->
            for (i in from until until) {
                val s = i * 3
                val r = lut[d[s].toInt() and 0xFFFF]
                val g = lut[d[s + 1].toInt() and 0xFFFF]
                val b = lut[d[s + 2].toInt() and 0xFFFF]
                val luma = 0.299 * r + 0.587 * g + 0.114 * b
                d[s] = (luma + (r - luma) * SATURATION).roundToInt()
                    .coerceIn(0, 65535).toShort()
                d[s + 1] = (luma + (g - luma) * SATURATION).roundToInt()
                    .coerceIn(0, 65535).toShort()
                d[s + 2] = (luma + (b - luma) * SATURATION).roundToInt()
                    .coerceIn(0, 65535).toShort()
            }
        }
        return img
    }

    /** Returns a new bitmap with the profile applied. */
    fun apply(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bandRows = 256
        var y0 = 0
        while (y0 < h) {
            val rows = minOf(bandRows, h - y0)
            val pixels = IntArray(w * rows)
            src.getPixels(pixels, 0, w, 0, y0, w, rows)
            for (i in pixels.indices) {
                val px = pixels[i]
                val a = px and (0xFF shl 24)
                val r = LUT[(px shr 16) and 0xFF]
                val g = LUT[(px shr 8) and 0xFF]
                val b = LUT[px and 0xFF]
                val luma = 0.299 * r + 0.587 * g + 0.114 * b
                val nr = (luma + (r - luma) * SATURATION)
                    .roundToInt().coerceIn(0, 255)
                val ng = (luma + (g - luma) * SATURATION)
                    .roundToInt().coerceIn(0, 255)
                val nb = (luma + (b - luma) * SATURATION)
                    .roundToInt().coerceIn(0, 255)
                pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
            }
            out.setPixels(pixels, 0, w, 0, y0, w, rows)
            y0 += rows
        }
        return out
    }
}
