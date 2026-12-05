package com.amano.rawlab

import android.graphics.Bitmap
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A 16-bit-per-channel RGB image for the high-bit-depth export
 * path (v0.18).
 *
 * The preview pipeline works on ARGB_8888 bitmaps, which round
 * every stage's output to 256 levels per channel. That is fine on
 * screen, but an export that wants to keep the RAW file's tonal
 * precision (16-bit PNG) needs every stage to carry more levels.
 * This class is that carrier: the export path develops the RAW
 * straight into an Image16 and runs the *16 variants of every
 * processor on it, so nothing is rounded to 8 bits on the way.
 *
 * Encoding: [data] holds R, G, B interleaved (3 values per pixel,
 * row-major, no alpha), each an UNSIGNED 16-bit value stored in a
 * Short - read with `toInt() and 0xFFFF`. The values use the same
 * gamma-2.2 encoding as the 8-bit pipeline, with 65535 standing
 * for 255: an 8-bit value v corresponds exactly to v * 257, so
 * the formulas of both pipelines line up one to one.
 *
 * Memory: 6 bytes per pixel (72 MB for a 12 MP photo), roughly
 * 1.5x an ARGB_8888 bitmap, and it lives on the Java heap
 * (RawLab runs with largeHeap). The export path consumes each
 * stage's input, so at most two images are alive at once.
 */
