package com.amano.rawlab

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Lens geometry corrections (v0.17): lateral chromatic
 * aberration and radial distortion, applied as one resampling
 * pass at the start of ImageProcessor.apply, before rotation
 * and crop.
 *
 * Both effects are radial around the image centre. With the
 * output position written in centre-relative normalised
 * coordinates (half width / half height = 1), r2 = xn^2 + yn^2:
 *
 * - Distortion: the base sampling position is scaled by
 *   1 - (k1 * r2 + k2 * r2^2), k1 = slider * 0.0015,
 *   k2 = 0.35 * k1. A positive slider samples closer to the
 *   centre toward the corners, which straightens the outward
 *   bow of barrel distortion (the usual phone wide lens);
 *   negative values correct pincushion instead.
 * - Chromatic aberration: the red and blue channels are
 *   sampled at the base position scaled once more by
 *   (1 + c * r2), c = slider * 0.0002 (slider +/-100 reaches
 *   c = +/-0.02). Green is the reference and is not rescaled.
 *
 * The DNGs this app targets carry no lens correction data
 * (their OpcodeList2 holds only GainMap entries - verified on
 * Xperia 1 VII files), so the values come from the sliders or
 * from [estimateCa].
 *
 * [estimateCa] measures the fringing from the photo itself:
 * on near-neutral strong edges in the outer area (where real
 * colour cannot explain a channel difference), it searches
 * the per-channel radial coefficient that best aligns each of
 * the red and blue channels onto green. The search range is
 * kept to the physically plausible +/-0.006: wider searches
 * can lock onto repetitive structures (fences, trusses) and
 * hallucinate a huge correction. A channel whose best cost
 * improves on c = 0 by less than 2% is reported as 0.
 * Validated on synthetic fringing (recovers the planted
 * coefficient's sign and most of its magnitude) and on real
 * photos: it reads ~0 on the camera's own corrected JPEGs
 * and on Xperia 1 VII DNGs, whose lenses carry very little
 * lateral CA to begin with.
 */
object LensCorrector {

    /** Slider units -> radial coefficient for CA. */
    private const val CA_PER_SLIDER = 0.0002

    fun hasLensEdits(p: EditParams): Boolean = !p.hasNoLensEdits()

    /**
     * Applies the distortion + CA warp of [p] to [src] and
     * returns the result (same dimensions). Rows are split
     * across cores through ParallelRunner; [active] is the
     * pipeline's cooperative cancellation check.
     */
    fun apply(
        src: Bitmap,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 2 || h < 2 || p.hasNoLensEdits()) return src
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val hw = w / 2.0
        val hh = h / 2.0
        val k1 = p.distortion.toDouble() * 0.0015
        val k2 = k1 * 0.35
        val cR = p.caRed.toDouble() * CA_PER_SLIDER
        val cB = p.caBlue.toDouble() * CA_PER_SLIDER
        ParallelRunner.runRanges(h, 32) { y0, y1 ->
            for (y in y0 until y1) {
                if (active != null && (y and 31) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val dy = y - cy
                val yn = dy / hh
                for (x in 0 until w) {
                    val dx = x - cx
                    val xn = dx / hw
                    val r2 = xn * xn + yn * yn
                    val f = 1.0 - (k1 * r2 + k2 * r2 * r2)
                    val bx = cx + dx * f
                    val by = cy + dy * f
                    val base = samplePacked(pixels, w, h, bx, by)
                    var px = base
                    if (cR != 0.0) {
                        val s = 1.0 + cR * r2
                        val r = sampleChannel(
                            pixels, w, h,
                            cx + (bx - cx) * s, cy + (by - cy) * s, 16
                        )
                        px = (px and 0xFF00FFFF.toInt()) or (r shl 16)
                    }
                    if (cB != 0.0) {
                        val s = 1.0 + cB * r2
                        val b = sampleChannel(
                            pixels, w, h,
                            cx + (bx - cx) * s, cy + (by - cy) * s, 0
                        )
                        px = (px and 0xFFFFFF00.toInt()) or b
                    }
                    out[y * w + x] = px
                }
            }
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
    }

    /**
     * 16-bit counterpart of [apply] (v0.18): the same warp
     * (distortion + red / blue CA) with bilinear sampling on
     * 16-bit values, rounded instead of truncated. Returns a new
     * image; [src] is left untouched.
     */
    fun apply16(
        src: Image16,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Image16 {
        val w = src.width
        val h = src.height
        if (w < 2 || h < 2 || p.hasNoLensEdits()) return src
        val sd = src.data
        val out = Image16(w, h)
        val od = out.data
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val hw = w / 2.0
        val hh = h / 2.0
        val k1 = p.distortion.toDouble() * 0.0015
        val k2 = k1 * 0.35
        val cR = p.caRed.toDouble() * CA_PER_SLIDER
        val cB = p.caBlue.toDouble() * CA_PER_SLIDER
        ParallelRunner.runRanges(h, 32) { y0, y1 ->
            for (y in y0 until y1) {
                if (active != null && (y and 31) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val dy = y - cy
                val yn = dy / hh
                for (x in 0 until w) {
                    val dx = x - cx
                    val xn = dx / hw
                    val r2 = xn * xn + yn * yn
                    val f = 1.0 - (k1 * r2 + k2 * r2 * r2)
                    val bx = cx + dx * f
                    val by = cy + dy * f
                    val d = (y * w + x) * 3
                    val sR = if (cR != 0.0) 1.0 + cR * r2 else 1.0
                    val sB = if (cB != 0.0) 1.0 + cB * r2 else 1.0
                    od[d] = sample16(
                        sd, w, h, cx + (bx - cx) * sR, cy + (by - cy) * sR, 0
                    )
                    od[d + 1] = sample16(sd, w, h, bx, by, 1)
                    od[d + 2] = sample16(
                        sd, w, h, cx + (bx - cx) * sB, cy + (by - cy) * sB, 2
                    )
                }
            }
        }
        return out
    }

    /** Bilinear sample of 16-bit channel [c] (0 R, 1 G, 2 B). */
    private fun sample16(
        data: ShortArray, w: Int, h: Int,
        sx: Double, sy: Double, c: Int
    ): Short {
        val x0 = floor(sx).toInt().coerceIn(0, w - 2)
        val y0 = floor(sy).toInt().coerceIn(0, h - 2)
        val fx = (sx - x0).coerceIn(0.0, 1.0)
        val fy = (sy - y0).coerceIn(0.0, 1.0)
        val i00 = (y0 * w + x0) * 3 + c
        val v00 = data[i00].toInt() and 0xFFFF
        val v10 = data[i00 + 3].toInt() and 0xFFFF
        val v01 = data[i00 + w * 3].toInt() and 0xFFFF
        val v11 = data[i00 + w * 3 + 3].toInt() and 0xFFFF
        val top = v00 + (v10 - v00) * fx
        val bottom = v01 + (v11 - v01) * fx
        return (top + (bottom - top) * fy).roundToInt().coerceIn(0, 65535).toShort()
    }

    /** Bilinear sample of all four channels at (sx, sy). */
    private fun samplePacked(
        pixels: IntArray, w: Int, h: Int, sx: Double, sy: Double
    ): Int {
        val x0 = floor(sx).toInt().coerceIn(0, w - 2)
        val y0 = floor(sy).toInt().coerceIn(0, h - 2)
        val fx = (sx - x0).coerceIn(0.0, 1.0)
        val fy = (sy - y0).coerceIn(0.0, 1.0)
        val i00 = y0 * w + x0
        val p00 = pixels[i00]
        val p10 = pixels[i00 + 1]
        val p01 = pixels[i00 + w]
        val p11 = pixels[i00 + w + 1]
        var result = 0
        var shift = 0
        while (shift < 32) {
            val v = channelBilinear(
                (p00 shr shift) and 0xFF, (p10 shr shift) and 0xFF,
                (p01 shr shift) and 0xFF, (p11 shr shift) and 0xFF,
                fx, fy
            )
            result = result or (v shl shift)
            shift += 8
        }
        return result
    }

    /** Bilinear sample of one channel ([shift] 0/8/16/24). */
    private fun sampleChannel(
        pixels: IntArray, w: Int, h: Int,
        sx: Double, sy: Double, shift: Int
    ): Int {
        val x0 = floor(sx).toInt().coerceIn(0, w - 2)
        val y0 = floor(sy).toInt().coerceIn(0, h - 2)
        val fx = (sx - x0).coerceIn(0.0, 1.0)
        val fy = (sy - y0).coerceIn(0.0, 1.0)
        val i00 = y0 * w + x0
        return channelBilinear(
            (pixels[i00] shr shift) and 0xFF,
            (pixels[i00 + 1] shr shift) and 0xFF,
            (pixels[i00 + w] shr shift) and 0xFF,
            (pixels[i00 + w + 1] shr shift) and 0xFF,
            fx, fy
        )
    }

    private fun channelBilinear(
        v00: Int, v10: Int, v01: Int, v11: Int,
        fx: Double, fy: Double
    ): Int {
        val top = v00 + (v10 - v00) * fx
        val bottom = v01 + (v11 - v01) * fx
        return (top + (bottom - top) * fy).toInt().coerceIn(0, 255)
    }

    /**
     * Estimates the CA sliders for [src] from its own content:
     * returns (caRed, caBlue) in slider units, or null when the
     * photo has too few near-neutral edges to measure (a
     * colourful or soft photo). Runs on a copy downscaled to
     * at most 640 px wide; only the mask pixels are sampled per
     * candidate, so it stays fast.
     */
    fun estimateCa(src: Bitmap): Pair<Float, Float>? {
        val scale = if (src.width > 640) 640.0 / src.width else 1.0
        val w = (src.width * scale).toInt().coerceAtLeast(2)
        val h = (src.height * scale).toInt().coerceAtLeast(2)
        val small = if (scale < 1.0) {
            Bitmap.createScaledBitmap(src, w, h, true)
        } else {
            src
        }
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()
        fun ch(idx: Int, shift: Int) = (pixels[idx] shr shift) and 0xFF

        // Gradient magnitude of green, for the edge threshold.
        val grad = IntArray(w * h)
        val gradHist = IntArray(511)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val g = abs(ch(i + 1, 8) - ch(i - 1, 8)) +
                    abs(ch(i + w, 8) - ch(i - w, 8))
                grad[i] = g
                gradHist[g.coerceAtMost(510)]++
            }
        }
        var acc = 0L
        val target = ((w * h).toDouble() * 0.90).toLong()
        var threshold = 510
        for (v in 0..510) {
            acc += gradHist[v]
            if (acc >= target) {
                threshold = v
                break
            }
        }

        // Near-neutral strong edges away from the centre: real
        // scene colour is filtered out by the neutrality test,
        // so what remains is mostly the fringing itself.
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val hw = w / 2.0
        val hh = h / 2.0
        val maskX = ArrayList<Int>()
        val maskY = ArrayList<Int>()
        val maskR2 = ArrayList<Double>()
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (grad[i] <= threshold) continue
                val r = ch(i, 16)
                val g = ch(i, 8)
                val b = ch(i, 0)
                val mx = maxOf(r, g, b)
                val mn = minOf(r, g, b)
                if (mx <= 30) continue
                if ((mx - mn).toDouble() >= 0.18 * mx) continue
                val xn = (x - cx) / hw
                val yn = (y - cy) / hh
                val r2 = xn * xn + yn * yn
                if (r2 <= 0.2) continue
                maskX.add(x)
                maskY.add(y)
                maskR2.add(r2)
            }
        }
        if (maskX.size < 100) return null
        val n = maskX.size
        val xs = IntArray(n) { maskX[it] }
        val ys = IntArray(n) { maskY[it] }
        val r2s = DoubleArray(n) { maskR2[it] }

        fun estimate(shift: Int): Float {
            // Grid over the plausible range only (see the
            // class doc): 25 candidates, c = 0 at index 12.
            var bestC = 0.0
            var bestCost = Double.MAX_VALUE
            val costs = DoubleArray(25)
            for (ci in 0..24) {
                val c = -0.006 + ci * 0.0005
                var sum = 0.0
                for (m in 0 until n) {
                    val s = 1.0 + c * r2s[m]
                    val sx = cx + (xs[m] - cx) * s
                    val sy = cy + (ys[m] - cy) * s
                    val v = sampleChannel(pixels, w, h, sx, sy, shift)
                    sum += abs(v - ch(ys[m] * w + xs[m], 8))
                }
                costs[ci] = sum / n
                if (costs[ci] < bestCost) {
                    bestCost = costs[ci]
                    bestC = c
                }
            }
            // Significance guard: a sub-2% improvement over
            // doing nothing is measurement noise, not fringing.
            val cost0 = costs[12]
            if (cost0 <= 0.0 || (cost0 - bestCost) / cost0 < 0.02) {
                return 0f
            }
            // Parabolic refinement around the grid minimum.
            val bi = ((bestC + 0.006) / 0.0005).toInt()
            if (bi in 1..23) {
                val y0 = costs[bi - 1]
                val y1 = costs[bi]
                val y2 = costs[bi + 1]
                val denom = y0 - 2 * y1 + y2
                if (denom > 1e-9) {
                    val d = 0.5 * (y0 - y2) / denom
                    if (d in -1.0..1.0) bestC += d * 0.0005
                }
            }
            return (bestC / CA_PER_SLIDER).toFloat()
                .coerceIn(-100f, 100f)
        }

        return Pair(estimate(16), estimate(0))
    }
}
