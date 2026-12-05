package com.amano.rawlab

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Local (masked) adjustments, v0.9: brush strokes, a linear
 * gradient and a radial gradient, each carrying its own small
 * set of pixel adjustments that only apply inside its mask.
 *
 * Coordinate system: every position is normalized (0..1)
 * against the EDITED image as displayed - that is, the space
 * AFTER ImageProcessor.apply has run rotation and cropping,
 * exactly the bitmap the preview shows and the export builds.
 * A local adjustment therefore stays glued to the picture it
 * was painted on at any resolution (the masks are regenerated
 * from the normalized geometry at whatever size is processed),
 * but it does NOT follow a later change of the crop or
 * rotation: changing the geometry afterwards moves the image
 * under the masks. This is documented in the README.
 *
 * Storage: the list is serialized as a "localAdjustments"
 * array inside the same per-photo JSON document that holds
 * the EditParams (see MainActivity's store/load helpers). It
 * deliberately lives OUTSIDE EditParams, so neither the
 * undo/redo history (which snapshots EditParams) nor presets
 * (which store EditParams) ever touch local adjustments.
 */

/** The three mask shapes a local adjustment can take. */
enum class LocalAdjustType { BRUSH, LINEAR, RADIAL }

/**
 * The six adjustment values every local adjustment carries -
 * the same six sliders, ranges and defaults as the global
 * ones, so a local adjustment stacks naturally on top of the
 * global edit of the same name. Exposure is in EV, the rest
 * are -100..+100, all 0 is neutral.
 */
data class LocalAdjustmentValues(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val temperature: Float = 0f
) {
    /** True when none of the six values can change a pixel. */
    fun isAllZero(): Boolean {
        return exposure == 0f && contrast == 0f && highlights == 0f &&
            shadows == 0f && saturation == 0f && temperature == 0f
    }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("exposure", exposure.toDouble())
        o.put("contrast", contrast.toDouble())
        o.put("highlights", highlights.toDouble())
        o.put("shadows", shadows.toDouble())
        o.put("saturation", saturation.toDouble())
        o.put("temperature", temperature.toDouble())
        return o
    }

    companion object {
        /**
         * Reads the six values, each clamped to its slider
         * range; a missing or damaged object reads as all
         * zeros (a neutral, hence invisible, adjustment).
         */
        fun fromJson(o: JSONObject?): LocalAdjustmentValues {
            if (o == null) return LocalAdjustmentValues()
            fun read(key: String, min: Float, max: Float): Float {
                return o.optDouble(key, 0.0).toFloat().coerceIn(min, max)
            }
            return LocalAdjustmentValues(
                exposure = read("exposure", -3f, 3f),
                contrast = read("contrast", -100f, 100f),
                highlights = read("highlights", -100f, 100f),
                shadows = read("shadows", -100f, 100f),
                saturation = read("saturation", -100f, 100f),
                temperature = read("temperature", -100f, 100f)
            )
        }
    }
}

/**
 * One local adjustment. Only the fields of its [type] are
 * meaningful; the rest keep their defaults. The defaults put
 * a new linear gradient across the upper middle of the image
 * and a new radial gradient in the center, so a freshly added
 * adjustment is visible and grabbable right away.
 */
