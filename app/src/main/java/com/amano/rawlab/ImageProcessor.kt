package com.amano.rawlab

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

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
 *    space like a display-referred curve and mapped through a LUT),
 *    dehaze (v0.9, a per-channel dark-point stretch plus a
 *    saturation coupling) and saturation/vibrance, and the result
 *    is encoded back with the inverse gamma. Working in linear
 *    space makes the white-balance gains and the exposure
 *    multiplier behave the way they do in a real RAW developer.
 * 3. Display-referred colour tools (v0.6), applied on the gamma
 *    values produced by step 2: the HSL colour mixer (per-hue-band
 *    hue / saturation / luminance) and colour grading (a hue tint
 *    per tonal range). Both are skipped entirely when neutral, so
 *    the step-2 result is passed through bit-exact in that case.
 * 4. Manual vignette correction (v0.7): a radial gain in gamma
 *    space, 1 at the image center and up to 1 +/- 0.75 at the
 *    corners for a +/-100 slider, applied as the very last step.
 * When every pixel slider is neutral, apply() returns the geometry
 * result untouched, so a default EditParams is a bit-exact no-op.
 */
object ImageProcessor {

    fun apply(
        src: Bitmap,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Bitmap {
        // Lens geometry corrections (v0.17) run first, on the
        // full frame, before rotation / crop: they describe
        // the capture optics, not the edited framing.
        val warped = if (LensCorrector.hasLensEdits(p)) {
            LensCorrector.apply(src, p, active)
        } else {
            src
        }
        val geo = applyGeometry(warped, p)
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

        // The edit math itself lives in PixelEdit (v0.18), shared
        // with the 16-bit export path (apply16), so both paths
        // always compute the same formulas. This 8-bit loop keeps
        // its original quantization points exactly: the LUT
        // linearization, the 4096-step encode, and (for the HSL /
        // grading branch) gamma values taken from the encoded
        // bytes.
        val pe = PixelEdit(p, w, h, fine = false)

        // The per-pixel body, factored into a range so it
        // can run split across CPU cores (v0.16). Every pixel
        // is independent (all shared inputs are read-only
        // LUTs and factors), so the bands cannot interfere.
        val processRange = { from: Int, until: Int ->
            val rgb = DoubleArray(3)
            for (i in from until until) {
                // Cooperative cancellation (v0.15): when a newer
                // edit supersedes this render, abort within a few
                // thousand pixels so the CPU goes to the new value.
                if (active != null && (i and 0xFFFF) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val px = pixels[i]
                val a = (px shr 24) and 0xFF
                // Linearize.
                rgb[0] = linearLut[(px shr 16) and 0xFF].toDouble()
                rgb[1] = linearLut[(px shr 8) and 0xFF].toDouble()
                rgb[2] = linearLut[px and 0xFF].toDouble()

                pe.linearStage(rgb)
                val r = rgb[0]
                val g = rgb[1]
                val b = rgb[2]

                if (!pe.postActive) {
                    if (pe.vignetteActive) {
                        val vf = pe.vignetteFactor(i)
                        pixels[i] = (a shl 24) or
                            ((encode(r) * vf).roundToInt()
                                .coerceIn(0, 255) shl 16) or
                            ((encode(g) * vf).roundToInt()
                                .coerceIn(0, 255) shl 8) or
                            (encode(b) * vf).roundToInt().coerceIn(0, 255)
                    } else {
                        pixels[i] = (a shl 24) or (encode(r) shl 16) or
                            (encode(g) shl 8) or encode(b)
                    }
                } else {
                    // HSL mixer and colour grading (v0.6) work on the
                    // gamma-encoded values, i.e. exactly the bytes
                    // encode() would produce, as 0..1 doubles.
                    rgb[0] = encode(r) / 255.0
                    rgb[1] = encode(g) / 255.0
                    rgb[2] = encode(b) / 255.0
                    pe.gammaStage(rgb, i)
                    pixels[i] = (a shl 24) or
                        ((rgb[0] * 255.0).roundToInt().coerceIn(0, 255) shl 16) or
                        ((rgb[1] * 255.0).roundToInt().coerceIn(0, 255) shl 8) or
                        (rgb[2] * 255.0).roundToInt().coerceIn(0, 255)
                }
            }
        }
        ParallelRunner.runRanges(pixels.size, processRange)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * 16-bit counterpart of [apply] for the high-bit-depth export
     * (v0.18): lens corrections, rotation / crop and the same
     * PixelEdit formulas, with no 8-bit rounding anywhere - the
     * linearization is exact per 16-bit level, the tone curve is
     * a 65536-step interpolated LUT, and the gamma encode is
     * computed directly. The HSL / grading stage reads the
     * precise gamma values instead of 8-bit ones.
     *
     * Consumes [src]: the pixel stage writes into the geometry
     * result, which is [src] itself when neither the lens nor the
     * geometry step changes anything. The caller must not reuse
     * [src] afterwards.
     */
    fun apply16(
        src: Image16,
        p: EditParams,
        active: (() -> Boolean)? = null
    ): Image16 {
        val warped = if (LensCorrector.hasLensEdits(p)) {
            LensCorrector.apply16(src, p, active)
        } else {
            src
        }
        val geo = applyGeometry16(warped, p)
        if (p.hasNoPixelEdits()) return geo
        val w = geo.width
        val h = geo.height
        val data = geo.data
        val linear16 = linear16Lut()
        val inv = 1.0 / 2.2
        val pe = PixelEdit(p, w, h, fine = true)
        val processRange = { from: Int, until: Int ->
            val rgb = DoubleArray(3)
            for (i in from until until) {
                if (active != null && (i and 0xFFFF) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val d = i * 3
                rgb[0] = linear16[data[d].toInt() and 0xFFFF]
                rgb[1] = linear16[data[d + 1].toInt() and 0xFFFF]
                rgb[2] = linear16[data[d + 2].toInt() and 0xFFFF]
                pe.linearStage(rgb)
                rgb[0] = rgb[0].coerceIn(0.0, 1.0).pow(inv)
                rgb[1] = rgb[1].coerceIn(0.0, 1.0).pow(inv)
                rgb[2] = rgb[2].coerceIn(0.0, 1.0).pow(inv)
                if (pe.postActive || pe.vignetteActive) pe.gammaStage(rgb, i)
                data[d] = (rgb[0] * 65535.0).roundToInt().coerceIn(0, 65535).toShort()
                data[d + 1] = (rgb[1] * 65535.0).roundToInt().coerceIn(0, 65535).toShort()
                data[d + 2] = (rgb[2] * 65535.0).roundToInt().coerceIn(0, 65535).toShort()
            }
        }
        ParallelRunner.runRanges(w * h, processRange)
        return geo
    }

    /** 16-bit level -> linear value (gamma 2.2), all 65536 levels. */
    internal fun linear16Lut(): DoubleArray {
        val lut = LINEAR16
        if (lut != null) return lut
        val built = DoubleArray(65536) { i -> (i / 65535.0).pow(2.2) }
        LINEAR16 = built
        return built
    }

    @Volatile
    private var LINEAR16: DoubleArray? = null

    /**
     * The per-pixel edit formulas of [apply] / [apply16] (moved
     * here from apply's loop in v0.18 so both bit depths share
     * one implementation). Construct once per render; the two
     * stage functions are pure and thread-safe, working on a
     * caller-owned 3-element array:
     *
     * - [linearStage]: linear RGB in, linear RGB out - white
     *   balance, exposure, levels, shadows / highlights,
     *   contrast, tone curve, dehaze, saturation / vibrance.
     * - [gammaStage]: gamma-encoded RGB (0..1) in and out - the
     *   HSL mixer and colour grading when [postActive], then the
     *   manual vignette when [vignetteActive]. Output is not
     *   clamped; the caller clamps when it quantizes.
     *
     * [fine] selects the tone-curve LUT: false is the original
     * 4096-step nearest lookup (8-bit path, bit-exact with
     * earlier versions), true a 65536-step interpolated lookup
     * that does not band in 16 bits.
     */
    private class PixelEdit(p: EditParams, private val w: Int, h: Int, private val fine: Boolean) {
        private val exposureMul = 2.0.pow(p.exposure.toDouble())
        private val contrastFactor = 1.0 + p.contrast / 100.0 * 0.7
        // Contrast pivot in linear space: middle gray (~0.18).
        private val contrastPivot = 0.18
        // White / black point mapping for the whites and blacks
        // sliders, scaled for linear values (a linear-space range
        // needs smaller offsets than the old gamma-space mapping).
        private val blackPoint = -p.blacks / 100.0 * 0.05
        private val levelRange: Double
        // White balance gains, exponential so the slider feels even
        // across its range. Temperature +100 gives roughly
        // R x1.6 / B x0.55; -100 gives the inverse direction.
        private val tempR: Double
        private val tempB: Double
        // Tint: positive adds magenta (green down, red/blue up).
        private val tintG: Double
        private val tintRB: Double
        private val satBase = p.saturation / 100.0
        private val vibBase = p.vibrance / 100.0
        // Dehaze (v0.9), a per-pixel approximation of the usual
        // dark-channel dehaze: for a positive slider each channel
        // is stretched away from a raised dark point,
        // v' = (v - d) / (1 - d) with d up to 0.12 in linear
        // space, which deepens the blacks and (through the
        // saturation coupling below) restores colour; for a
        // negative slider the channels are pulled toward a hazy
        // mid gray, v' = v * (1 - k) + 0.18 * k with k up to 0.6,
        // which ADDS haze. Both branches are strictly monotonic
        // in v (slopes 1 / (1 - d) > 0 and 1 - k >= 0.4 > 0) and
        // both are the identity at a 0 slider.
        private val dehazeT = p.dehaze / 100.0
        private val dehazeDark = if (dehazeT > 0.0) dehazeT * 0.12 else 0.0
        private val dehazeLift = if (dehazeT < 0.0) -dehazeT * 0.6 else 0.0
        private val shadowAmt = p.shadows / 100.0 * 0.35
        private val highlightAmt = p.highlights / 100.0 * 0.35
        // Parametric tone curve LUT (linear in -> linear out),
        // built once per render; null when all four curve
        // sliders are neutral, which keeps the default path exact.
        private val curveLut: FloatArray? = if (p.hasNoCurveEdits()) {
            null
        } else {
            buildToneCurveLut(p, if (fine) 65536 else 4096)
        }
        // HSL colour mixer (v0.6): per-band adjustments, already
        // scaled to -1..+1. Bands whose stored list is short read
        // as 0, matching EditParams' normalization.
        private val hslActive = !p.hasNoHslEdits()
        private val hslHueAdj = DoubleArray(8) { idx ->
            p.hslHue.getOrElse(idx) { 0f } / 100.0
        }
        private val hslSatAdj = DoubleArray(8) { idx ->
            p.hslSat.getOrElse(idx) { 0f } / 100.0
        }
        private val hslLumAdj = DoubleArray(8) { idx ->
            p.hslLum.getOrElse(idx) { 0f } / 100.0
        }
        // Colour grading (v0.6): index 0 = shadows, 1 = midtones,
        // 2 = highlights. A range with saturation 0 is skipped in
        // the loop, so hasNoGradingEdits() only looks at those.
        private val gradingActive = !p.hasNoGradingEdits()
        private val gradeHue = doubleArrayOf(
            p.gradeShadowHue.toDouble(),
            p.gradeMidHue.toDouble(),
            p.gradeHighHue.toDouble()
        )
        private val gradeSat = doubleArrayOf(
            p.gradeShadowSat.toDouble(),
            p.gradeMidSat.toDouble(),
            p.gradeHighSat.toDouble()
        )
        /** True when the HSL mixer or colour grading is in use. */
        val postActive = hslActive || gradingActive
        // Manual vignette correction (v0.7): radial gain in
        // gamma space, factor = 1 + amt * (dx^2 + dy^2) / 2 with
        // dx / dy the -1..+1 position across the image, so the
        // center is exactly 1 and the corners reach 1 +/- 0.75
        // at a +/-100 slider. The squared terms are separable,
        // so one array per axis is enough. Skipped at 0.
        val vignetteActive = p.vignette != 0f
        private val vignetteAmt = p.vignette / 100.0 * 0.75
        private val vigColTerm: DoubleArray? = if (vignetteActive) {
            DoubleArray(w) { x ->
                val dx = (x + 0.5) / w * 2.0 - 1.0
                dx * dx
            }
        } else {
            null
        }
        private val vigRowTerm: DoubleArray? = if (vignetteActive) {
            DoubleArray(h) { y ->
                val dy = (y + 0.5) / h * 2.0 - 1.0
                dy * dy
            }
        } else {
            null
        }

        init {
            var whitePoint = 1.0 - p.whites / 100.0 * 0.30
            if (whitePoint < blackPoint + 0.1) whitePoint = blackPoint + 0.1
            levelRange = whitePoint - blackPoint
            val tempT = p.temperature / 100.0
            tempR = 1.6.pow(tempT)
            tempB = 0.55.pow(tempT)
            val tintT = p.tint / 100.0
            tintG = 0.72.pow(tintT)
            tintRB = 1.18.pow(tintT)
        }

        fun vignetteFactor(index: Int): Double {
            val ct = vigColTerm ?: return 1.0
            val rt = vigRowTerm ?: return 1.0
            val pxX = index % w
            val pxY = index / w
            return 1.0 + vignetteAmt * (ct[pxX] + rt[pxY]) * 0.5
        }

        private fun curve(v: Double): Double {
            val lut = curveLut ?: return v
            if (!fine) {
                return lut[(v.coerceIn(0.0, 1.0) * 4095.0).roundToInt()].toDouble()
            }
            val x = v.coerceIn(0.0, 1.0) * 65535.0
            val i0 = x.toInt().coerceAtMost(65534)
            val f = x - i0
            return lut[i0] + (lut[i0 + 1] - lut[i0]) * f
        }

        fun linearStage(rgb: DoubleArray) {
            var r = rgb[0]
            var g = rgb[1]
            var b = rgb[2]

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
                r = curve(r)
                g = curve(g)
                b = curve(b)
            }

            // Dehaze (v0.9): the dark-point stretch / haze lift
            // described above, applied per channel after the
            // tone curve. Skipped entirely at a 0 slider.
            if (dehazeT > 0.0) {
                val denom = 1.0 - dehazeDark
                r = (r - dehazeDark) / denom
                g = (g - dehazeDark) / denom
                b = (b - dehazeDark) / denom
            } else if (dehazeT < 0.0) {
                val keep = 1.0 - dehazeLift
                r = r * keep + 0.18 * dehazeLift
                g = g * keep + 0.18 * dehazeLift
                b = b * keep + 0.18 * dehazeLift
            }

            // Saturation and vibrance (vibrance spares already-saturated pixels).
            // Dehaze couples into the saturation amount: positive
            // dehaze restores colour (up to +0.30 of amount),
            // negative dehaze washes it out symmetrically.
            val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val maxCh = maxOf(r, g, b)
            val minCh = minOf(r, g, b)
            // Clamped to 0..1 (v0.18): after levels / contrast /
            // dehaze a dark pixel can carry a negative channel,
            // and the unclamped ratio then exploded (thousands),
            // turning the vibrance term into a huge multiplier
            // that blew near-black noise up to pure colours. For
            // non-negative channels the ratio is already within
            // 0..1, so ordinary pixels are unchanged.
            val satNow = if (maxCh <= 0.0) 0.0 else ((maxCh - minCh) / maxCh).coerceIn(0.0, 1.0)
            val amount = 1.0 + satBase + dehazeT * 0.30 +
                vibBase * (1.0 - satNow)
            rgb[0] = lum + (r - lum) * amount
            rgb[1] = lum + (g - lum) * amount
            rgb[2] = lum + (b - lum) * amount
        }

        fun gammaStage(rgb: DoubleArray, index: Int) {
            var gr = rgb[0]
            var gg = rgb[1]
            var gb = rgb[2]
            if (postActive) {
                // RGB -> HSL.
                val cmax = maxOf(gr, gg, gb)
                val cmin = minOf(gr, gg, gb)
                val cdiff = cmax - cmin
                var hh = 0.0
                var ss = 0.0
                var ll = (cmax + cmin) / 2.0
                if (cdiff > 0.0) {
                    ss = if (ll > 0.5) {
                        cdiff / (2.0 - cmax - cmin)
                    } else {
                        cdiff / (cmax + cmin)
                    }
                    hh = when (cmax) {
                        gr -> 60.0 * ((gg - gb) / cdiff +
                            if (gg < gb) 6.0 else 0.0)
                        gg -> 60.0 * ((gb - gr) / cdiff + 2.0)
                        else -> 60.0 * ((gr - gg) / cdiff + 4.0)
                    }
                }
                // HSL colour mixer: the pixel's hue falls between
                // two band centers and the band weights split
                // linearly between them (see hslBandWeights), so
                // neighbouring bands blend smoothly. Achromatic
                // pixels (ss == 0) are left alone entirely, as a
                // mixer has no hue to act on there.
                //
                // Near-neutral fade-in (v0.18): a nearly gray pixel
                // has a meaningless, noise-driven hue, and applying
                // the full band adjustment for that random hue
                // turned sensor noise into luminance / colour
                // speckle. The adjustment now fades in with the
                // chroma (max - min channel, which unlike the HSL
                // saturation stays small for near-white and
                // near-black noise) over 0..NEUTRAL_FADE, so it is
                // continuous at gray; from NEUTRAL_FADE up it is
                // exactly the earlier formula.
                if (hslActive && ss > 0.0) {
                    val weights = hslBandWeights(hh)
                    var hueMix = 0.0
                    var satMix = 0.0
                    var lumMix = 0.0
                    for (k in 0 until 8) {
                        hueMix += weights[k] * hslHueAdj[k]
                        satMix += weights[k] * hslSatAdj[k]
                        lumMix += weights[k] * hslLumAdj[k]
                    }
                    val fade = (cdiff / NEUTRAL_FADE).coerceAtMost(1.0)
                    // Hue slider +/-100 maps to a +/-30 degree
                    // shift; saturation scales multiplicatively;
                    // luminance shifts by up to +/-0.25.
                    hh = (hh + hueMix * 30.0 * fade + 360.0) % 360.0
                    ss = (ss * (1.0 + satMix * fade)).coerceIn(0.0, 1.0)
                    ll = (ll + lumMix * 0.25 * fade).coerceIn(0.0, 1.0)
                }
                // Colour grading: each tonal range pulls the
                // pixel's hue toward its target hue and raises
                // saturation, weighted by a Gaussian over the
                // lightness. Lightness itself is never touched,
                // and achromatic pixels DO take on colour (that
                // is the point of grading), starting from the
                // range's hue.
                if (gradingActive) {
                    for (range in 0 until 3) {
                        val rangeSat = gradeSat[range]
                        if (rangeSat <= 0.0) continue
                        val center = when (range) {
                            0 -> 0.0
                            1 -> 0.5
                            else -> 1.0
                        }
                        val sigma = if (range == 1) 0.32 else 0.38
                        val dist = (ll - center) / sigma
                        val weight = exp(-0.5 * dist * dist)
                        val strength = weight * rangeSat / 100.0
                        if (strength <= 0.0) continue
                        // A gray pixel takes the range's hue; a
                        // coloured one is pulled toward it. Between
                        // the two (chroma 0..NEUTRAL_FADE) the
                        // results are blended as chroma vectors
                        // (v0.18), so a nearly gray pixel no longer
                        // keeps its random noise hue at full grading
                        // saturation - the speckle that made near-
                        // neutral areas blotchy.
                        val achroS = (strength * 0.6).coerceIn(0.0, 1.0)
                        if (ss <= 0.0) {
                            hh = gradeHue[range]
                            ss = achroS
                        } else {
                            var dh = gradeHue[range] - hh
                            dh = (dh + 540.0) % 360.0 - 180.0
                            // Opposite-hue taper (v0.18): at 180
                            // degrees from the target the shortest
                            // way round flips side, so pixels just
                            // either side of the opposite hue were
                            // pulled in opposite directions (a sky
                            // at ~210 graded toward orange 30 split
                            // into cyan and blue blotches). The
                            // pull now eases to 0 between 120 and
                            // 180 degrees away; up to 120 it is
                            // unchanged.
                            val adh = abs(dh)
                            val taper = if (adh <= 120.0) {
                                1.0
                            } else {
                                0.5 * (1.0 + cos(Math.PI * (adh - 120.0) / 60.0))
                            }
                            val chromH = (hh + dh * strength * 0.75 * taper + 360.0) % 360.0
                            val chromS = (ss + (1.0 - ss) * strength * 0.85)
                                .coerceIn(0.0, 1.0)
                            // Current chroma of the pixel (HSL
                            // saturation scaled back by lightness).
                            val chroma = ss * (1.0 - abs(2.0 * ll - 1.0))
                            if (chroma >= NEUTRAL_FADE) {
                                hh = chromH
                                ss = chromS
                            } else {
                                val t = chroma / NEUTRAL_FADE
                                val a0 = Math.toRadians(gradeHue[range])
                                val a1 = Math.toRadians(chromH)
                                val vx = achroS * cos(a0) * (1.0 - t) + chromS * cos(a1) * t
                                val vy = achroS * sin(a0) * (1.0 - t) + chromS * sin(a1) * t
                                ss = hypot(vx, vy).coerceIn(0.0, 1.0)
                                hh = if (ss > 0.0) {
                                    (Math.toDegrees(atan2(vy, vx)) + 360.0) % 360.0
                                } else {
                                    gradeHue[range]
                                }
                            }
                        }
                    }
                }
                // HSL -> RGB.
                if (ss <= 0.0) {
                    gr = ll
                    gg = ll
                    gb = ll
                } else {
                    val q = if (ll < 0.5) {
                        ll * (1.0 + ss)
                    } else {
                        ll + ss - ll * ss
                    }
                    val p2 = 2.0 * ll - q
                    val hn = hh / 360.0
                    gr = hueChannel(p2, q, hn + 1.0 / 3.0)
                    gg = hueChannel(p2, q, hn)
                    gb = hueChannel(p2, q, hn - 1.0 / 3.0)
                }
            }
            // Manual vignette (v0.7) is the last step, so
            // it scales the mixer's / grading's output too.
            if (vignetteActive) {
                val vf = vignetteFactor(index)
                gr *= vf
                gg *= vf
                gb *= vf
            }
            rgb[0] = gr
            rgb[1] = gg
            rgb[2] = gb
        }
    }

    /**
     * Chroma (max - min of the gamma-encoded channels, 0..1) below
     * which the HSL mixer and colour grading fade in instead of
     * acting at full strength (v0.18): pixels this close to gray
     * (about 10 of 255 levels) have no reliable hue. Above it both
     * tools behave exactly as before.
     */
    private const val NEUTRAL_FADE = 0.04

    /**
     * Center hues (degrees) of the 8 HSL mixer bands: red,
     * orange, yellow, green, aqua, blue, purple, magenta. The
     * order matches the hslHue / hslSat / hslLum lists in
     * EditParams and the chips in the UI.
     */
    private val HSL_BAND_CENTERS = doubleArrayOf(
        0.0, 30.0, 60.0, 120.0, 180.0, 240.0, 285.0, 330.0
    )

    /**
     * Triangular weights of the HSL mixer bands for [hue]
     * (degrees). The hue always falls inside one segment between
     * two neighbouring centers; the weight splits linearly
     * between those two bands (1 at the center itself, 0 at the
     * next center) and is 0 for every other band, so the bands
     * overlap smoothly and the weights always sum to 1. The last
     * segment wraps from magenta (330) back to red (360 = 0).
     */
    private fun hslBandWeights(hue: Double): DoubleArray {
        val weights = DoubleArray(8)
        val h = ((hue % 360.0) + 360.0) % 360.0
        for (i in 0 until 8) {
            val c0 = HSL_BAND_CENTERS[i]
            val c1 = if (i < 7) HSL_BAND_CENTERS[i + 1] else 360.0
            if (h >= c0 && h <= c1) {
                val t = if (c1 > c0) (h - c0) / (c1 - c0) else 0.0
                weights[i] = 1.0 - t
                weights[(i + 1) % 8] = t
                return weights
            }
        }
        // Unreachable for a normalized hue; stay safe.
        weights[0] = 1.0
        return weights
    }

    /**
     * One channel of the HSL -> RGB conversion: the standard
     * piecewise ramp between the two intermediate values [p]
     * and [q] at hue offset [tIn] (turns, wrapped to 0..1).
     */
    private fun hueChannel(p: Double, q: Double, tIn: Double): Double {
        var t = tIn
        if (t < 0.0) t += 1.0
        if (t > 1.0) t -= 1.0
        return when {
            t < 1.0 / 6.0 -> p + (q - p) * 6.0 * t
            t < 1.0 / 2.0 -> q
            t < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - t) * 6.0
            else -> p
        }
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
     * Builds the tone curve as a [size]-step LUT indexed by the
     * LINEAR channel value (same indexing as the gamma encode in
     * apply()). The curve itself is evaluated in gamma space:
     * x = v^(1/2.2), y = clamp(x + delta(x)), out = y^2.2.
     * A running maximum over the LUT entries guarantees the
     * sampled curve is non-decreasing even at extreme slider
     * combinations; the endpoints are pinned to 0 and 1.
     * The 8-bit path uses 4096 steps (as before v0.18); the
     * 16-bit export path uses 65536 with interpolation.
     */
    private fun buildToneCurveLut(p: EditParams, size: Int = 4096): FloatArray {
        val sh = p.curveShadows / 100.0
        val dk = p.curveDarks / 100.0
        val lt = p.curveLights / 100.0
        val hi = p.curveHighlights / 100.0
        val last = size - 1
        val lut = FloatArray(size)
        var runningMax = 0.0
        for (i in 0 until size) {
            val v = i / last.toDouble()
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
        lut[last] = 1f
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
        val rect = cropRectPx(bmp.width, bmp.height, p) ?: return bmp
        return Bitmap.createBitmap(bmp, rect[0], rect[1], rect[2], rect[3])
    }

    /** 16-bit counterpart of [applyGeometry] (v0.18), same framing. */
    private fun applyGeometry16(src: Image16, p: EditParams): Image16 {
        val rotated = src.rotated(p.rotation)
        val rect = cropRectPx(rotated.width, rotated.height, p) ?: return rotated
        return rotated.cropped(rect[0], rect[1], rect[2], rect[3])
    }

    /**
     * The crop of [p] in pixels for a [w] x [h] (post-rotation)
     * image, as (left, top, width, height); null when the crop
     * covers the whole image. Shared by both bit depths so their
     * framing is always identical.
     */
    private fun cropRectPx(w: Int, h: Int, p: EditParams): IntArray? {
        val cl = p.cropLeft.coerceIn(0f, 1f)
        val ct = p.cropTop.coerceIn(0f, 1f)
        val cr = p.cropRight.coerceIn(0f, 1f)
        val cb = p.cropBottom.coerceIn(0f, 1f)
        if (cl <= 0f && ct <= 0f && cr >= 1f && cb >= 1f) return null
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
        return intArrayOf(left, top, right - left, bottom - top)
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
     * 16-bit counterpart of [applyOutputSharpening] (v0.18): the
     * same 3x3 unsharp mask and amounts, on 16-bit values.
     * Returns a new image; [src] is left untouched.
     */
    fun applyOutputSharpening16(src: Image16, level: Int): Image16 {
        if (level <= 0) return src
        val amount = when (level) {
            1 -> 0.35
            2 -> 0.7
            else -> 1.1
        }
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val out = Image16(w, h)
        val sd = src.data
        val od = out.data
        ParallelRunner.runRanges(h, 32) { y0, y1 ->
            for (y in y0 until y1) {
                for (x in 0 until w) {
                    for (c in 0 until 3) {
                        var sum = 0
                        for (dy in -1..1) {
                            val gy = (y + dy).coerceIn(0, h - 1)
                            for (dx in -1..1) {
                                val gx = (x + dx).coerceIn(0, w - 1)
                                sum += sd[(gy * w + gx) * 3 + c].toInt() and 0xFFFF
                            }
                        }
                        val d = (y * w + x) * 3 + c
                        val center = sd[d].toInt() and 0xFFFF
                        od[d] = (center + amount * (center - sum / 9.0)).roundToInt()
                            .coerceIn(0, 65535).toShort()
                    }
                }
            }
        }
        return out
    }

    /**
     * Automatic correction, computed from the (unedited) working
     * image. Strengthened in v0.10 from light-only to a full
     * one-tap correction:
     *
     * - Exposure: shifts the median luminance toward a mid-gray
     *   target (118 in gamma space), expressed in EV and clamped
     *   to +/-1.5 so a mostly black or mostly white scene is not
     *   pushed to an extreme.
     * - Shadows: lifted when the dark end (5th percentile) is
     *   crushed near black, up to +70.
     * - Highlights: pulled down when the bright end (95th
     *   percentile) sits at the clipping point, down to -55.
     * - Contrast: raised when the p5..p95 spread is narrow
     *   (a flat, hazy shot), lowered slightly when it is very
     *   wide already.
     * - Blacks / whites: the black point is deepened when even
     *   the 1st percentile floats above it (washed-out blacks),
     *   and the white point is stretched when the 99th
     *   percentile never reaches it (dull highlights).
     * - Vibrance: raised when the average saturation is low.
     * - White balance: a gray-world estimate over mid-tone,
     *   not-too-colourful pixels, solved back through the
     *   app's own temperature / tint gain model (R = 1.6^t *
     *   1.18^u, G = 0.72^u, B = 0.55^t * 1.18^u) and applied
     *   at 75% strength, clamped to +/-60 on both sliders so
     *   a strongly coloured scene is not neutralised flat.
     *
     * Returns an EditParams with only those fields set; the
     * caller merges them into the current parameters so the
     * remaining settings (crop, curves, HSL, ...) survive.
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
        var satSum = 0.0
        var satCount = 0
        // Gray-world accumulators in linear space.
        var linR = 0.0
        var linG = 0.0
        var linB = 0.0
        var linCount = 0
        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val lum = (
                0.2126 * r + 0.7152 * g + 0.0722 * b
                ).roundToInt().coerceIn(0, 255)
            bins[lum]++
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            if (mx >= 25) {
                satSum += (mx - mn).toDouble() / mx.toDouble()
                satCount++
            }
            // Mid-tone, not strongly coloured pixels only: the
            // gray-world assumption breaks on large saturated
            // areas (a red car, a blue sky filling the frame).
            if (lum in 10..245 && mx > 0) {
                val lr = (r / 255.0).pow(2.2)
                val lg = (g / 255.0).pow(2.2)
                val lb = (b / 255.0).pow(2.2)
                val lMax = maxOf(lr, lg, lb)
                val lMin = minOf(lr, lg, lb)
                if (lMin > 0.002 && lMax / lMin <= 3.0) {
                    linR += lr
                    linG += lg
                    linB += lb
                    linCount++
                }
            }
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
        val p1 = percentile(0.01)
        val p5 = percentile(0.05)
        val p95 = percentile(0.95)
        val p99 = percentile(0.99)
        // Low-key (night) detection (v0.17.1): when a large
        // share of the frame is genuinely dark, the scene is
        // MEANT to be dark. Aiming its median at a daylight
        // target blasts the mood away and lifts the noise
        // floor, so the exposure target and most strengths
        // ease off as the dark share grows. Daylight samples
        // measure a dark share of 0.02-0.05 (unaffected); a
        // night street scene measures 0.35+.
        var darkCount = 0L
        for (i in 0 until 40) darkCount += bins[i]
        val darkFrac = darkCount / total
        val lowKey = ((darkFrac - 0.22) / 0.23).coerceIn(0.0, 1.0)
        // Strengths retuned in v0.16.1: the first tuning read as
        // "extreme" on real scenes - the point stretches and the
        // contrast compounded with the standard profile into
        // crushed blacks and glaring whites. Everything is now
        // applied at a reduced strength with tighter clamps,
        // and the shadow lift starts a little earlier so a
        // large dark area keeps some detail instead of going
        // pitch black.
        val exposureTarget = 112.0 - 44.0 * lowKey
        val exposureStrength = 0.8 - 0.25 * lowKey
        val exposure = if (median > 0) {
            (log2(exposureTarget / median.toDouble()) * exposureStrength)
                .toFloat().coerceIn(-1.2f, 1.2f)
        } else {
            // More than half of the sample is pure black; give
            // a strong lift rather than dividing by zero.
            (1.2 - 0.6 * lowKey).toFloat()
        }
        val shadows = (((36 - p5) * 1.1) * (1.0 - 0.55 * lowKey))
            .toFloat().coerceIn(0f, 60f)
        val highlights = (-(p95 - 230) * 1.3).toFloat().coerceIn(-55f, 0f)
        val spread = p95 - p5
        val contrastRaw = ((185 - spread) * 0.15).toFloat()
            .coerceIn(-10f, 25f)
        val contrast = if (contrastRaw > 0f) {
            (contrastRaw * (1.0 - 0.3 * lowKey)).toFloat()
        } else {
            contrastRaw
        }
        val blacks = if (p1 > 12) {
            (-(p1 - 12) * 0.5).toFloat().coerceIn(-25f, 0f)
        } else {
            0f
        }
        val whites = if (p99 < 238) {
            ((238 - p99) * 0.5).toFloat().coerceIn(0f, 25f)
        } else {
            0f
        }
        val avgSat = if (satCount > 0) satSum / satCount else 0.0
        val vibrance = if (avgSat < 0.16) {
            (((0.16 - avgSat) * 160.0) * (1.0 - 0.4 * lowKey))
                .toFloat().coerceIn(0f, 25f)
        } else {
            0f
        }
        var temperature = 0f
        var tint = 0f
        if (linCount >= 64) {
            val meanR = linR / linCount
            val meanG = linG / linCount
            val meanB = linB / linCount
            if (meanR > 1e-6 && meanG > 1e-6 && meanB > 1e-6) {
                // Desired channel gains (normalised to G), solved
                // through the app's gain model:
                //   ln(R/G) = t * ln 1.6 + u * ln(1.18 / 0.72)
                //   ln(B/G) = t * ln 0.55 + u * ln(1.18 / 0.72)
                val lnRg = ln(meanG / meanR)
                val lnBg = ln(meanG / meanB)
                val lnTempSpan = ln(1.6 / 0.55)
                val lnTintSpan = ln(1.18 / 0.72)
                val tSolved = (lnRg - lnBg) / lnTempSpan
                val uSolved = (lnRg - tSolved * ln(1.6)) / lnTintSpan
                // 75% strength: a full neutralisation often
                // looks sterile on real scenes. Night scenes
                // ease off further (v0.17.1): city light is
                // warm on purpose, and gray-world would fight
                // it for no benefit.
                val wbStrength = 0.75 * (1.0 - 0.4 * lowKey)
                temperature = (tSolved * wbStrength * 100.0).toFloat()
                    .coerceIn(-60f, 60f)
                tint = (uSolved * wbStrength * 100.0).toFloat()
                    .coerceIn(-60f, 60f)
            }
        }
        return EditParams(
            exposure = exposure,
            shadows = shadows,
            highlights = highlights,
            contrast = contrast,
            blacks = blacks,
            whites = whites,
            vibrance = vibrance,
            temperature = temperature,
            tint = tint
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
