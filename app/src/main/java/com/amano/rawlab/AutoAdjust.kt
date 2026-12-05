package com.amano.rawlab

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Automatic corrections (v0.19), modelled on Lightroom's split
 * between "Auto" (tone) and "WB: Auto". It replaces the single
 * open-loop ImageProcessor.autoLightParams of v0.10 - v0.18.
 *
 * Auto tone is CLOSED LOOP. The old version derived every slider
 * from the input histogram independently, so the sliders
 * compounded with each other and with the standard profile
 * (exposure + whites + contrast all pushing the same highlights)
 * and the result missed its targets in either direction. Here a
 * small copy of the photo (long side [SAMPLE_EDGE]) is run
 * through the real ImageProcessor pipeline for every candidate
 * value, and each slider is solved by bisection against a target
 * measured on that simulated OUTPUT:
 *
 * - exposure: the centre-weighted median luminance moves part of
 *   the way toward a scene-dependent target (partial correction
 *   keeps the photo's intent: a bright scene stays bright),
 * - contrast: the p10..p90 spread is pulled into a comfortable
 *   band (flat / hazy shots gain, extreme ones ease off),
 * - highlights: near-clipping highlights (that are not already
 *   clipped in the source) are pulled down,
 * - shadows: a crushed 5th percentile is lifted,
 * - whites / blacks: the 99.5th / 0.5th percentiles are placed
 *   near the ends of the range without clipping,
 * and the round runs twice so the sliders settle together.
 *
 * Scene analysis drives the targets and is reported to the user:
 * night / dark scenes keep their mood, high-dynamic-range scenes
 * (backlight) get shadow lift and highlight recovery, bright
 * scenes (snow, beach) are not pulled down to mid gray, flat
 * scenes gain contrast.
 *
 * Auto white balance uses an iteratively re-weighted near-neutral
 * estimate in log-chroma space: starting from the current
 * rendering's neutral, it repeatedly averages the pixels closest
 * to the current estimate with a shrinking radius, which locks
 * onto the gray / white surfaces and ignores large coloured areas
 * (grass, sky, a red car). Its confidence - how much of the photo
 * sits near that neutral - scales the correction, so a photo with
 * no neutral content is barely touched instead of being pushed to
 * the complementary colour.
 */
object AutoAdjust {

    private const val SAMPLE_EDGE = 200

    /** Auto tone result: the tone sliders plus what was decided. */
    class ToneResult(
        val exposure: Float,
        val contrast: Float,
        val highlights: Float,
        val shadows: Float,
        val whites: Float,
        val blacks: Float,
        val vibrance: Float,
        val saturation: Float,
        /** Only set for flat (hazy) scenes; 0 otherwise. */
        val dehaze: Float,
        /** Short scene description, e.g. "明暗差の大きい場面（逆光など）". */
        val scene: String,
        /** What the correction did, e.g. "シャドウを持ち上げ、ハイライトを抑制". */
        val actions: String
    ) {
        fun applyTo(p: EditParams): EditParams = p.copy(
            exposure = exposure,
            contrast = contrast,
            highlights = highlights,
            shadows = shadows,
            whites = whites,
            blacks = blacks,
            vibrance = vibrance,
            saturation = saturation,
            dehaze = dehaze
        )
    }

    /** Auto white balance result. */
    class WbResult(
        val temperature: Float,
        val tint: Float,
        /** 0..1, share of the photo close to the estimated neutral. */
        val confidence: Double,
        val note: String
    ) {
        fun applyTo(p: EditParams): EditParams = p.copy(
            temperature = temperature,
            tint = tint
        )
    }

    /**
     * The analysis sample: [base] (the unedited, profiled working
     * image) with the photo's rotation and crop from [p] applied,
     * so the corrections are measured on what is actually framed,
     * downscaled to [SAMPLE_EDGE] on the long side.
     */
    fun sampleFor(base: Bitmap, p: EditParams): Bitmap {
        val geo = ImageProcessor.apply(
            base,
            EditParams(
                rotation = p.rotation,
                cropLeft = p.cropLeft,
                cropTop = p.cropTop,
                cropRight = p.cropRight,
                cropBottom = p.cropBottom
            )
        )
        val longest = maxOf(geo.width, geo.height)
        if (longest <= SAMPLE_EDGE) return geo
        val scale = SAMPLE_EDGE.toDouble() / longest
        val w = (geo.width * scale).roundToInt().coerceAtLeast(2)
        val h = (geo.height * scale).roundToInt().coerceAtLeast(2)
        return Bitmap.createScaledBitmap(geo, w, h, true)
    }

    // ------------------------------------------------------------
    // Statistics
    // ------------------------------------------------------------

    private const val BINS = 1024

    /** Luminance / colour statistics of one (simulated) sample. */
    private class Stats(
        private val hist: LongArray,
        private val total: Long,
        private val wHist: DoubleArray,
        private val wTotal: Double,
        private val unclippedHist: LongArray,
        private val unclippedTotal: Long,
        val meanChroma: Double
    ) {
        fun percentile(f: Double): Double = pct(hist, total.toDouble(), f)

        fun weightedPercentile(f: Double): Double {
            val target = wTotal * f
            var acc = 0.0
            for (i in 0 until BINS) {
                acc += wHist[i]
                if (acc >= target) return (i + 0.5) / BINS
            }
            return 1.0
        }

        /** Percentile over pixels that were not clipped in the source. */
        fun unclippedPercentile(f: Double): Double {
            if (unclippedTotal == 0L) return 0.0
            return pct(unclippedHist, unclippedTotal.toDouble(), f)
        }

        /** Share of source-unclipped pixels at or above [v]. */
        fun unclippedFractionAbove(v: Double): Double {
            if (unclippedTotal == 0L) return 0.0
            val lim = (v * BINS).toInt().coerceIn(0, BINS)
            var acc = 0L
            for (i in lim until BINS) acc += unclippedHist[i]
            return acc.toDouble() / unclippedTotal
        }

        fun fractionBelow(v: Double): Double {
            val lim = (v * BINS).toInt().coerceIn(0, BINS)
            var acc = 0L
            for (i in 0 until lim) acc += hist[i]
            return acc.toDouble() / total
        }

        fun fractionAbove(v: Double): Double {
            val lim = (v * BINS).toInt().coerceIn(0, BINS)
            var acc = 0L
            for (i in lim until BINS) acc += hist[i]
            return acc.toDouble() / total
        }

        private fun pct(h: LongArray, n: Double, f: Double): Double {
            val target = n * f
            var acc = 0L
            for (i in 0 until BINS) {
                acc += h[i]
                if (acc >= target) return (i + 0.5) / BINS
            }
            return 1.0
        }
    }

    /**
     * Statistics of [b]. Luminance is the Rec. 709 weighting of
     * the gamma-encoded channels (a perceptual lightness proxy).
     * [clipped] marks pixels already clipped in the source (any
     * channel at 250+); they are left out of the highlight
     * percentiles, since no slider can recover them and pulling
     * them down only turns white into gray.
     */
    private fun measure(b: Bitmap, clipped: BooleanArray, weights: FloatArray): Stats {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val hist = LongArray(BINS)
        val wHist = DoubleArray(BINS)
        val uHist = LongArray(BINS)
        var wTotal = 0.0
        var uTotal = 0L
        var chromaSum = 0.0
        var chromaN = 0
        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val bl = p and 0xFF
            val y = (0.2126 * r + 0.7152 * g + 0.0722 * bl) / 255.0
            val bin = (y * BINS).toInt().coerceIn(0, BINS - 1)
            hist[bin]++
            wHist[bin] += weights[i].toDouble()
            wTotal += weights[i]
            if (!clipped[i]) {
                uHist[bin]++
                uTotal++
            }
            if (y > 0.1 && y < 0.9) {
                chromaSum += (maxOf(r, g, bl) - minOf(r, g, bl)) / 255.0
                chromaN++
            }
        }
        return Stats(
            hist, px.size.toLong(), wHist, wTotal, uHist, uTotal,
            if (chromaN > 0) chromaSum / chromaN else 0.0
        )
    }

    /**
     * Centre-weighted metering weights, like a camera's
     * centre-weighted mode: a Gaussian bump over the middle of the
     * frame on top of a uniform floor, so the subject counts more
     * but the edges still matter.
     */
    private fun centerWeights(w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val dy = ((y + 0.5) / h - 0.5) / 0.32
            for (x in 0 until w) {
                val dx = ((x + 0.5) / w - 0.5) / 0.32
                out[y * w + x] = (0.3 + 0.7 * exp(-0.5 * (dx * dx + dy * dy))).toFloat()
            }
        }
        return out
    }

    private fun c01(v: Double): Double = v.coerceIn(0.0, 1.0)

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    /**
     * Golden-section search for the minimum of [f] on [lo, hi]
     * ([evals] evaluations). The cost is not guaranteed unimodal,
     * but along one slider with the others fixed it is close to
     * it in practice, and the result is always inside the range.
     */
    private fun goldenMin(lo: Double, hi: Double, evals: Int, f: (Double) -> Double): Double {
        val g = (sqrt(5.0) - 1.0) / 2.0
        var a = lo
        var b = hi
        var c = b - g * (b - a)
        var d = a + g * (b - a)
        var fc = f(c)
        var fd = f(d)
        repeat(evals - 2) {
            if (fc < fd) {
                b = d
                d = c
                fd = fc
                c = b - g * (b - a)
                fc = f(c)
            } else {
                a = c
                c = d
                fc = fd
                d = a + g * (b - a)
                fd = f(d)
            }
        }
        return if (fc < fd) c else d
    }

    // ------------------------------------------------------------
    // Auto tone
    // ------------------------------------------------------------

    /**
     * Solves the tone sliders for [sample] (see [sampleFor]), with
     * the white balance [temperature] / [tint] that will be in
     * effect, so the tone is judged on the colours the user sees.
     *
     * The sliders are found together by minimising one cost over
     * the simulated output (coordinate descent, golden-section
     * search per slider, three rounds): a brightness term pulls
     * the centre-weighted median toward the scene's target,
     * penalty terms push against clipped highlights, crushed
     * shadows, washed-out blacks and a dull top end, a mid-tone
     * spread term asks for a natural amount of contrast, and a
     * small cost on every slider's magnitude keeps the sliders
     * from fighting each other (e.g. contrast up while blacks go
     * up to undo it) - the simplest combination that reaches the
     * look wins.
     */
    fun autoTone(sample: Bitmap, temperature: Float, tint: Float): ToneResult {
        val w = sample.width
        val h = sample.height
        val src = IntArray(w * h)
        sample.getPixels(src, 0, w, 0, 0, w, h)
        val clipped = BooleanArray(src.size) { i ->
            val p = src[i]
            ((p shr 16) and 0xFF) >= 250 || ((p shr 8) and 0xFF) >= 250 || (p and 0xFF) >= 250
        }
        val weights = centerWeights(w, h)
        fun stats(p: EditParams): Stats = measure(ImageProcessor.apply(sample, p), clipped, weights)
        var cur = EditParams(temperature = temperature, tint = tint)

        // Scene analysis on the white-balanced, untoned input.
        val s0 = stats(cur)
        val darkFrac = s0.fractionBelow(0.157)
        val brightFrac = s0.fractionAbove(0.85)
        val median0 = s0.percentile(0.5)
        val spread0 = s0.percentile(0.95) - s0.percentile(0.05)
        // High dynamic range (backlight, sun in frame): lots of
        // deep shadow AND lots of bright area at the same time.
        val hdr = c01((brightFrac - 0.08) / 0.12) * c01((darkFrac - 0.08) / 0.12)
        // Night / low-key: a large dark share WITHOUT a large bright
        // area (that would be the HDR case instead).
        val lowKey = c01((darkFrac - 0.22) / 0.23) * (1.0 - hdr)
        // High-key (snow, beach, white studio): bright median and
        // almost no deep shadow.
        val highKey = c01((median0 - 0.58) / 0.12) * c01((0.06 - darkFrac) / 0.04)
        // Flat (haze, fog, overcast): narrow tonal spread.
        val flat = c01((0.36 - spread0) / 0.14) * (1.0 - lowKey)

        val scene = when {
            lowKey >= 0.5 -> "夜景・暗い場面"
            hdr >= 0.5 -> "明暗差の大きい場面（逆光など）"
            highKey >= 0.5 -> "明るい場面（雪・砂浜など）"
            flat >= 0.5 -> "コントラストの低い場面（霞・曇りなど）"
            else -> "標準的な場面"
        }

        // Metering: the centre-weighted median. In HDR scenes it
        // sits in the bright background; the exposure correction
        // is mostly switched off there (see strength) so the
        // background holds while the shadow term lifts the subject.
        fun meter(st: Stats): Double = st.weightedPercentile(0.5).coerceAtLeast(0.005)
        var target = 0.46
        target = lerp(target, 0.27, lowKey)
        target = lerp(target, 0.40, hdr)
        val wMed0 = meter(s0).coerceAtLeast(0.02)
        if (highKey > 0.0) {
            target = lerp(target, maxOf(target, minOf(wMed0, 0.74)), highKey)
        }
        // Partial correction in log space keeps some of the
        // photo's own brightness (the photographer's intent).
        // HDR scenes mostly keep their overall exposure: the
        // shadow and highlight terms below do the work there (lift
        // the backlit subject, hold the bright background).
        val strength = (0.80 - 0.30 * lowKey - 0.40 * flat) * (1.0 - 0.7 * hdr)
        val medianTarget = exp(ln(wMed0) + strength * (ln(target) - ln(wMed0)))
        val lnTarget = ln(medianTarget)

        // Shadow check: the 5th percentile normally; for HDR scenes
        // a higher percentile, because there the "shadow" is a
        // whole backlit subject, not a few dark corners.
        val shadowPct = 0.05 + 0.20 * hdr
        val shadowTarget = lerp(lerp(0.07, 0.025, lowKey), 0.34, hdr)
        val blackTarget = lerp(0.05, 0.02, lowKey)
        val whiteTarget = lerp(0.95, 0.88, lowKey)
        val crushAllowed = lerp(0.01, 0.06, lowKey)
        // Mid-tone spread (p25..p75) is only corrected outside a
        // comfortable band, so a naturally soft or punchy photo is
        // left alone and only clearly flat ones gain contrast.
        val spreadLow = lerp(0.18, 0.22, flat)
        val spreadHigh = 0.38
        val spreadWeight = lerp(lerp(4.0, 14.0, flat), 1.0, maxOf(hdr, lowKey))
        val exposureWeight = 30.0 * (1.0 - 0.7 * hdr)

        fun cost(p: EditParams): Double {
            val st = stats(p)
            val med = meter(st)
            // In HDR scenes the centre-weighted median often sits on
            // the backlit subject itself, so lifting the subject
            // raises it; being brighter than the target is therefore
            // hardly penalised there (only darker is).
            val dl = ln(med) - lnTarget
            var c = exposureWeight * dl * dl * (if (dl > 0.0) 1.0 - 0.9 * hdr else 1.0)
            // Highlights about to clip (source-unclipped pixels),
            // and newly clipped ones.
            val p99 = st.unclippedPercentile(0.99)
            if (p99 > 0.94) c += 400.0 * (p99 - 0.94) * (p99 - 0.94)
            c += 200.0 * st.unclippedFractionAbove(0.985)
            // Crushed shadows: too large a share at near-black, and
            // a 5th percentile below the scene's shadow target.
            val crush = st.fractionBelow(0.03)
            if (crush > crushAllowed) c += 40.0 * (crush - crushAllowed)
            val p05 = st.percentile(shadowPct)
            if (p05 < shadowTarget) {
                c += (120.0 + 400.0 * hdr) * (shadowTarget - p05) * (shadowTarget - p05)
            }
            // Washed-out blacks.
            val p005 = st.percentile(0.005)
            // Eased in HDR scenes, where the darkest area is the
            // backlit subject that the shadow term is lifting.
            if (p005 > blackTarget) {
                c += 25.0 * (1.0 - 0.85 * hdr) * (p005 - blackTarget) * (p005 - blackTarget)
            }
            // Dull top end (never reaching near-white).
            val p995 = st.percentile(0.995)
            if (p995 < whiteTarget) c += 40.0 * (whiteTarget - p995) * (whiteTarget - p995)
            // Mid-tone contrast.
            val spread = st.percentile(0.75) - st.percentile(0.25)
            if (spread < spreadLow) c += spreadWeight * (spreadLow - spread) * (spreadLow - spread)
            if (spread > spreadHigh) c += spreadWeight * (spread - spreadHigh) * (spread - spreadHigh)
            // Slider economy: prefer the smallest set of moves.
            c += 0.05 * p.exposure * p.exposure
            val q = (p.contrast * p.contrast + p.highlights * p.highlights +
                p.shadows * p.shadows + p.whites * p.whites +
                p.blacks * p.blacks + p.dehaze * p.dehaze) / 10000.0
            c += 0.08 * q
            return c
        }

        val hiMin = -(60.0 + 25.0 * hdr)
        val shMax = 60.0 + 25.0 * hdr
        repeat(3) { round ->
            val evals = if (round == 0) 12 else 8
            cur = cur.copy(exposure = goldenMin(-2.0, 2.0, evals) { v ->
                cost(cur.copy(exposure = v.toFloat()))
            }.toFloat())
            // Lightroom-style directions: auto only recovers
            // highlights and lifts shadows, never the reverse.
            cur = cur.copy(highlights = goldenMin(hiMin, 0.0, evals) { v ->
                cost(cur.copy(highlights = v.toFloat()))
            }.toFloat())
            cur = cur.copy(shadows = goldenMin(0.0, shMax, evals) { v ->
                cost(cur.copy(shadows = v.toFloat()))
            }.toFloat())
            cur = cur.copy(whites = goldenMin(-15.0, 45.0, evals) { v ->
                cost(cur.copy(whites = v.toFloat()))
            }.toFloat())
            cur = cur.copy(blacks = goldenMin(-45.0, 15.0, evals) { v ->
                cost(cur.copy(blacks = v.toFloat()))
            }.toFloat())
            cur = cur.copy(contrast = goldenMin(-15.0, 30.0, evals) { v ->
                cost(cur.copy(contrast = v.toFloat()))
            }.toFloat())
            // Flat (hazy) scenes may also use dehaze, the one tool
            // that stretches a lifted, low-contrast tonal range
            // without crushing.
            if (flat > 0.3) {
                cur = cur.copy(dehaze = goldenMin(0.0, 35.0 * flat, evals) { v ->
                    cost(cur.copy(dehaze = v.toFloat()))
                }.toFloat())
            }
        }
        // Final exposure touch-up after the other sliders moved.
        cur = cur.copy(exposure = goldenMin(-2.0, 2.0, 12) { v ->
            cost(cur.copy(exposure = v.toFloat()))
        }.toFloat())

        // Colour: vibrance for a dull photo (open loop, mild).
        val chroma = stats(cur).meanChroma
        val chromaTarget = 0.16 - 0.04 * lowKey
        val vibrance = if (chroma < chromaTarget) {
            ((chromaTarget - chroma) / 0.10 * 25.0 * (1.0 - 0.4 * lowKey)).coerceIn(0.0, 20.0)
        } else {
            0.0
        }
        val saturation = if (chroma < 0.07) ((0.07 - chroma) * 100.0).coerceIn(0.0, 6.0) else 0.0

        // Values that would read as noise on the slider are
        // snapped to 0 (a +2 contrast is not a decision).
        fun tidy(v: Float, dead: Float): Float {
            val r = v.roundToInt().toFloat()
            return if (abs(r) < dead) 0f else r
        }
        val exposure = (cur.exposure * 100f).roundToInt() / 100f
        val contrast = tidy(cur.contrast, 3f)
        val highlights = tidy(cur.highlights, 3f)
        val shadows = tidy(cur.shadows, 3f)
        val whites = tidy(cur.whites, 3f)
        val blacks = tidy(cur.blacks, 3f)
        val dehaze = tidy(cur.dehaze, 3f)

        val acts = ArrayList<String>()
        if (abs(exposure) >= 0.1f) {
            acts.add(if (exposure > 0f) "明るく" else "暗く")
        } else {
            acts.add("明るさはほぼそのまま")
        }
        if (shadows >= 15f) acts.add("シャドウを持ち上げ")
        if (highlights <= -15f) acts.add("ハイライトを抑制")
        if (contrast >= 8f) acts.add("メリハリを追加")
        if (contrast <= -8f) acts.add("コントラストを和らげ")
        if (blacks <= -10f) acts.add("黒を締め")
        if (whites >= 10f) acts.add("白を伸ばし")
        if (dehaze >= 5f) acts.add("かすみを除去")
        if (vibrance >= 8.0) acts.add("色を少し鮮やかに")
        if (lowKey >= 0.5) acts.add("暗さの雰囲気は残しています")
        if (highKey >= 0.5) acts.add("明るさを保っています")
        return ToneResult(
            exposure, contrast, highlights, shadows, whites, blacks,
            vibrance.roundToInt().toFloat(), saturation.roundToInt().toFloat(),
            dehaze, scene, acts.joinToString("、")
        )
    }

    // ------------------------------------------------------------
    // Auto white balance
    // ------------------------------------------------------------

    /**
     * Auto white balance for [sample] (see [sampleFor]). The
     * estimate is of the colour cast in the CURRENT rendering
     * (as-shot white balance already applied); the result is the
     * absolute temperature / tint slider pair that removes it.
     * Night scenes (a large dark share) are corrected at half
     * strength, as their light colour is part of the mood.
     */
    fun autoWhiteBalance(sample: Bitmap): WbResult {
        val w = sample.width
        val h = sample.height
        val px = IntArray(w * h)
        sample.getPixels(px, 0, w, 0, 0, w, h)
        val us = DoubleArray(px.size)
        val vs = DoubleArray(px.size)
        val base = DoubleArray(px.size)
        var n = 0
        var dark = 0
        var measurable = 0.0
        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val y = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
            if (y < 0.157) dark++
            if (y < 0.06 || y > 0.95) continue
            if (maxOf(r, g, b) >= 250 || minOf(r, g, b) <= 3) continue
            val lr = (r / 255.0).pow(2.2)
            val lg = (g / 255.0).pow(2.2)
            val lb = (b / 255.0).pow(2.2)
            val u = ln(lr / lg)
            val v = ln(lb / lg)
            // Brighter surfaces carry a cleaner illuminant colour.
            val wt = sqrt(y)
            measurable += wt
            // Likely sky (bright, clearly blue, upper part of the
            // frame): blue sky is the classic false "neutral" that
            // drags an estimate warm, so it does not vote.
            val row = i / w
            if (row < h * 0.45 && y > 0.35 && v > 0.25 && v - u > 0.35) continue
            us[n] = u
            vs[n] = v
            base[n] = wt
            n++
        }
        val lowKey = c01((dark.toDouble() / px.size - 0.22) / 0.23)
        if (n < 200 || measurable <= 0.0) {
            return WbResult(0f, 0f, 0.0, "判断できる部分が少ないため補正していません")
        }
        // 1) Gray-world over everything that is not strongly
        //    coloured (within [radius] of the current estimate),
        //    twice with a shrinking radius: a robust start that a
        //    large saturated area (grass, a red wall) cannot move.
        var eu = 0.0
        var ev = 0.0
        for (radius in doubleArrayOf(1.1, 0.8)) {
            var su = 0.0
            var sv = 0.0
            var sw = 0.0
            for (i in 0 until n) {
                val du = us[i] - eu
                val dv = vs[i] - ev
                if (du * du + dv * dv > radius * radius) continue
                su += base[i] * us[i]
                sv += base[i] * vs[i]
                sw += base[i]
            }
            if (sw <= 1e-9) break
            eu = su / sw
            ev = sv / sw
        }
        // 2) Mean-shift from there with a shrinking bandwidth:
        //    settles on the densest near-neutral cluster (the gray
        //    and white surfaces under the scene light).
        var finalWeight = 0.0
        for (sigma in doubleArrayOf(0.30, 0.22, 0.16)) {
            var su = 0.0
            var sv = 0.0
            var sw = 0.0
            val k = 1.0 / (2.0 * sigma * sigma)
            for (i in 0 until n) {
                val du = us[i] - eu
                val dv = vs[i] - ev
                val wgt = base[i] * exp(-(du * du + dv * dv) * k)
                su += wgt * us[i]
                sv += wgt * vs[i]
                sw += wgt
            }
            if (sw <= 1e-9) break
            eu = su / sw
            ev = sv / sw
            finalWeight = sw
        }
        // Confidence: share of ALL measurable content that sits
        // near the estimated neutral (a photo made only of grass
        // has none). Then plausibility: real light sources vary
        // mostly along the warm-cool axis (u - v); a large
        // green-magenta component (u + v) is far more likely the
        // scene's own colour than the light's, so it lowers the
        // confidence.
        val coverage = finalWeight / measurable
        val gm = (eu + ev) / sqrt(2.0)
        val plaus = exp(-maxOf(0.0, abs(gm) - 0.12).let { it * it } / (2.0 * 0.12 * 0.12))
        val confidence = coverage * plaus
        val confFactor = c01((confidence - 0.08) / 0.22)
        // 85% at full confidence: a little of the light's own
        // colour is usually preferred to a sterile neutral.
        val strength = 0.85 * confFactor * (1.0 - 0.5 * lowKey)

        // Solve the app's gain model (see ImageProcessor):
        //   ln(R/G) = t ln 1.6 + k ln(1.18 / 0.72)
        //   ln(B/G) = t ln 0.55 + k ln(1.18 / 0.72)
        // for the gains that cancel the estimated cast (-eu, -ev).
        val lnRg = -eu
        val lnBg = -ev
        val tSolved = (lnRg - lnBg) / ln(1.6 / 0.55)
        val kSolved = (lnRg - tSolved * ln(1.6)) / ln(1.18 / 0.72)
        val temperature = (tSolved * strength * 100.0).coerceIn(-60.0, 60.0)
        val tint = (kSolved * strength * 100.0).coerceIn(-60.0, 60.0)
        val note = when {
            confFactor <= 0.05 -> "白・グレーの部分が見つからないため、ほぼ補正していません"
            lowKey >= 0.5 -> "夜景のため光源の色味を残して控えめに補正"
            confFactor < 0.6 -> "白・グレーの部分が少ないため控えめに補正（信頼度 中）"
            else -> "白・グレーの部分から推定（信頼度 高）"
        }
        return WbResult(
            temperature.roundToInt().toFloat(),
            tint.roundToInt().toFloat(),
            confidence,
            note
        )
    }
}