data class LocalAdjustment(
    val id: Long,
    val type: LocalAdjustType,
    val values: LocalAdjustmentValues = LocalAdjustmentValues(),
    // Feather 0..100: how soft the mask edge / transition is.
    val feather: Float = 50f,
    // BRUSH: strokes as lists of normalized (x, y) points.
    val strokes: List<List<Pair<Float, Float>>> = emptyList(),
    // BRUSH: stamp radius as a fraction of the image's short
    // side (0.08 = the stamp spans 16% of the short side).
    val brushSize: Float = 0.08f,
    // LINEAR: the gradient axis, start side has mask 1.
    val startX: Float = 0.5f,
    val startY: Float = 0.15f,
    val endX: Float = 0.5f,
    val endY: Float = 0.6f,
    // RADIAL: an axis-aligned ellipse (no rotation).
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    val radiusX: Float = 0.3f,
    val radiusY: Float = 0.3f,
    // RADIAL: false adjusts the inside, true the outside.
    val invert: Boolean = false
) {
    /** True when the mask covers at least one pixel. */
    fun hasArea(): Boolean {
        return when (type) {
            LocalAdjustType.BRUSH -> strokes.any { it.isNotEmpty() }
            else -> true
        }
    }

    /**
     * True when this adjustment can change the image at all:
     * it has a mask area and at least one non-zero value.
     * Ineffective adjustments are skipped by the processor, so
     * a list of them leaves the image bit-exact.
     */
    fun isEffective(): Boolean = hasArea() && !values.isAllZero()

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("type", type.name)
        o.put("feather", feather.toDouble())
        o.put("values", values.toJson())
        when (type) {
            LocalAdjustType.BRUSH -> {
                o.put("brushSize", brushSize.toDouble())
                val arr = JSONArray()
                for (stroke in strokes) {
                    val pts = JSONArray()
                    for ((x, y) in thinStroke(stroke, BRUSH_SAVE_MIN_DIST)) {
                        val pair = JSONArray()
                        pair.put(x.toDouble())
                        pair.put(y.toDouble())
                        pts.put(pair)
                    }
                    arr.put(pts)
                }
                o.put("strokes", arr)
            }
            LocalAdjustType.LINEAR -> {
                o.put("startX", startX.toDouble())
                o.put("startY", startY.toDouble())
                o.put("endX", endX.toDouble())
                o.put("endY", endY.toDouble())
            }
            LocalAdjustType.RADIAL -> {
                o.put("centerX", centerX.toDouble())
                o.put("centerY", centerY.toDouble())
                o.put("radiusX", radiusX.toDouble())
                o.put("radiusY", radiusY.toDouble())
                o.put("invert", invert)
            }
        }
        return o
    }

    companion object {
        /**
         * Reads one adjustment; returns null for an entry so
         * damaged that it has no usable type, so the caller can
         * skip just that entry. Every number is clamped to a
         * sane range, so a hand-edited or corrupted store can
         * never produce a mask that divides by zero or a stroke
         * list that explodes the file size on the next save.
         */
        fun fromJson(o: JSONObject): LocalAdjustment? {
            val type = try {
                LocalAdjustType.valueOf(o.optString("type", ""))
            } catch (e: Exception) {
                return null
            }
            fun coord(key: String, fallback: Double): Float {
                return o.optDouble(key, fallback).toFloat()
                    .coerceIn(-0.5f, 1.5f)
            }
            val strokes = ArrayList<List<Pair<Float, Float>>>()
            if (type == LocalAdjustType.BRUSH) {
                val arr = o.optJSONArray("strokes")
                var totalPoints = 0
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val ptsArr = arr.optJSONArray(i) ?: continue
                        val pts = ArrayList<Pair<Float, Float>>()
                        for (j in 0 until ptsArr.length()) {
                            val pair = ptsArr.optJSONArray(j) ?: continue
                            if (pair.length() < 2) continue
                            val x = pair.optDouble(0, 0.0).toFloat()
                                .coerceIn(-0.5f, 1.5f)
                            val y = pair.optDouble(1, 0.0).toFloat()
                                .coerceIn(-0.5f, 1.5f)
                            pts.add(Pair(x, y))
                            totalPoints++
                            if (totalPoints >= MAX_STORED_POINTS) break
                        }
                        if (pts.isNotEmpty()) strokes.add(pts)
                        if (totalPoints >= MAX_STORED_POINTS) break
                    }
                }
            }
            return LocalAdjustment(
                id = o.optLong("id", 0L),
                type = type,
                values = LocalAdjustmentValues.fromJson(
                    o.optJSONObject("values")
                ),
                feather = o.optDouble("feather", 50.0).toFloat()
                    .coerceIn(0f, 100f),
                strokes = strokes,
                brushSize = o.optDouble("brushSize", 0.08).toFloat()
                    .coerceIn(0.01f, 0.5f),
                startX = coord("startX", 0.5),
                startY = coord("startY", 0.15),
                endX = coord("endX", 0.5),
                endY = coord("endY", 0.6),
                centerX = coord("centerX", 0.5),
                centerY = coord("centerY", 0.5),
                radiusX = o.optDouble("radiusX", 0.3).toFloat()
                    .coerceIn(0.02f, 2f),
                radiusY = o.optDouble("radiusY", 0.3).toFloat()
                    .coerceIn(0.02f, 2f),
                invert = o.optBoolean("invert", false)
            )
        }
    }
}

