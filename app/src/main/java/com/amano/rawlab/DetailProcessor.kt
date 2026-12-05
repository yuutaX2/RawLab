package com.amano.rawlab

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Spatial detail filters (v0.7): colour noise reduction, luma
 * noise reduction and sharpening, applied to the edited bitmap
 * that ImageProcessor.apply produced. These are neighbourhood
 * operations, so they cannot live in ImageProcessor's per-pixel
 * loop; they run here, after all pixel edits, in this order:
 *
 * 1. Colour NR: only the chroma (channel minus luma) is box
 *    blurred and mixed back, so the luma of every pixel is
 *    preserved exactly and only colour blotches are smoothed.
 *    Strengthened in v0.12: the blur radius grows with the
 *    slider, the mix is weighted per pixel (stronger in the
 *    shadows, where colour noise is most visible, and weaker
 *    on strongly saturated pixels, which are usually real
 *    colour detail), and high strengths run a second pass so
 *    wide blotches are reached too.
 * 2. Luma NR: a box blur mixed in per pixel with an
 *    edge-protection weight - where the blurred luma differs a
 *    lot from the original (an edge), the mix tends to 0 and
 *    the edge survives; in flat areas the mix is the full
 *    slider amount.
 * 3. Clarity (v0.9): local contrast in the midtones. The luma
 *    difference against a wide blur is added back to all three
 *    channels (so hue does not shift), weighted by a parabolic
 *    midtone weight that is 0 at luma 0 and 1 and 1 at luma
 *    0.5, so shadows and highlights keep their contrast and
 *    only the middle gains (or, for a negative slider, loses)
 *    local contrast.
 * 4. Sharpening: a plain unsharp mask (src + amount x
 *    (src - blur)).
 *
 * The blur is a separable sliding-window box blur, O(1) per
 * pixel for any radius. Radii scale with the image size: the
 * base radii are tuned for the 2048 px working image, so a
 * full-resolution export gets proportionally larger ones.
 *
 * Processing runs in horizontal bands whose input strip is
 * extended by the sum of the four radii (the halo), so the
 * only allocations are strip-sized float arrays even at full
 * resolution; band boundaries are seamless because every stage
 * reads real neighbouring rows from the strip. When all four
 * detail values are 0, [apply] returns [src] itself.
 */
object DetailProcessor {

