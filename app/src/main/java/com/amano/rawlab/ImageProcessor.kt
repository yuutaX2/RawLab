package com.amano.rawlab

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pixel-level edit application for the (already downscaled) working
 * bitmap, plus RGB histogram computation. Runs on a background thread
 * from the UI layer; all functions here are pure bitmap-in/bitmap-out.
 *
 * apply() order:
 * 1. Geometry: rotation, then cropping (crop coordinates are in the
 *    post-rotation space).
 * 2. Pixel edits in LINEAR space: each sRGB value is linearized with
 *    a 2.2 power, white balance (temperature / tint) is applied
 *    first, then exposure, whites/blacks levels, shadows/highlights,
 *    contrast, the parametric tone curve (v0.5, defined in gamma
 *    space like a display-referred curve and mapped through a LUT)
 *    and saturation/vibrance, and the result is encoded back with
 *    the inverse gamma. Working in linear space makes the
 *    white-balance gains and the exposure multiplier behave the way
 *    they do in a real RAW developer.
 * When every pixel slider is neutral, apply() returns the geometry
 * result untouched, so a default EditParams is a bit-exact no-op.
 */
object ImageProcessor {

    fun apply(src: Bitmap, p: EditParams): Bitmap {
        val geo = applyGeometry(src, p)
        if (p.hasNoPixelEdits()) return geo
        val w = geo.width
        val h = geo.height
        val pixels = IntArray(w * h)
        geo.getPixels(pixels, 0, w, 0, 0, w, h)

        // Linearization LUT: sRGB byte -> linear value.
        val linearLut = FloatArray(256) { i ->
            (i / 255.0).pow(2.2).toFloat()
        }
        // Gamma-encode LUT: linear value -> sRGB byte, 4096 steps.
        val encodeLut = IntArray(4096) { i ->
            ((i / 4095.0).pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
        }
        fun encode(v: Double): Int {
            val idx = (v.coerceIn(0.0, 1.0) * 4095.0).roundToInt()
            return encodeLut[idx]
        }

        val exposureMul = 2.0.pow(p.exposure.toDouble())
        val contrastFactor = 1.0 + p.contrast / 100.0 * 0.7
        // Contrast pivot in linear space: middle gray (~0.18).
        val contrastPivot = 0.18
        // White / black point mapping for the whites and blacks
        // sliders, scaled for linear values (a linear-space range
        // needs smaller offsets than the old gamma-space mapping).
        val blackPoint = -p.blacks / 100.0 * 0.05
        var whitePoint = 1.0 - p.whites / 100.0 * 0.30
        if (whitePoint < blackPoint + 0.1) whitePoint = blackPoint + 0.1
        val levelRange = whitePoint - blackPoint
        // White balance gains, exponential so the slider feels even
        // across its range. Temperature +100 gives roughly
        // R x1.6 / B x0.55; -100 gives the inverse direction.
        val tempT = p.temperature / 100.0
        val tempR = 1.6.pow(tempT)
        val tempB = 0.55.pow(tempT)
        // Tint: positive adds magenta (green down, red/blue up).
        val tintT = p.tint / 100.0
        val tintG = 0.72.pow(tintT)
        val tintRB = 1.18.pow(tintT)
        val satBase = p.saturation / 100.0
        val vibBase = p.vibrance / 100.0
        val shadowAmt = p.shadows / 100.0 * 0.35
        val highlightAmt = p.highlights / 100.0 * 0.35
        // Parametric tone curve LUT (linear in -> linear out),
        // built once per apply() call; null when all four curve
        // sliders are neutral, which keeps the default path exact.
        val curveLut = if (p.hasNoCurveEdits()) null else buildToneCurveLut(p)

        for (i in pixels.indices) {
            val px = pixels[i]
            val a = (px shr 24) and 0xFF
            // Linearize.
            var r = linearLut[(px shr 16) and 0xFF].toDouble()
            var g = linearLut[(px shr 8) and 0xFF].toDouble()
            var b = linearLut[px and 0xFF].toDouble()

            // White balance (temperature / tint) in linear space.
            r *= tempR * tintRB
            g *= tintG
            b *= tempB * tintRB

            // Exposure: a plain multiplier, natural in linear space.
            r *= exposureMul
            g *= exposureMul
            b *= exposureMul

            // Whites / blacks levels.
            r = (r - blackPoint) / levelRange
            g = (g - blackPoint) / levelRange
            b = (b - blackPoint) / levelRange

            // Shadows / highlights, weighted by luminance.
            val lum0 = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val lumC = lum0.coerceIn(0.0, 1.0)
            val shadowW = 1.0 - lumC
            val shadowW2 = shadowW * shadowW
            val highlightW2 = lumC * lumC
            r += shadowAmt * shadowW2 * (1.0 - r.coerceIn(0.0, 1.0)) * 0.6 +
                highlightAmt * highlightW2 * r.coerceIn(0.0, 1.0) * 0.6
            g += shadowAmt * shadowW2 * (1.0 - g.coerceIn(0.0, 1.0)) * 0.6 +
                highlightAmt * highlightW2 * g.coerceIn(0.0, 1.0) * 0.6
            b += shadowAmt * shadowW2 * (1.0 - b.coerceIn(0.0, 1.0)) * 0.6 +
                highlightAmt * highlightW2 * b.coerceIn(0.0, 1.0) * 0.6

            // Contrast around linear middle gray.
            r = (r - contrastPivot) * contrastFactor + contrastPivot
            g = (g - contrastPivot) * contrastFactor + contrastPivot
            b = (b - contrastPivot) * contrastFactor + contrastPivot

            // Parametric tone curve, after contrast (v0.5). The
            // LUT is indexed by the linear value, like encode().
            if (curveLut != null) {
                r = curveLut[
                    (r.coerceIn(0.0, 1.0) * 4095.0).roundToInt()
                ].toDouble()
                g = curveLut[
                    (g.coerceIn(0.0, 1.0) * 4095.0).roundToInt()
                ].toDouble()
                b = curveLut[
                    (b.coerceIn(0.0, 1.0) * 4095.0).roundToInt()
                ].toDouble()
            }

            // Saturation and vibrance (vibrance spares already-saturated pixels).
            val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val maxCh = maxOf(r, g, b)
            val minCh = minOf(r, g, b)
            val satNow = if (maxCh <= 0.0) 0.0 else (maxCh - minCh) / maxCh
            val amount = 1.0 + satBase + vibBase * (1.0 - satNow)
            r = lum + (r - lum) * amount
            g = lum + (g - lum) * amount
            b = lum + (b - lum) * amount

            pixels[i] = (a shl 24) or (encode(r) shl 16) or
                (encode(g) shl 8) or encode(b)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Shift of the parametric tone curve at gamma-space position
     * [x] (0..1). Each of the four region sliders contributes a
     * Gaussian-weighted share (centers 0.125 / 0.375 / 0.625 /
     * 0.875, sigma 0.25); the weighted average of the four
     * amounts is scaled by 0.28 and by a 4x(1-x) pin factor, so
     * the shift is exactly zero at both endpoints (input 0 stays
     * 0, input 1 stays 1) and bounded everywhere. The parameters
     * were verified numerically (Python) to keep the curve
     * monotonic for every slider combination in -100..+100:
     * the worst-case minimum slope over a grid of combinations
     * was +0.096. All amounts 0 gives an exact 0 shift.
     */
    private fun toneCurveDelta(
        x: Double,
        shadows: Double,
        darks: Double,
        lights: Double,
        highlights: Double
    ): Double {
        val centers = doubleArrayOf(0.125, 0.375, 0.625, 0.875)
        val amounts = doubleArrayOf(shadows, darks, lights, highlights)
        var weighted = 0.0
        var weightSum = 0.0
        for (i in 0 until 4) {
            val d = (x - centers[i]) / 0.25
            val w = exp(-0.5 * d * d)
            weighted += amounts[i] * w
            weightSum += w
        }
        val pin = 4.0 * x * (1.0 - x)
        return 0.28 * pin * weighted / (weightSum + 0.30)
    }

    /**
     * Builds the tone curve as a 4096-step LUT indexed by the
     * LINEAR channel value (same indexing as the gamma encode in
     * apply()). The curve itself is evaluated in gamma space:
     * x = v^(1/2.2), y = clamp(x + delta(x)), out = y^2.2.
     * A running maximum over the LUT entries guarantees the
     * sampled curve is non-decreasing even at extreme slider
     * combinations; the endpoints are pinned to 0 and 1.
     */
    private fun buildToneCurveLut(p: EditParams): FloatArray {
        val sh = p.curveShadows / 100.0
        val dk = p.curveDarks / 100.0
        val lt = p.curveLights / 100.0
        val hi = p.curveHighlights / 100.0
        val lut = FloatArray(4096)
        var runningMax = 0.0
        for (i in 0 until 4096) {
            val v = i / 4095.0
            val x = v.pow(1.0 / 2.2)
            val y = (x + toneCurveDelta(x, sh, dk, lt, hi)).coerceIn(0.0, 1.0)
            var out = y.pow(2.2)
            if (out < runningMax) {
                out = runningMax
            } else {
                runningMax = out
            }
            lut[i] = out.toFloat()
        }
        lut[0] = 0f
        lut[4095] = 1f
        return lut
    }

    /**
     * Rotation first, then cropping, using the normalized crop
     * coordinates from [p]. Returns [src] itself when neither
     * applies, so the default case stays a bit-exact no-op.
     */
    private fun applyGeometry(src: Bitmap, p: EditParams): Bitmap {
        var bmp = src
        val rotation = ((p.rotation % 360) + 360) % 360
        if (rotation != 0) {
            val matrix = Matrix()
            matrix.postRotate(rotation.toFloat())
            val rotated = Bitmap.createBitmap(
                src, 0, 0, src.width, src.height, matrix, true
            )
            bmp = rotated
        }
        val cl = p.cropLeft.coerceIn(0f, 1f)
        val ct = p.cropTop.coerceIn(0f, 1f)
        val cr = p.cropRight.coerceIn(0f, 1f)
        val cb = p.cropBottom.coerceIn(0f, 1f)
        if (cl <= 0f && ct <= 0f && cr >= 1f && cb >= 1f) return bmp
        val w = bmp.width
        val h = bmp.height
        var left = (cl * w).roundToInt().coerceIn(0, w - 1)
        var top = (ct * h).roundToInt().coerceIn(0, h - 1)
        var right = (cr * w).roundToInt().coerceIn(left + 1, w)
        var bottom = (cb * h).roundToInt().coerceIn(top + 1, h)
        if (right <= left) {
            left = 0
            right = w
        }
        if (bottom <= top) {
            top = 0
            bottom = h
        }
        return Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
    }

    /**
     * Output sharpening for export: a simple unsharp mask
     * (out = src + amount x (src - 3x3 box blur of src)) applied to
     * the final-size bitmap. [level] is 0 = none, 1 = weak,
     * 2 = standard, 3 = strong; level <= 0 returns [src] itself.
     *
     * Runs in horizontal bands with a one-row halo read from the
     * source, so even a full-resolution image only needs one band
     * buffer on top of the input and output bitmaps. The halo rows
     * are real source rows, so the blur is seamless across band
     * boundaries; only the outer image edges clamp.
     */
    fun applyOutputSharpening(src: Bitmap, level: Int): Bitmap {
        if (level <= 0) return src
        val amount = when (level) {
            1 -> 0.35
            2 -> 0.7
            else -> 1.1
        }
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bandRows = 256
        var y0 = 0
        while (y0 < h) {
            val y1 = minOf(y0 + bandRows, h)
            val bufTop = maxOf(0, y0 - 1)
            val bufBottom = minOf(h, y1 + 1)
            val bufH = bufBottom - bufTop
            val buf = IntArray(w * bufH)
            src.getPixels(buf, 0, w, 0, bufTop, w, bufH)
            val bandOut = IntArray(w * (y1 - y0))
            for (y in y0 until y1) {
                val centerRow = (y - bufTop) * w
                for (x in 0 until w) {
                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    for (dy in -1..1) {
                        val gy = (y + dy).coerceIn(0, h - 1)
                        val rowOff = (gy - bufTop) * w
                        for (dx in -1..1) {
                            val gx = (x + dx).coerceIn(0, w - 1)
                            val px = buf[rowOff + gx]
                            sumR += (px shr 16) and 0xFF
                            sumG += (px shr 8) and 0xFF
                            sumB += px and 0xFF
                        }
                    }
                    val center = buf[centerRow + x]
                    val a = (center shr 24) and 0xFF
                    val cr = (center shr 16) and 0xFF
                    val cg = (center shr 8) and 0xFF
                    val cb = center and 0xFF
                    val nr = (cr + amount * (cr - sumR / 9.0)).roundToInt()
                        .coerceIn(0, 255)
                    val ng = (cg + amount * (cg - sumG / 9.0)).roundToInt()
                        .coerceIn(0, 255)
                    val nb = (cb + amount * (cb - sumB / 9.0)).roundToInt()
                        .coerceIn(0, 255)
                    bandOut[(y - y0) * w + x] =
                        (a shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
            out.setPixels(bandOut, 0, w, 0, y0, w, y1 - y0)
            y0 = y1
        }
        return out
    }

    /**
     * Simple automatic light correction, computed from the
     * luminance histogram of the (unedited) working image.
     *
     * - Exposure: shifts the median luminance toward a mid-gray
     *   target (118 in gamma space), expressed in EV and clamped
     *   to +/-1.5 so a mostly black or mostly white scene is not
     *   pushed to an extreme.
     * - Shadows: lifted when the dark end (5th percentile) is
     *   crushed near black, up to +70.
     * - Highlights: pulled down when the bright end (95th
     *   percentile) sits at the clipping point, down to -70.
     *
     * Returns an EditParams with only exposure / shadows /
     * highlights set; the caller merges those three fields into
     * the current parameters so color, crop and rotation survive.
     */
    fun autoLightParams(src: Bitmap): EditParams {
        val sampleW = minOf(src.width, 256)
        val sampleH = minOf(src.height, 256)
        if (sampleW <= 0 || sampleH <= 0) return EditParams()
        val small = Bitmap.createScaledBitmap(src, sampleW, sampleH, false)
        val pixels = IntArray(sampleW * sampleH)
        small.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH)
        if (small !== src) small.recycle()
        val bins = IntArray(256)
        for (px in pixels) {
            val lum = (
                0.2126 * ((px shr 16) and 0xFF) +
                    0.7152 * ((px shr 8) and 0xFF) +
                    0.0722 * (px and 0xFF)
                ).roundToInt().coerceIn(0, 255)
            bins[lum]++
        }
        val total = pixels.size.toDouble()
        fun percentile(frac: Double): Int {
            val target = total * frac
            var acc = 0L
            for (i in 0 until 256) {
                acc += bins[i]
                if (acc >= target) return i
            }
            return 255
        }
        val median = percentile(0.5)
        val p5 = percentile(0.05)
        val p95 = percentile(0.95)
        val exposure = if (median > 0) {
            log2(118.0 / median.toDouble()).toFloat().coerceIn(-1.5f, 1.5f)
        } else {
            // More than half of the sample is pure black; give the
            // maximum lift rather than dividing by zero.
            1.5f
        }
        val shadows = ((30 - p5) * 1.5).toFloat().coerceIn(0f, 70f)
        val highlights = (-(p95 - 235) * 2.0).toFloat().coerceIn(-70f, 0f)
        return EditParams(
            exposure = exposure,
            shadows = shadows,
            highlights = highlights
        )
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