/** Minimum normalized spacing between saved brush points. */
private const val BRUSH_SAVE_MIN_DIST = 0.002f

/** Cap on stored brush points per photo (all strokes summed). */
private const val MAX_STORED_POINTS = 20000

/** Cap on stored local adjustments per photo. */
private const val MAX_STORED_ADJUSTMENTS = 50

/**
 * Drops points that sit closer than [minDist] (normalized
 * Euclidean distance) to the previously kept point. The first
 * and the last point always survive, so thinning never changes
 * where a stroke starts or ends.
 */
fun thinStroke(
    points: List<Pair<Float, Float>>,
    minDist: Float
): List<Pair<Float, Float>> {
    if (points.size <= 2) return points
    val out = ArrayList<Pair<Float, Float>>(points.size)
    out.add(points[0])
    var lastKept = points[0]
    for (i in 1 until points.size - 1) {
        val p = points[i]
        val dx = p.first - lastKept.first
        val dy = p.second - lastKept.second
        if (dx * dx + dy * dy >= minDist * minDist) {
            out.add(p)
            lastKept = p
        }
    }
    out.add(points[points.size - 1])
    return out
}

/** Serializes the whole list as a JSON array (save format). */
fun localAdjustmentsToJson(list: List<LocalAdjustment>): JSONArray {
    val arr = JSONArray()
    for (adj in list) {
        arr.put(adj.toJson())
    }
    return arr
}

/**
 * Reads a list serialized by [localAdjustmentsToJson]. A null
 * array (older saved data has no such key) reads as an empty
 * list; damaged entries are skipped individually.
 */
fun localAdjustmentsFromJson(arr: JSONArray?): List<LocalAdjustment> {
    if (arr == null) return emptyList()
    val out = ArrayList<LocalAdjustment>()
    for (i in 0 until arr.length()) {
        if (out.size >= MAX_STORED_ADJUSTMENTS) break
        val obj = arr.optJSONObject(i) ?: continue
        val adj = LocalAdjustment.fromJson(obj) ?: continue
        out.add(adj)
    }
    return out
}

/**
 * Applies local adjustments to a finished bitmap (the output of
 * ImageProcessor.apply plus DetailProcessor), in list order.
 * For each adjustment a float mask (0..1) is built at the
 * bitmap's own resolution from the normalized geometry, the
 * adjustment's six values are run on every masked pixel with
 * the same formulas the global pipeline uses for those six
 * sliders, and the result is blended over the base pixel:
 * out = base + mask * (adjusted - base). Adjustments whose
 * values are all zero (or, for a brush, that have no strokes)
 * are skipped, and when every adjustment is skipped [apply]
 * returns [src] itself, bit-exact.
 */
object LocalAdjustProcessor {

    fun apply(
        src: Bitmap,
        adjustments: List<LocalAdjustment>,
        active: (() -> Boolean)? = null
    ): Bitmap {
        var current = src
        for (adj in adjustments) {
            if (!adj.isEffective()) continue
            current = applyOne(current, adj, active)
        }
        return current
    }

    /**
     * Builds the 0..1 mask of [adj] for a [w] x [h] image.
     * Pixel centers are sampled: pixel (x, y) has normalized
     * position ((x + 0.5) / w, (y + 0.5) / h).
     */
    fun buildMask(adj: LocalAdjustment, w: Int, h: Int): FloatArray {
        val mask = FloatArray(w * h)
        if (w <= 0 || h <= 0) return mask
        when (adj.type) {
            LocalAdjustType.BRUSH -> buildBrushMask(adj, w, h, mask)
            LocalAdjustType.LINEAR -> buildLinearMask(adj, w, h, mask)
            LocalAdjustType.RADIAL -> buildRadialMask(adj, w, h, mask)
        }
        return mask
    }