class Image16(
    val width: Int,
    val height: Int,
    val data: ShortArray = ShortArray(width * height * 3)
) {
    init {
        require(width > 0 && height > 0) { "empty image" }
        require(data.size == width * height * 3) { "data size mismatch" }
    }

    /** Channel [c] (0 = R, 1 = G, 2 = B) of pixel [i], 0..65535. */
    fun channel(i: Int, c: Int): Int = data[i * 3 + c].toInt() and 0xFFFF

    /**
     * Converts back to an ARGB_8888 bitmap (each value rounded to
     * the nearest 8-bit level). Used by the fallback and tests;
     * the 16-bit export itself never goes through a Bitmap.
     */
    fun toBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val bandRows = 256
        val row = IntArray(width * minOf(bandRows, height))
        var y0 = 0
        while (y0 < height) {
            val rows = minOf(bandRows, height - y0)
            for (yy in 0 until rows) {
                for (x in 0 until width) {
                    val s = ((y0 + yy) * width + x) * 3
                    val r = to8(data[s].toInt() and 0xFFFF)
                    val g = to8(data[s + 1].toInt() and 0xFFFF)
                    val b = to8(data[s + 2].toInt() and 0xFFFF)
                    row[yy * width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            bmp.setPixels(row, 0, width, 0, y0, width, rows)
            y0 += rows
        }
        return bmp
    }

    /** Copy of the [w] x [h] rectangle at ([left], [top]). */
    fun cropped(left: Int, top: Int, w: Int, h: Int): Image16 {
        require(left >= 0 && top >= 0 && w > 0 && h > 0 &&
            left + w <= width && top + h <= height) { "crop out of bounds" }
        if (left == 0 && top == 0 && w == width && h == height) return this
        val out = Image16(w, h)
        for (y in 0 until h) {
            System.arraycopy(
                data, ((top + y) * width + left) * 3,
                out.data, y * w * 3, w * 3
            )
        }
        return out
    }

    /**
     * Applies an EXIF / TIFF orientation value (1-8), with the
     * same transforms DngParser.applyOrientation builds from
     * Matrix rotations and flips, so a 16-bit export comes out
     * with exactly the framing of the 8-bit one. 1 and
     * out-of-range values return this image itself.
     */
    fun oriented(orientation: Int): Image16 {
        return when (orientation) {
            2 -> axisTransform(-1, 0, 0, 1)
            3 -> axisTransform(-1, 0, 0, -1)
            4 -> axisTransform(1, 0, 0, -1)
            5 -> axisTransform(0, 1, 1, 0)
            6 -> axisTransform(0, -1, 1, 0)
            7 -> axisTransform(0, -1, -1, 0)
            8 -> axisTransform(0, 1, -1, 0)
            else -> this
        }
    }

    /**
     * Rotation by a multiple of 90 degrees, clockwise for a
     * positive angle - the direction of Matrix.postRotate on a
     * y-down bitmap, as ImageProcessor's geometry step uses it.
     */
    fun rotated(degrees: Int): Image16 {
        return when (((degrees % 360) + 360) % 360) {
            90 -> axisTransform(0, -1, 1, 0)
            180 -> axisTransform(-1, 0, 0, -1)
            270 -> axisTransform(0, 1, -1, 0)
            else -> this
        }
    }

    /**
     * Applies the 2x2 matrix [m00 m01; m10 m11] (entries -1, 0
     * or 1, a rotation by a multiple of 90 degrees and / or a
     * flip) to pixel coordinates and shifts the result back into
     * positive space, like Bitmap.createBitmap with a Matrix.
     * Every destination pixel center is mapped back through the
     * inverse (the transpose, as the matrix is orthogonal) onto
     * a source pixel center, so the result is an exact pixel
     * permutation with no resampling.
     */
    private fun axisTransform(m00: Int, m01: Int, m10: Int, m11: Int): Image16 {
        val swap = m00 == 0
        val ow = if (swap) height else width
        val oh = if (swap) width else height
        // Bounding box of the transformed image rectangle.
        val xs = intArrayOf(0, m00 * width, m01 * height, m00 * width + m01 * height)
        val ys = intArrayOf(0, m10 * width, m11 * height, m10 * width + m11 * height)
        val minX = xs.min()
        val minY = ys.min()
        val out = Image16(ow, oh)
        val src = data
        val dst = out.data
        ParallelRunner.runRanges(oh, 64) { y0, y1 ->
            for (oy in y0 until y1) {
                val dy = oy + 0.5 + minY
                for (ox in 0 until ow) {
                    val dx = ox + 0.5 + minX
                    // Inverse of an orthogonal matrix = transpose.
                    val sx = floor(m00 * dx + m10 * dy).toInt().coerceIn(0, width - 1)
                    val sy = floor(m01 * dx + m11 * dy).toInt().coerceIn(0, height - 1)
                    val s = (sy * width + sx) * 3
                    val d = (oy * ow + ox) * 3
                    dst[d] = src[s]
                    dst[d + 1] = src[s + 1]
                    dst[d + 2] = src[s + 2]
                }
            }
        }
        return out
    }

    /**
     * Downscales so the longer side is at most [maxDim], with the
     * same output size rule as ImageProcessor.downscaleTo
     * (truncated scale). Uses an exact area average (every source
     * pixel contributes by the fraction of it that falls inside
     * the output pixel), which does not alias at large reduction
     * factors. Returns this image when it already fits.
     */
    fun downscaledTo(maxDim: Int): Image16 {
        val longest = maxOf(width, height)
        if (longest <= maxDim) return this
        val scale = maxDim.toDouble() / longest.toDouble()
        val nw = (width * scale).toInt().coerceAtLeast(1)
        val nh = (height * scale).toInt().coerceAtLeast(1)
        val hw = areaWeights(width, nw)
        val vw = areaWeights(height, nh)
        val out = Image16(nw, nh)
        ParallelRunner.runRanges(nh, 16) { y0, y1 ->
            val acc = DoubleArray(nw * 3)
            val rowBuf = DoubleArray(nw * 3)
            for (oy in y0 until y1) {
                acc.fill(0.0)
                val vStart = vw.start[oy]
                for (k in 0 until vw.count[oy]) {
                    val sy = vStart + k
                    val wy = vw.weights[vw.offset[oy] + k]
                    horizontalRow(sy, hw, rowBuf)
                    for (j in acc.indices) acc[j] += rowBuf[j] * wy
                }
                val dBase = oy * nw * 3
                for (j in acc.indices) {
                    out.data[dBase + j] = acc[j].roundToInt().coerceIn(0, 65535).toShort()
                }
            }
        }
        return out
    }

    /** Area-resamples source row [sy] horizontally into [dst]. */
    private fun horizontalRow(sy: Int, hw: AreaWeights, dst: DoubleArray) {
        val nw = hw.start.size
        val rowBase = sy * width * 3
        for (ox in 0 until nw) {
            var r = 0.0
            var g = 0.0
            var b = 0.0
            val start = hw.start[ox]
            val off = hw.offset[ox]
            for (k in 0 until hw.count[ox]) {
                val s = rowBase + (start + k) * 3
                val wx = hw.weights[off + k]
                r += (data[s].toInt() and 0xFFFF) * wx
                g += (data[s + 1].toInt() and 0xFFFF) * wx
                b += (data[s + 2].toInt() and 0xFFFF) * wx
            }
            dst[ox * 3] = r
            dst[ox * 3 + 1] = g
            dst[ox * 3 + 2] = b
        }
    }

    /**
     * Per-output-pixel source ranges and normalized overlap
     * weights for an area-average resize from [srcLen] to
     * [dstLen] samples.
     */
    private class AreaWeights(
        val start: IntArray,
        val count: IntArray,
        val offset: IntArray,
        val weights: DoubleArray
    )

    private fun areaWeights(srcLen: Int, dstLen: Int): AreaWeights {
        val step = srcLen.toDouble() / dstLen.toDouble()
        val start = IntArray(dstLen)
        val count = IntArray(dstLen)
        val offset = IntArray(dstLen)
        val list = ArrayList<Double>(dstLen * (step.toInt() + 2))
        for (o in 0 until dstLen) {
            val left = o * step
            val right = minOf(srcLen.toDouble(), (o + 1) * step)
            val first = floor(left).toInt().coerceIn(0, srcLen - 1)
            var last = (kotlin.math.ceil(right).toInt() - 1).coerceIn(first, srcLen - 1)
            start[o] = first
            offset[o] = list.size
            var total = 0.0
            val local = ArrayList<Double>()
            for (s in first..last) {
                val ov = minOf(right, s + 1.0) - maxOf(left, s.toDouble())
                local.add(if (ov > 0.0) ov else 0.0)
                total += if (ov > 0.0) ov else 0.0
            }
            if (total <= 0.0) {
                local.clear()
                local.add(1.0)
                total = 1.0
                last = first
            }
            for (v in local) list.add(v / total)
            count[o] = last - first + 1
        }
        return AreaWeights(start, count, offset, list.toDoubleArray())
    }

    companion object {
        const val MAX = 65535

        /** 16-bit value -> nearest 8-bit value. */
        fun to8(v: Int): Int = ((v + 128) / 257).coerceIn(0, 255)

        /**
         * Expands an 8-bit bitmap to 16 bits (v * 257, so 255 maps
         * to 65535 exactly). The source keeps only its 256 levels,
         * of course; the gain comes from the later stages no longer
         * rounding to 8 bits after every step.
         */
        fun fromBitmap(src: Bitmap): Image16 {
            val w = src.width
            val h = src.height
            val out = Image16(w, h)
            val bandRows = 256
            val row = IntArray(w * minOf(bandRows, h))
            var y0 = 0
            while (y0 < h) {
                val rows = minOf(bandRows, h - y0)
                src.getPixels(row, 0, w, 0, y0, w, rows)
                for (i in 0 until w * rows) {
                    val px = row[i]
                    val d = (y0 * w + i) * 3
                    out.data[d] = (((px shr 16) and 0xFF) * 257).toShort()
                    out.data[d + 1] = (((px shr 8) and 0xFF) * 257).toShort()
                    out.data[d + 2] = ((px and 0xFF) * 257).toShort()
                }
                y0 += rows
            }
            return out
        }
    }
}