    fun apply(
        src: Bitmap,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Bitmap {
        if (p.hasNoDetailEdits()) return src
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val scale = maxOf(w, h) / 2048.0
        // Colour NR radius grows with the slider (v0.12): wide
        // colour blotches need a wider blur than fine speckle.
        val radiusColor = if (p.detailNoiseColor > 0f) {
            ((2.0 + 4.0 * p.detailNoiseColor / 100.0) * scale)
                .roundToInt().coerceIn(1, 12)
        } else {
            0
        }
        val radiusLuma = if (p.detailNoiseLuma > 0f) {
            (2.0 * scale).roundToInt().coerceIn(1, 8)
        } else {
            0
        }
        val radiusSharp = if (p.detailSharpen > 0f) {
            (1.0 * scale).roundToInt().coerceIn(1, 4)
        } else {
            0
        }
        // Clarity (v0.9) needs a much wider blur than the noise
        // stages - local contrast lives at a larger scale. The
        // slider is signed, so the test is != 0, not > 0.
        val radiusClarity = if (p.clarity != 0f) {
            (5.0 * scale).roundToInt().coerceIn(2, 12)
        } else {
            0
        }
        val halo = radiusColor + radiusLuma + radiusSharp + radiusClarity
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bandRows = 192
        var y0 = 0
        while (y0 < h) {
            // Cooperative cancellation between bands (v0.15).
            if (active != null && !active()) {
                throw CancellationException("edit superseded")
            }
            val y1 = minOf(y0 + bandRows, h)
            val stripTop = maxOf(0, y0 - halo)
            val stripBottom = minOf(h, y1 + halo)
            processStrip(
                src, out, p, stripTop, stripBottom, y0, y1,
                radiusColor, radiusLuma, radiusSharp, radiusClarity
            )
            y0 = y1
        }
        return out
    }

    /**
     * Runs the four stages on the strip of [src] covering rows
     * [stripTop, stripBottom) and writes the finished rows
     * [writeTop, writeBottom) of that strip into [out].
     */
    private fun processStrip(
        src: Bitmap,
        out: Bitmap,
        p: EditParams,
        stripTop: Int,
        stripBottom: Int,
        writeTop: Int,
        writeBottom: Int,
        radiusColor: Int,
        radiusLuma: Int,
        radiusSharp: Int,
        radiusClarity: Int
    ) {
        val w = src.width
        val sh = stripBottom - stripTop
        val n = w * sh
        val packed = IntArray(n)
        src.getPixels(packed, 0, w, 0, stripTop, w, sh)
        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val px = packed[i]
            r[i] = ((px shr 16) and 0xFF).toFloat()
            g[i] = ((px shr 8) and 0xFF).toFloat()
            b[i] = (px and 0xFF).toFloat()
        }
        processChannels(
            r, g, b, w, sh, p,
            radiusColor, radiusLuma, radiusSharp, radiusClarity
        )

        // Pack the requested rows; alpha comes from the source.
        val rows = writeBottom - writeTop
        val outPacked = IntArray(w * rows)
        for (yy in 0 until rows) {
            val srcRow = (writeTop - stripTop + yy) * w
            val dstRow = yy * w
            for (x in 0 until w) {
                val i = srcRow + x
                val a = (packed[i] shr 24) and 0xFF
                outPacked[dstRow + x] = (a shl 24) or
                    (r[i].roundToInt().coerceIn(0, 255) shl 16) or
                    (g[i].roundToInt().coerceIn(0, 255) shl 8) or
                    b[i].roundToInt().coerceIn(0, 255)
            }
        }
        out.setPixels(outPacked, 0, w, 0, writeTop, w, rows)
    }

