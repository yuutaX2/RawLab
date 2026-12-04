package com.amano.rawlab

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
    // Parametric tone curve (v0.5): one slider per tonal region,
    // applied after contrast. All -100..+100, 0 is neutral.
    val curveHighlights: Float = 0f,
    val curveLights: Float = 0f,
    val curveDarks: Float = 0f,
    val curveShadows: Float = 0f,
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
            vibrance == 0f &&
            curveHighlights == 0f && curveLights == 0f &&
            curveDarks == 0f && curveShadows == 0f
    }

    /** True when all four parametric tone curve sliders are 0. */
    fun hasNoCurveEdits(): Boolean {
        return curveHighlights == 0f && curveLights == 0f &&
            curveDarks == 0f && curveShadows == 0f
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
        o.put("curveHighlights", curveHighlights.toDouble())
        o.put("curveLights", curveLights.toDouble())
        o.put("curveDarks", curveDarks.toDouble())
        o.put("curveShadows", curveShadows.toDouble())
        o.put("cropLeft", cropLeft.toDouble())
        o.put("cropTop", cropTop.toDouble())
        o.put("cropRight", cropRight.toDouble())
        o.put("cropBottom", cropBottom.toDouble())
        o.put("rotation", rotation)
        return o.toString()
    }

    companion object {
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
