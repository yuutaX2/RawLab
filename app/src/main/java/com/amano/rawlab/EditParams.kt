package com.amano.rawlab

import org.json.JSONArray
import org.json.JSONObject

/**
 * Non-destructive edit parameters. All values are slider units:
 * exposure is in EV, everything else is -100..+100.
 * Temperature / tint follow the usual convention: positive
 * temperature warms the image, positive tint adds magenta.
 *
 * Crop is stored as normalized coordinates (0..1) in the space of
 * the image AFTER [rotation] has been applied, matching the order
 * ImageProcessor.apply processes geometry (rotate, then crop).
 * Rotation is clockwise degrees: one of 0 / 90 / 180 / 270.
 */
data class EditParams(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    // Dehaze (v0.9): a per-pixel approximation applied by
    // ImageProcessor after the tone curve - positive values
    // stretch the dark point down and add saturation, negative
    // values lift the image toward a hazy gray. -100..+100,
    // 0 is neutral, so it belongs to hasNoPixelEdits().
    val dehaze: Float = 0f,
    // Parametric tone curve (v0.5): one slider per tonal region,
    // applied after contrast. All -100..+100, 0 is neutral.
    val curveHighlights: Float = 0f,
    val curveLights: Float = 0f,
    val curveDarks: Float = 0f,
    val curveShadows: Float = 0f,
    // HSL colour mixer (v0.6): 8 hue bands (red, orange, yellow,
    // green, aqua, blue, purple, magenta) x hue / saturation /
    // luminance adjustments, each -100..+100, 0 is neutral. The
    // lists always hold 8 entries; index order matches the band
    // center hues in ImageProcessor (0/30/60/120/180/240/285/330).
    val hslHue: List<Float> = List(8) { 0f },
    val hslSat: List<Float> = List(8) { 0f },
    val hslLum: List<Float> = List(8) { 0f },
    // Colour grading (v0.6): one hue (0..360 degrees) and one
    // saturation (0..100) per tonal range. A saturation of 0
    // disables that range, whatever its hue says.
    val gradeShadowHue: Float = 0f,
    val gradeShadowSat: Float = 0f,
    val gradeMidHue: Float = 0f,
    val gradeMidSat: Float = 0f,
    val gradeHighHue: Float = 0f,
    val gradeHighSat: Float = 0f,
    // Manual vignette correction (v0.7): -100..+100, 0 is
    // neutral. Positive lifts the corners, negative darkens
    // them. Applied by ImageProcessor as a radial gain in gamma
    // space, after colour grading.
    val vignette: Float = 0f,
    // Lens geometry corrections (v0.17): lateral chromatic
    // aberration (per-channel radial scaling, caRed / caBlue)
    // and radial distortion correction, applied by
    // LensCorrector at the start of ImageProcessor.apply,
    // before rotation / crop. All -100..+100, 0 is neutral.
    // They are resampling operations, not per-pixel edits, so
    // they are not part of hasNoPixelEdits() - check
    // hasNoLensEdits() instead.
    val caRed: Float = 0f,
    val caBlue: Float = 0f,
    val distortion: Float = 0f,
    // Detail (v0.7): spatial filters applied by DetailProcessor
    // to the edited bitmap, NOT per-pixel edits, so they are not
    // part of hasNoPixelEdits() - check hasNoDetailEdits()
    // instead. Each 0..100, 0 is off.
    val detailSharpen: Float = 0f,
    val detailNoiseLuma: Float = 0f,
    val detailNoiseColor: Float = 0f,
    // Clarity (v0.9): local contrast in the midtones, applied
    // by DetailProcessor as a spatial filter like the other
    // detail values, so it belongs to hasNoDetailEdits() and
    // NOT to hasNoPixelEdits(). -100..+100, 0 is neutral;
    // negative values soften the midtones instead.
    val clarity: Float = 0f,
    val cropLeft: Float = 0f,
    val cropTop: Float = 0f,
    val cropRight: Float = 1f,
    val cropBottom: Float = 1f,
    val rotation: Int = 0
) {
    fun isDefault(): Boolean = this == EditParams()

    /** True when every pixel-level slider is at its neutral value. */
    fun hasNoPixelEdits(): Boolean {
        return exposure == 0f && contrast == 0f && highlights == 0f &&
            shadows == 0f && whites == 0f && blacks == 0f &&
            temperature == 0f && tint == 0f && saturation == 0f &&
            vibrance == 0f && dehaze == 0f &&
            curveHighlights == 0f && curveLights == 0f &&
            curveDarks == 0f && curveShadows == 0f &&
            hasNoHslEdits() && hasNoGradingEdits() &&
            vignette == 0f
    }

    /** True when all four parametric tone curve sliders are 0. */
    fun hasNoCurveEdits(): Boolean {
        return curveHighlights == 0f && curveLights == 0f &&
            curveDarks == 0f && curveShadows == 0f
    }

    /** True when all 24 HSL mixer values are 0. */
    fun hasNoHslEdits(): Boolean {
        return hslHue.all { it == 0f } && hslSat.all { it == 0f } &&
            hslLum.all { it == 0f }
    }

    /**
     * True when colour grading cannot change anything. Only the
     * saturations matter: a range with saturation 0 is a no-op
     * whatever hue is stored for it.
     */
    fun hasNoGradingEdits(): Boolean {
        return gradeShadowSat == 0f && gradeMidSat == 0f &&
            gradeHighSat == 0f
    }

    /** True when all three lens geometry values are 0 (v0.17). */
    fun hasNoLensEdits(): Boolean {
        return caRed == 0f && caBlue == 0f && distortion == 0f
    }

    /**
     * True when all four detail (spatial filter) values are 0.
     * Kept separate from hasNoPixelEdits(): the detail filters
     * run on the finished bitmap in DetailProcessor, not inside
     * ImageProcessor.apply's per-pixel loop.
     */
    fun hasNoDetailEdits(): Boolean {
        return detailSharpen == 0f && detailNoiseLuma == 0f &&
            detailNoiseColor == 0f && clarity == 0f
    }

    /** Copy with one HSL hue-mixer value replaced (v0.6). */
    fun withHslHue(index: Int, value: Float): EditParams =
        copy(hslHue = replacedBand(hslHue, index, value))

    /** Copy with one HSL saturation-mixer value replaced (v0.6). */
    fun withHslSat(index: Int, value: Float): EditParams =
        copy(hslSat = replacedBand(hslSat, index, value))

    /** Copy with one HSL luminance-mixer value replaced (v0.6). */
    fun withHslLum(index: Int, value: Float): EditParams =
        copy(hslLum = replacedBand(hslLum, index, value))

    /** Serializes one HSL band list as a JSON array of 8 numbers. */
    private fun bandArray(list: List<Float>): JSONArray {
        val arr = JSONArray()
        for (i in 0 until 8) {
            arr.put(list.getOrElse(i) { 0f }.toDouble())
        }
        return arr
    }

    /**
     * Returns an 8-entry band list with [index] replaced by
     * [value]; missing entries of a short stored list read as 0,
     * so the result always has exactly 8 entries.
     */
    private fun replacedBand(
        list: List<Float>,
        index: Int,
        value: Float
    ): List<Float> {
        return List(8) { i ->
            if (i == index) value else list.getOrElse(i) { 0f }
        }
    }

    fun toJson(): String {
        val o = JSONObject()
        o.put("exposure", exposure.toDouble())
        o.put("contrast", contrast.toDouble())
        o.put("highlights", highlights.toDouble())
        o.put("shadows", shadows.toDouble())
        o.put("whites", whites.toDouble())
        o.put("blacks", blacks.toDouble())
        o.put("temperature", temperature.toDouble())
        o.put("tint", tint.toDouble())
        o.put("saturation", saturation.toDouble())
        o.put("vibrance", vibrance.toDouble())
        // Dehaze (v0.9).
        o.put("dehaze", dehaze.toDouble())
        o.put("curveHighlights", curveHighlights.toDouble())
        o.put("curveLights", curveLights.toDouble())
        o.put("curveDarks", curveDarks.toDouble())
        o.put("curveShadows", curveShadows.toDouble())
        // HSL mixer (v0.6): one JSON array of 8 numbers per kind.
        o.put("hslHue", bandArray(hslHue))
        o.put("hslSat", bandArray(hslSat))
        o.put("hslLum", bandArray(hslLum))
        // Colour grading (v0.6).
        o.put("gradeShadowHue", gradeShadowHue.toDouble())
        o.put("gradeShadowSat", gradeShadowSat.toDouble())
        o.put("gradeMidHue", gradeMidHue.toDouble())
        o.put("gradeMidSat", gradeMidSat.toDouble())
        o.put("gradeHighHue", gradeHighHue.toDouble())
        o.put("gradeHighSat", gradeHighSat.toDouble())
        // Vignette and detail keys (v0.7).
        o.put("vignette", vignette.toDouble())
        // Lens geometry keys (v0.17).
        o.put("caRed", caRed.toDouble())
        o.put("caBlue", caBlue.toDouble())
        o.put("distortion", distortion.toDouble())
        o.put("detailSharpen", detailSharpen.toDouble())
        o.put("detailNoiseLuma", detailNoiseLuma.toDouble())
        o.put("detailNoiseColor", detailNoiseColor.toDouble())
        // Clarity (v0.9).
        o.put("clarity", clarity.toDouble())
        o.put("cropLeft", cropLeft.toDouble())
        o.put("cropTop", cropTop.toDouble())
        o.put("cropRight", cropRight.toDouble())
        o.put("cropBottom", cropBottom.toDouble())
        o.put("rotation", rotation)
        return o.toString()
    }

    companion object {
        /**
         * Reads one HSL band array (v0.6). Anything that is not a
         * JSON array reads as all zeros; entries past the stored
         * length default to 0 and every entry is clamped to the
         * slider range, so a damaged saved value can never break
         * the 8-entry shape the rest of the app relies on.
         */
        private fun readBandArray(o: JSONObject, key: String): List<Float> {
            val arr = o.optJSONArray(key) ?: return List(8) { 0f }
            return List(8) { i ->
                arr.optDouble(i, 0.0).toFloat().coerceIn(-100f, 100f)
            }
        }

        fun fromJson(text: String?): EditParams {
            if (text.isNullOrEmpty()) return EditParams()
            return try {
                val o = JSONObject(text)
                // Crop keys were added in v0.3; older saved JSON has
                // none of them, so every read needs a default.
                val cl = o.optDouble("cropLeft", 0.0).toFloat().coerceIn(0f, 1f)
                val ct = o.optDouble("cropTop", 0.0).toFloat().coerceIn(0f, 1f)
                val cr = o.optDouble("cropRight", 1.0).toFloat().coerceIn(0f, 1f)
                val cb = o.optDouble("cropBottom", 1.0).toFloat().coerceIn(0f, 1f)
                val rawRotation = o.optInt("rotation", 0)
                val normalizedRotation = ((rawRotation % 360) + 360) % 360
                EditParams(
                    exposure = o.optDouble("exposure", 0.0).toFloat(),
                    contrast = o.optDouble("contrast", 0.0).toFloat(),
                    highlights = o.optDouble("highlights", 0.0).toFloat(),
                    shadows = o.optDouble("shadows", 0.0).toFloat(),
                    whites = o.optDouble("whites", 0.0).toFloat(),
                    blacks = o.optDouble("blacks", 0.0).toFloat(),
                    temperature = o.optDouble("temperature", 0.0).toFloat(),
                    tint = o.optDouble("tint", 0.0).toFloat(),
                    saturation = o.optDouble("saturation", 0.0).toFloat(),
                    vibrance = o.optDouble("vibrance", 0.0).toFloat(),
                    // Dehaze key was added in v0.9; older saved
                    // JSON has none of it, so default to 0.
                    dehaze = o.optDouble("dehaze", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    // Curve keys were added in v0.5; older saved
                    // JSON has none of them, so default to 0.
                    curveHighlights = o.optDouble("curveHighlights", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    curveLights = o.optDouble("curveLights", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    curveDarks = o.optDouble("curveDarks", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    curveShadows = o.optDouble("curveShadows", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    // HSL mixer and grading keys were added in
                    // v0.6; older saved JSON has none of them, so
                    // every read defaults to neutral. Broken band
                    // arrays (missing, wrong type, short) fall
                    // back per entry instead of failing the load.
                    hslHue = readBandArray(o, "hslHue"),
                    hslSat = readBandArray(o, "hslSat"),
                    hslLum = readBandArray(o, "hslLum"),
                    gradeShadowHue = o.optDouble("gradeShadowHue", 0.0)
                        .toFloat().coerceIn(0f, 360f),
                    gradeShadowSat = o.optDouble("gradeShadowSat", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    gradeMidHue = o.optDouble("gradeMidHue", 0.0)
                        .toFloat().coerceIn(0f, 360f),
                    gradeMidSat = o.optDouble("gradeMidSat", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    gradeHighHue = o.optDouble("gradeHighHue", 0.0)
                        .toFloat().coerceIn(0f, 360f),
                    gradeHighSat = o.optDouble("gradeHighSat", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    // Vignette / detail keys were added in v0.7;
                    // older saved JSON has none of them, so every
                    // read defaults to neutral / off.
                    vignette = o.optDouble("vignette", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    // Lens geometry keys were added in v0.17;
                    // older saved JSON has none of them, so
                    // every read defaults to neutral.
                    caRed = o.optDouble("caRed", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    caBlue = o.optDouble("caBlue", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    distortion = o.optDouble("distortion", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    detailSharpen = o.optDouble("detailSharpen", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    detailNoiseLuma = o.optDouble("detailNoiseLuma", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    detailNoiseColor = o.optDouble("detailNoiseColor", 0.0)
                        .toFloat().coerceIn(0f, 100f),
                    // Clarity key was added in v0.9; older saved
                    // JSON has none of it, so default to 0.
                    clarity = o.optDouble("clarity", 0.0)
                        .toFloat().coerceIn(-100f, 100f),
                    cropLeft = if (cr - cl >= 0.01f) cl else 0f,
                    cropTop = if (cb - ct >= 0.01f) ct else 0f,
                    cropRight = if (cr - cl >= 0.01f) cr else 1f,
                    cropBottom = if (cb - ct >= 0.01f) cb else 1f,
                    rotation = (normalizedRotation / 90) * 90
                )
            } catch (e: Exception) {
                EditParams()
            }
        }
    }
}