    /**
     * 16-bit counterpart of [apply] for the high-bit-depth export
     * (v0.18). The strip is loaded on the same 0..255 float scale
     * the 8-bit path uses (value / 257), so every threshold and
     * constant of the four stages means exactly the same thing;
     * floats carry far more than 16 bits of precision at that
     * scale, and the result is stored back as value * 257. Same
     * radii (they scale with the size), same bands and halo.
     * Returns a new image; [src] is left untouched.
     */
    fun apply16(
        src: Image16,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Image16 {
        if (p.hasNoDetailEdits()) return src
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val radii = radiiFor(p, w, h)
        val halo = radii.sum()
        val out = Image16(w, h)
        val sd = src.data
        val od = out.data
        val bandRows = 192
        var y0 = 0
        while (y0 < h) {
            if (active != null && !active()) {
                throw CancellationException("edit superseded")
            }
            val y1 = minOf(y0 + bandRows, h)
            val stripTop = maxOf(0, y0 - halo)
            val stripBottom = minOf(h, y1 + halo)
            val sh = stripBottom - stripTop
            val n = w * sh
            val r = FloatArray(n)
            val g = FloatArray(n)
            val b = FloatArray(n)
            val base = stripTop * w * 3
            for (i in 0 until n) {
                val s = base + i * 3
                r[i] = (sd[s].toInt() and 0xFFFF) / 257f
                g[i] = (sd[s + 1].toInt() and 0xFFFF) / 257f
                b[i] = (sd[s + 2].toInt() and 0xFFFF) / 257f
            }
            processChannels(r, g, b, w, sh, p, radii[0], radii[1], radii[2], radii[3])
            for (y in y0 until y1) {
                val srcRow = (y - stripTop) * w
                for (x in 0 until w) {
                    val i = srcRow + x
                    val d = (y * w + x) * 3
                    od[d] = (r[i] * 257f).roundToInt().coerceIn(0, 65535).toShort()
                    od[d + 1] = (g[i] * 257f).roundToInt().coerceIn(0, 65535).toShort()
                    od[d + 2] = (b[i] * 257f).roundToInt().coerceIn(0, 65535).toShort()
                }
            }
            y0 = y1
        }
        return out
    }

    /**
     * The four stage radii (colour NR, luma NR, sharpening,
     * clarity) for [p] at a [w] x [h] image, 0 for an inactive
     * stage - the same rules [apply] uses.
     */
    private fun radiiFor(p: EditParams, w: Int, h: Int): IntArray {
        val scale = maxOf(w, h) / 2048.0
        val radiusColor = if (p.detailNoiseColor > 0f) {
            ((2.0 + 4.0 * p.detailNoiseColor / 100.0) * scale)
                .roundToInt().coerceIn(1, 12)
        } else {
            0
        }
        val radiusLuma = if (p.detailNoiseLuma > 0f) {
            (2.0 * scale).roundToInt().coerceIn(1, 8)
        } else {
            0
        }
        val radiusSharp = if (p.detailSharpen > 0f) {
            (1.0 * scale).roundToInt().coerceIn(1, 4)
        } else {
            0
        }
        val radiusClarity = if (p.clarity != 0f) {
            (5.0 * scale).roundToInt().coerceIn(2, 12)
        } else {
            0
        }
        return intArrayOf(radiusColor, radiusLuma, radiusSharp, radiusClarity)
    }

    /**
     * The four detail stages on one strip, in place on [r] / [g] /
     * [b] (0..255 float scale, [w] x [sh] values each). Shared by
     * the 8-bit and the 16-bit paths (v0.18).
     */
    private fun processChannels(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        w: Int,
        sh: Int,
        p: EditParams,
        radiusColor: Int,
        radiusLuma: Int,
        radiusSharp: Int,
        radiusClarity: Int
    ) {
        val n = w * sh
        val tmp = FloatArray(n)
        val blur = FloatArray(n)

        // 1. Colour noise reduction. Luma is computed once and
        // never modified; only the two chroma channels (blue and
        // red against luma) are blurred and mixed, then green is
        // rebuilt from the untouched luma and the new red/blue,
        // which keeps every pixel's luma exact.
        //
        // v0.12: the mix weight is per pixel - stronger in the
        // shadows (darkW 1.3 at black down to 0.7 at white) and
        // weaker on strongly saturated pixels (satGuard halves
        // the weight at |chroma| 70 and quarters it at 140), so
        // real colour detail survives while the random speckle
        // in flat, dark areas is smoothed. High strengths run a
        // second, gentler pass over the already-mixed chroma so
        // wide blotches are reached as well.
        if (radiusColor > 0) {
            val amt = p.detailNoiseColor / 100f * 0.9f
            val passes = if (p.detailNoiseColor >= 50f) 2 else 1
            val yArr = FloatArray(n)
            val chroma = FloatArray(n)
            for (i in 0 until n) {
                yArr[i] = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i]
            }
            fun mixChroma(passFactor: Float) {
                boxBlur(chroma, blur, tmp, w, sh, radiusColor)
                for (i in 0 until n) {
                    val darkW = 1.3f - 0.6f * (yArr[i] / 255f)
                    val c = chroma[i]
                    val satGuard = 1f / (1f + (c / 70f) * (c / 70f))
                    var weight = amt * passFactor * darkW * satGuard
                    if (weight < 0f) weight = 0f
                    if (weight > 1f) weight = 1f
                    chroma[i] = c + (blur[i] - c) * weight
                }
            }
            for (i in 0 until n) chroma[i] = b[i] - yArr[i]
            mixChroma(1f)
            if (passes == 2) mixChroma(0.7f)
            for (i in 0 until n) {
                b[i] = yArr[i] + chroma[i]
            }
            for (i in 0 until n) chroma[i] = r[i] - yArr[i]
            mixChroma(1f)
            if (passes == 2) mixChroma(0.7f)
            for (i in 0 until n) {
                r[i] = yArr[i] + chroma[i]
            }
            for (i in 0 until n) {
                g[i] = (yArr[i] - 0.299f * r[i] - 0.114f * b[i]) / 0.587f
            }
        }

        // 2. Luma noise reduction with edge protection. The mix
        // weight per pixel comes from the luma difference
        // between the original and the blurred image: below a
        // difference of 0.15 (in 0..1 luma) the weight fades
        // linearly to 0, so real edges are not smeared.
        if (radiusLuma > 0) {
            val amt = p.detailNoiseLuma / 100f
            val yArr = FloatArray(n)
            val yBlur = FloatArray(n)
            for (i in 0 until n) {
                yArr[i] = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i]
            }
            boxBlur(yArr, yBlur, tmp, w, sh, radiusLuma)
            fun denoiseChannel(ch: FloatArray) {
                boxBlur(ch, blur, tmp, w, sh, radiusLuma)
                for (i in 0 until n) {
                    val dY = abs(yArr[i] - yBlur[i]) / 255f
                    var weight = amt * (1f - dY / 0.15f)
                    if (weight < 0f) weight = 0f
                    if (weight > 1f) weight = 1f
                    ch[i] = ch[i] + (blur[i] - ch[i]) * weight
                }
            }
            denoiseChannel(r)
            denoiseChannel(g)
            denoiseChannel(b)
        }

