package com.amano.rawlab.check

import com.amano.rawlab.*
import android.graphics.Bitmap
import kotlin.math.*

/** Synthetic Xperia-like DNG: 10-bit data in 16-bit containers, RGGB or GBRG. */
object Scene {
    // Sony-style ColorMatrix (D65), close in shape to real camera matrices.
    val CM2 = doubleArrayOf(0.5271, -0.0712, -0.0347, -0.6153, 1.3653, 0.2763, -0.1601, 0.2366, 0.7242)
    val CM1 = doubleArrayOf(0.6216, -0.1529, 0.0237, -0.5047, 1.2919, 0.2367, -0.0790, 0.1849, 0.6340)

    fun dng(w: Int, h: Int, cfa: IntArray = intArrayOf(0, 1, 1, 2), seed: Long = 1L, orientation: Int = 1): Pair<ByteArray, DngInfo> {
        val rnd = java.util.Random(seed)
        val neutral = floatArrayOf(0.5885f, 1f, 0.4444f)
        val bytes = ByteArray(8 + w * h * 2)
        bytes[0] = 'I'.code.toByte(); bytes[1] = 'I'.code.toByte(); bytes[2] = 42
        for (y in 0 until h) for (x in 0 until w) {
            val u = x / (w - 1.0); val v = y / (h - 1.0)
            // scene in linear light (neutral-relative): smooth sky ramp top, patches middle, gray ramp bottom
            var r: Double; var g: Double; var b: Double
            when {
                v < 0.35 -> { val t = 0.15 + 0.5 * u * (1 - v); r = t * 0.7; g = t * 0.85; b = t * 1.1 }
                v < 0.7 -> {
                    val k = (u * 6).toInt().coerceIn(0, 5)
                    val cols = arrayOf(doubleArrayOf(.6,.1,.08), doubleArrayOf(.1,.45,.12), doubleArrayOf(.08,.12,.55),
                        doubleArrayOf(.7,.6,.1), doubleArrayOf(.9,.9,.9), doubleArrayOf(1.6,1.5,1.3))
                    r = cols[k][0]; g = cols[k][1]; b = cols[k][2]
                }
                else -> { val t = u.pow(2.0) * 0.95; r = t; g = t; b = t }
            }
            val c = cfa[(y % 2) * 2 + (x % 2)]
            val sceneVal = when (c) { 0 -> r * neutral[0]; 2 -> b * neutral[2]; else -> g * neutral[1] }
            val noisy = sceneVal * 1023 + rnd.nextGaussian() * 1.2
            val dn = noisy.roundToInt().coerceIn(0, 1023)
            val o = 8 + (y * w + x) * 2
            bytes[o] = (dn and 0xFF).toByte(); bytes[o + 1] = (dn shr 8).toByte()
        }
        val offsets = LongArray(h) { 8L + it.toLong() * w * 2 }
        val counts = LongArray(h) { w.toLong() * 2 }
        val info = DngInfo(
            make = "Sony", model = "XQ-TEST", width = w, height = h, compression = 1,
            bitsPerSample = 16, cfaPattern = cfa, blackLevel = 0f, whiteLevel = 1023f,
            asShotNeutral = neutral, stripOffsets = offsets, stripByteCounts = counts,
            rowsPerStrip = 1, previewOffset = -1, previewLength = 0, ifdCount = 1,
            orientation = orientation, colorMatrix1 = CM1, colorMatrix2 = CM2,
            calibrationIlluminant1 = 17, calibrationIlluminant2 = 21
        )
        return Pair(bytes, info)
    }

    /** Parameter sets that touch every pipeline stage. */
    fun paramSets(): List<Pair<String, EditParams>> = listOf(
        "default" to EditParams(),
        "light" to EditParams(exposure = 0.7f, contrast = 25f, highlights = -40f, shadows = 35f, whites = 10f, blacks = -15f),
        "color" to EditParams(temperature = 20f, tint = -10f, saturation = 15f, vibrance = 30f, dehaze = 25f),
        "curve" to EditParams(curveShadows = 30f, curveDarks = -20f, curveLights = 25f, curveHighlights = -15f),
        "hsl" to EditParams(hslHue = listOf(20f,0f,-10f,30f,0f,-25f,0f,10f), hslSat = listOf(30f,-20f,0f,40f,10f,25f,0f,-30f),
            hslLum = listOf(-10f,15f,0f,-20f,0f,10f,0f,5f), vignette = -30f),
        "grade" to EditParams(gradeShadowHue = 210f, gradeShadowSat = 40f, gradeHighHue = 40f, gradeHighSat = 30f, dehaze = -20f),
        "vignette" to EditParams(vignette = 45f, exposure = -0.3f),
        "geometry" to EditParams(rotation = 90, cropLeft = 0.1f, cropTop = 0.05f, cropRight = 0.85f, cropBottom = 0.9f, contrast = 10f),
        "lens" to EditParams(distortion = 30f, caRed = 15f, caBlue = -10f, exposure = 0.2f),
        "detail" to EditParams(detailSharpen = 60f, detailNoiseLuma = 40f, detailNoiseColor = 60f, clarity = 35f),
        "everything" to EditParams(exposure = 0.4f, contrast = 20f, highlights = -30f, shadows = 25f, temperature = -15f,
            vibrance = 20f, curveLights = 15f, hslSat = listOf(10f,0f,0f,0f,0f,20f,0f,0f), gradeMidHue = 30f, gradeMidSat = 20f,
            vignette = -20f, rotation = 270, cropLeft = 0.05f, cropRight = 0.95f, distortion = -20f, caRed = 5f,
            detailSharpen = 30f, clarity = -20f, detailNoiseColor = 20f, dehaze = 10f)
    )

    val locals = listOf(
        LocalAdjustment(id = 1, type = LocalAdjustType.RADIAL, values = LocalAdjustmentValues(exposure = 0.6f, saturation = 20f, temperature = 15f)),
        LocalAdjustment(id = 2, type = LocalAdjustType.LINEAR, values = LocalAdjustmentValues(highlights = -50f, contrast = 20f, shadows = 10f)),
        LocalAdjustment(id = 3, type = LocalAdjustType.BRUSH, values = LocalAdjustmentValues(exposure = -0.5f),
            strokes = listOf(listOf(0.2f to 0.3f, 0.3f to 0.35f, 0.4f to 0.4f)))
    )

    fun md5(b: Bitmap): String {
        val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val md = java.security.MessageDigest.getInstance("MD5")
        val buf = java.nio.ByteBuffer.allocate(px.size * 4); buf.asIntBuffer().put(px)
        md.update(buf.array())
        return md.digest().joinToString("") { "%02x".format(it) } + " " + b.width + "x" + b.height
    }
}