    /**
     * A small red-alpha bitmap of the mask, for the UI's mask
     * overlay: [targetW] pixels wide, with the source image's
     * aspect, red (255, 64, 48) at up to ~70% alpha where the
     * mask is 1 and fully transparent where it is 0.
     */
    fun buildMaskBitmap(
        adj: LocalAdjustment,
        srcW: Int,
        srcH: Int,
        targetW: Int
    ): Bitmap {
        val mw = targetW.coerceAtLeast(1)
        val mh = (targetW.toDouble() * srcH / srcW).roundToInt()
            .coerceAtLeast(1)
        val mask = buildMask(adj, mw, mh)
        val pixels = IntArray(mw * mh)
        for (i in pixels.indices) {
            val a = (mask[i] * 178f).roundToInt().coerceIn(0, 255)
            pixels[i] = (a shl 24) or (255 shl 16) or (64 shl 8) or 48
        }
        val bmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, mw, 0, 0, mw, mh)
        return bmp
    }

    /**
     * Brush mask: every stroke point stamps a soft disc of
     * radius brushSize (in short-side units) into the mask;
     * stamps add up and clamp at 1. The disc is solid out to
     * (1 - feather) of its radius and then falls off with a
     * smoothstep, so feather 0 is a hard-edged disc and feather
     * 100 fades over the whole radius. Only each stamp's
     * bounding box is visited, which keeps the cost at
     * points x disc area instead of points x image area.
     */
    private fun buildBrushMask(
        adj: LocalAdjustment,
        w: Int,
        h: Int,
        mask: FloatArray
    ) {
        val shortSide = minOf(w, h).toFloat()
        val radiusPx = (adj.brushSize * shortSide).coerceAtLeast(1f)
        val feather = (adj.feather / 100f).coerceIn(0f, 1f)
        for (stroke in adj.strokes) {
            for ((nx, ny) in stroke) {
                val cx = nx * w
                val cy = ny * h
                val x0 = maxOf(0, (cx - radiusPx).toInt())
                val x1 = minOf(w - 1, (cx + radiusPx).toInt())
                val y0 = maxOf(0, (cy - radiusPx).toInt())
                val y1 = minOf(h - 1, (cy + radiusPx).toInt())
                for (y in y0..y1) {
                    val rowBase = y * w
                    for (x in x0..x1) {
                        val d = hypot(
                            (x + 0.5f - cx).toDouble(),
                            (y + 0.5f - cy).toDouble()
                        ).toFloat() / radiusPx
                        if (d >= 1f) continue
                        val weight = discFalloff(d, feather)
                        if (weight <= 0f) continue
                        val idx = rowBase + x
                        val next = mask[idx] + weight
                        mask[idx] = if (next > 1f) 1f else next
                    }
                }
            }
        }
    }

    /** Soft-disc falloff: 1 inside (1 - feather) of the radius. */
    private fun discFalloff(d: Float, feather: Float): Float {
        if (feather <= 0f) return 1f
        val edge = 1f - feather
        if (d <= edge) return 1f
        val t = ((d - edge) / feather).coerceIn(0f, 1f)
        return 1f - t * t * (3f - 2f * t)
    }

    /**
     * Linear gradient mask: u is the pixel's projection onto
     * the start -> end axis (0 at the start point, 1 at the
     * end point, continuing past both). The mask is 1 on the
     * start side and 0 on the end side, with the transition
     * centered at u = 0.5 and spread over a width that grows
     * with feather (0.15 of the axis at feather 0, the whole
     * axis at feather 100), smoothed with a smoothstep so the
     * ramp has no kink at either end.
     */
    private fun buildLinearMask(
        adj: LocalAdjustment,
        w: Int,
        h: Int,
        mask: FloatArray
    ) {
        val ax = adj.endX - adj.startX
        val ay = adj.endY - adj.startY
        val lenSq = ax * ax + ay * ay
        if (lenSq < 1e-9f) {
            // Degenerate axis (start == end): no direction to
            // grade along; treat the whole image as the start
            // side instead of dividing by zero.
            mask.fill(1f)
            return
        }
        val ramp = 0.15f + 0.85f * (adj.feather / 100f).coerceIn(0f, 1f)
        for (y in 0 until h) {
            val ny = (y + 0.5f) / h
            val rowBase = y * w
            for (x in 0 until w) {
                val nx = (x + 0.5f) / w
                val u = ((nx - adj.startX) * ax + (ny - adj.startY) * ay) / lenSq
                val m = ((0.5f + ramp / 2f - u) / ramp).coerceIn(0f, 1f)
                mask[rowBase + x] = m * m * (3f - 2f * m)
            }
        }
    }

    /**
     * Radial gradient mask: q is the pixel's elliptical
     * distance from the center (1 on the ellipse edge). The
     * mask is 1 well inside and 0 well outside, crossing 0.5
     * exactly at q = 1, over a band around the edge whose
     * width grows with feather. [LocalAdjustment.invert]
     * flips the result so the outside is adjusted instead.
     */
    private fun buildRadialMask(
        adj: LocalAdjustment,
        w: Int,
        h: Int,
        mask: FloatArray
    ) {
        val rx = maxOf(adj.radiusX, 0.01f)
        val ry = maxOf(adj.radiusY, 0.01f)
        val band = 0.05f + (adj.feather / 100f).coerceIn(0f, 1f) * 0.6f
        for (y in 0 until h) {
            val ny = (y + 0.5f) / h
            val dy = (ny - adj.centerY) / ry
            val rowBase = y * w
            for (x in 0 until w) {
                val nx = (x + 0.5f) / w
                val dx = (nx - adj.centerX) / rx
                val q = sqrt(dx * dx + dy * dy)
                val m = ((1f + band - q) / (2f * band)).coerceIn(0f, 1f)
                val smooth = m * m * (3f - 2f * m)
                mask[rowBase + x] = if (adj.invert) 1f - smooth else smooth
            }
        }
    }

    /**
     * Runs one adjustment over [src]: builds its mask, applies
     * its six values to every pixel with mask > 0 and blends.
     * The per-pixel math mirrors ImageProcessor.apply's chain
     * restricted to the six values a local adjustment carries
     * (white balance from temperature, exposure, shadows /
     * highlights, contrast, saturation - the levels, tone
     * curve and vibrance stages are neutral for these six, so
     * omitting them is exact, not an approximation), using the
     * same linearization / encode LUTs, so a local adjustment
     * and the same global edit agree.
     */
    private fun applyOne(
        src: Bitmap,
        adj: LocalAdjustment,
        active: (() -> Boolean)? = null
    ): Bitmap {
        val w = src.width
        val h = src.height
        val mask = buildMask(adj, w, h)
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val v = adj.values

        val linearLut = FloatArray(256) { i ->
            (i / 255.0).pow(2.2).toFloat()
        }
        val encodeLut = IntArray(4096) { i ->
            ((i / 4095.0).pow(1.0 / 2.2) * 255.0).roundToInt()
                .coerceIn(0, 255)
        }
        fun encode(x: Double): Int {
            val idx = (x.coerceIn(0.0, 1.0) * 4095.0).roundToInt()
            return encodeLut[idx]
        }

        val math = LocalMath(v)

        // Per-pixel body factored into a range for the
        // shared parallel runner (v0.16); pixels are
        // independent (the mask is read-only).
        val processRange = { from: Int, until: Int ->
            val rgb = DoubleArray(3)
            for (i in from until until) {
                // Cooperative cancellation (v0.15).
                if (active != null && (i and 0xFFFF) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val m = mask[i]
                if (m <= 0f) continue
                val px = pixels[i]
                val a = (px shr 24) and 0xFF
                val baseR = (px shr 16) and 0xFF
                val baseG = (px shr 8) and 0xFF
                val baseB = px and 0xFF

                rgb[0] = linearLut[baseR].toDouble()
                rgb[1] = linearLut[baseG].toDouble()
                rgb[2] = linearLut[baseB].toDouble()
                math.adjust(rgb)

                val adjR = encode(rgb[0])
                val adjG = encode(rgb[1])
                val adjB = encode(rgb[2])
                val md = m.toDouble()
                val outR = (baseR + md * (adjR - baseR)).roundToInt()
                    .coerceIn(0, 255)
                val outG = (baseG + md * (adjG - baseG)).roundToInt()
                    .coerceIn(0, 255)
                val outB = (baseB + md * (adjB - baseB)).roundToInt()
                    .coerceIn(0, 255)
                pixels[i] = (a shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }
        ParallelRunner.runRanges(pixels.size, processRange)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * 16-bit counterpart of [apply] for the high-bit-depth export
     * (v0.18): the same masks (rebuilt at this size from the
     * normalized geometry) and the same LocalMath formulas, with
     * exact linearization, a direct gamma encode and the blend
     * done on 16-bit values. Works IN PLACE on [src] and returns
     * it.
     */
    fun apply16(
        src: Image16,
        adjustments: List<LocalAdjustment>,
        active: (() -> Boolean)? = null
    ): Image16 {
        for (adj in adjustments) {
            if (!adj.isEffective()) continue
            applyOne16(src, adj, active)
        }
        return src
    }

    private fun applyOne16(
        img: Image16,
        adj: LocalAdjustment,
        active: (() -> Boolean)?
    ) {
        val w = img.width
        val h = img.height
        val mask = buildMask(adj, w, h)
        val data = img.data
        val linear16 = ImageProcessor.linear16Lut()
        val inv = 1.0 / 2.2
        val math = LocalMath(adj.values)
        ParallelRunner.runRanges(w * h) { from, until ->
            val rgb = DoubleArray(3)
            for (i in from until until) {
                if (active != null && (i and 0xFFFF) == 0 && !active()) {
                    throw CancellationException("edit superseded")
                }
                val m = mask[i]
                if (m <= 0f) continue
                val d = i * 3
                val baseR = data[d].toInt() and 0xFFFF
                val baseG = data[d + 1].toInt() and 0xFFFF
                val baseB = data[d + 2].toInt() and 0xFFFF
                rgb[0] = linear16[baseR]
                rgb[1] = linear16[baseG]
                rgb[2] = linear16[baseB]
                math.adjust(rgb)
                val adjR = rgb[0].coerceIn(0.0, 1.0).pow(inv) * 65535.0
                val adjG = rgb[1].coerceIn(0.0, 1.0).pow(inv) * 65535.0
                val adjB = rgb[2].coerceIn(0.0, 1.0).pow(inv) * 65535.0
                val md = m.toDouble()
                data[d] = (baseR + md * (adjR - baseR)).roundToInt()
                    .coerceIn(0, 65535).toShort()
                data[d + 1] = (baseG + md * (adjG - baseG)).roundToInt()
                    .coerceIn(0, 65535).toShort()
                data[d + 2] = (baseB + md * (adjB - baseB)).roundToInt()
                    .coerceIn(0, 65535).toShort()
            }
        }
    }

    /**
     * The six-value pixel math of a local adjustment, on linear
     * RGB in place (moved out of applyOne in v0.18 so the 8-bit
     * and 16-bit paths share it). It mirrors ImageProcessor's
     * chain restricted to the six values a local adjustment
     * carries: white balance from temperature, exposure,
     * shadows / highlights, contrast, saturation.
     */
    private class LocalMath(v: LocalAdjustmentValues) {
        private val tempR: Double
        private val tempB: Double
        private val exposureMul = 2.0.pow(v.exposure.toDouble())
        private val shadowAmt = v.shadows / 100.0 * 0.35
        private val highlightAmt = v.highlights / 100.0 * 0.35
        private val contrastFactor = 1.0 + v.contrast / 100.0 * 0.7
        private val contrastPivot = 0.18
        private val satAmount = 1.0 + v.saturation / 100.0

        init {
            val tempT = v.temperature / 100.0
            tempR = 1.6.pow(tempT)
            tempB = 0.55.pow(tempT)
        }

        fun adjust(rgb: DoubleArray) {
            var r = rgb[0]
            var g = rgb[1]
            var b = rgb[2]

            // White balance (temperature only; a local
            // adjustment has no tint slider).
            r *= tempR
            b *= tempB

            // Exposure.
            r *= exposureMul
            g *= exposureMul
            b *= exposureMul

            // Shadows / highlights, weighted by luminance -
            // the same formula as ImageProcessor.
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

            // Saturation.
            val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            rgb[0] = lum + (r - lum) * satAmount
            rgb[1] = lum + (g - lum) * satAmount
            rgb[2] = lum + (b - lum) * satAmount
        }
    }
}
