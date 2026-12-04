package com.amano.rawlab

import org.json.JSONObject

/**
 * Non-destructive edit parameters. All values are slider units:
 * exposure is in EV, everything else is -100..+100.
 * Temperature / tint follow the usual convention: positive
 * temperature warms the image, positive tint adds magenta.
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
    val vibrance: Float = 0f
) {
    fun isDefault(): Boolean = this == EditParams()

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
        return o.toString()
    }

    companion object {
        fun fromJson(text: String?): EditParams {
            if (text.isNullOrEmpty()) return EditParams()
            return try {
                val o = JSONObject(text)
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
                    vibrance = o.optDouble("vibrance", 0.0).toFloat()
                )
            } catch (e: Exception) {
                EditParams()
            }
        }
    }
}
