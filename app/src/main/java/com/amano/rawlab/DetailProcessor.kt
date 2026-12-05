package com.amano.rawlab

import android.graphics.Bitmap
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

    fun apply(src: Bitmap, p: EditParams): Bitmap {
        if (p.hasNoDetailEdits()) return src
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val scale = maxOf(w, h) / 2048.0
        val radiusColor = if (p.detailNoiseColor > 0f) {
            (2.0 * scale).roundToInt().coerceIn(1, 8)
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
        val tmp = FloatArray(n)
        val blur = FloatArray(n)

        // 1. Colour noise reduction. Luma is computed once and
        // never modified; only the two chroma channels (blue and
        // red against luma) are blurred and mixed, then green is
        // rebuilt from the untouched luma and the new red/blue,
        // which keeps every pixel's luma exact.
        if (radiusColor > 0) {
            val amt = p.detailNoiseColor / 100f * 0.9f
            val yArr = FloatArray(n)
            val chroma = FloatArray(n)
            for (i in 0 until n) {
                yArr[i] = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i]
            }
            for (i in 0 until n) chroma[i] = b[i] - yArr[i]
            boxBlur(chroma, blur, tmp, w, sh, radiusColor)
            for (i in 0 until n) {
                b[i] = yArr[i] + chroma[i] + (blur[i] - chroma[i]) * amt
            }
            for (i in 0 until n) chroma[i] = r[i] - yArr[i]
            boxBlur(chroma, blur, tmp, w, sh, radiusColor)
            for (i in 0 until n) {
                r[i] = yArr[i] + chroma[i] + (blur[i] - chroma[i]) * amt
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