        // 3. Clarity (v0.9): the luma's difference against a
        // wide blur, weighted by the parabolic midtone weight
        // 1 - (2u - 1)^2 over the normalized luma u (0 at black
        // and white, 1 at mid gray), added equally to all three
        // channels so only local contrast changes, not hue. A
        // negative amount moves the midtones toward their local
        // average instead, which softens them.
        if (radiusClarity > 0) {
            val amt = p.clarity / 100f * 0.9f
            val yArr = FloatArray(n)
            val yBlur = FloatArray(n)
            for (i in 0 until n) {
                yArr[i] = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i]
            }
            boxBlur(yArr, yBlur, tmp, w, sh, radiusClarity)
            for (i in 0 until n) {
                val u = yArr[i] / 255f
                val t = 2f * u - 1f
                val mid = 1f - t * t
                val delta = amt * (yArr[i] - yBlur[i]) * mid
                r[i] += delta
                g[i] += delta
                b[i] += delta
            }
        }

        // 4. Sharpening: unsharp mask against a small blur.
        if (radiusSharp > 0) {
            val amt = p.detailSharpen / 100f * 1.2f
            fun sharpenChannel(ch: FloatArray) {
                boxBlur(ch, blur, tmp, w, sh, radiusSharp)
                for (i in 0 until n) {
                    ch[i] = ch[i] + (ch[i] - blur[i]) * amt
                }
            }
            sharpenChannel(r)
            sharpenChannel(g)
            sharpenChannel(b)
        }
    }

    /**
     * Result of the colour noise estimate (v0.12): [sigma] is
     * the estimated chroma noise level in 0..255 units and
     * [suggested] the colour NR slider value derived from it.
     */
    data class ColorNoiseEstimate(val sigma: Double, val suggested: Float)

    /**
     * Estimates the colour noise of [src] and suggests a
     * colour NR slider value (v0.12).
     *
     * The estimator works on the two chroma channels (B-Y and
     * R-Y) of a downscaled copy. For every pixel whose luma is
     * locally flat (its high-pass luma residual is small, so it
     * is not an edge) and not near white, the chroma high-pass
     * residual (pixel minus its 4-neighbour average) is almost
     * pure noise; its robust sigma (1.4826 x MAD, corrected for
     * the residual's variance factor 1.25) is the noise level.
     * Real colour detail is excluded by the flatness mask, so
     * a saturated subject does not read as noise. The mapping
     * sigma -> slider was calibrated on synthetic images with
     * known noise: sigma 2 / 4 / 8 / 12 maps to roughly
     * 6 / 21 / 52 / 82, and a clean image maps to 0.
     */
    fun estimateColorNoise(src: Bitmap): ColorNoiseEstimate {
        val sampleW = minOf(src.width, 256)
        val sampleH = minOf(src.height, 256)
        if (sampleW < 3 || sampleH < 3) return ColorNoiseEstimate(0.0, 0f)
        val small = Bitmap.createScaledBitmap(src, sampleW, sampleH, false)
        val w = sampleW
        val h = sampleH
        val n = w * h
        val packed = IntArray(n)
        small.getPixels(packed, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()
        val yArr = FloatArray(n)
        val cbArr = FloatArray(n)
        val crArr = FloatArray(n)
        for (i in 0 until n) {
            val px = packed[i]
            val r = ((px shr 16) and 0xFF).toFloat()
            val g = ((px shr 8) and 0xFF).toFloat()
            val b = (px and 0xFF).toFloat()
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            yArr[i] = y
            cbArr[i] = b - y
            crArr[i] = r - y
        }
        fun neighbourAvg(a: FloatArray, x: Int, y: Int): Float {
            val up = if (y > 0) a[(y - 1) * w + x] else a[y * w + x]
            val dn = if (y < h - 1) a[(y + 1) * w + x] else a[y * w + x]
            val lf = if (x > 0) a[y * w + x - 1] else a[y * w + x]
            val rt = if (x < w - 1) a[y * w + x + 1] else a[y * w + x]
            return (up + dn + lf + rt) / 4f
        }
        fun channelSigma(chroma: FloatArray): Double {
            val residuals = ArrayList<Float>(n / 2)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (yArr[i] >= 210f) continue
                    val yRes = abs(yArr[i] - neighbourAvg(yArr, x, y))
                    if (yRes >= 2f) continue
                    residuals.add(chroma[i] - neighbourAvg(chroma, x, y))
                }
            }
            if (residuals.size < 256) return 0.0
            val sorted = residuals.sorted()
            val median = sorted[sorted.size / 2].toDouble()
            val absDev = DoubleArray(sorted.size) {
                abs(sorted[it].toDouble() - median)
            }
            absDev.sort()
            val mad = absDev[absDev.size / 2]
            return 1.4826 * mad / 1.118
        }
        val sigma = (channelSigma(cbArr) + channelSigma(crArr)) / 2.0
        val suggested = ((sigma - 1.2) * 8.0).toFloat().coerceIn(0f, 100f)
        return ColorNoiseEstimate(sigma, suggested)
    }

    /**
     * Separable box blur with a sliding window: O(1) per pixel
     * for any [radius], replicate-edge clamping (out-of-range
     * indices clamp to the edge pixel, and the divisor stays
     * 2 * radius + 1, matching a naive clamped-window average).
     * [src], [dst] and [tmp] are distinct w*h float arrays;
     * radius <= 0 copies [src] into [dst].
     */
    private fun boxBlur(
        src: FloatArray,
        dst: FloatArray,
        tmp: FloatArray,
        w: Int,
        h: Int,
        radius: Int
    ) {
        if (radius <= 0) {
            src.copyInto(dst)
            return
        }
        val count = (2 * radius + 1).toFloat()
        // Horizontal pass: src -> tmp.
        for (y in 0 until h) {
            val base = y * w
            var sum = 0f
            for (k in -radius..radius) {
                sum += src[base + clampIndex(k, w)]
            }
            for (x in 0 until w) {
                tmp[base + x] = sum / count
                sum += src[base + clampIndex(x + 1 + radius, w)] -
                    src[base + clampIndex(x - radius, w)]
            }
        }
        // Vertical pass: tmp -> dst.
        for (x in 0 until w) {
            var sum = 0f
            for (k in -radius..radius) {
                sum += tmp[clampIndex(k, h) * w + x]
            }
            for (y in 0 until h) {
                dst[y * w + x] = sum / count
                sum += tmp[clampIndex(y + 1 + radius, h) * w + x] -
                    tmp[clampIndex(y - radius, h) * w + x]
            }
        }
    }

    private fun clampIndex(i: Int, n: Int): Int {
        return if (i < 0) 0 else if (i >= n) n - 1 else i
    }
}
