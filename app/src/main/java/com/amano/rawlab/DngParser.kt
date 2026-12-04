package com.amano.rawlab

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure-Kotlin minimal DNG (TIFF) parser and simple developer.
 *
 * Scope:
 * - TIFF header, both byte orders (II / MM)
 * - Enumerates IFD0, SubIFDs and the Exif IFD pointer chain
 * - Reads Make / Model, image size, compression, CFA pattern,
 *   BlackLevel / WhiteLevel, AsShotNeutral and Orientation (tag 274),
 *   plus the v0.5 colour tags: ColorMatrix1 / 2 (50721 / 50722),
 *   CalibrationIlluminant1 / 2 (50778 / 50779) and
 *   AsShotWhitePoint (50736)
 * - Extracts the largest embedded JPEG preview
 * - Develops only uncompressed (Compression = 1) RAW data. Full
 *   resolution uses a simple bilinear demosaic; when the output has
 *   to be downscaled (stride >= 2) it uses per-CFA-channel block
 *   binning instead, because sampling a strided grid as if it were
 *   a Bayer grid destroys the colours. Anything else returns null
 *   so the caller can fall back to the embedded preview and say so.
 * - When the file carries ColorMatrix1 / 2, the developed pixels
 *   are converted from camera RGB to sRGB with the interpolated
 *   matrix (see colorConversionMatrix) unless the caller opts out
 *   with useColorMatrix = false.
 */
data class DngInfo(
    val make: String,
    val model: String,
    val width: Int,
    val height: Int,
    val compression: Int,
    val bitsPerSample: Int,
    val cfaPattern: IntArray,
    val blackLevel: Float,
    val whiteLevel: Float,
    val asShotNeutral: FloatArray?,
    val stripOffsets: LongArray,
    val stripByteCounts: LongArray,
    val rowsPerStrip: Int,
    val previewOffset: Long,
    val previewLength: Long,
    val ifdCount: Int,
    val orientation: Int = 1,
    // Colour conversion tags (v0.5). colorMatrix1 / 2 are the
    // 3x3 XYZ -> camera matrices (row-major, 9 values) stored as
    // SRATIONAL; null when the file does not carry them.
    val colorMatrix1: DoubleArray? = null,
    val colorMatrix2: DoubleArray? = null,
    // Standard EXIF light source values (21 = D65, 17 = Std A
    // for the Xperia sample); 0 when absent.
    val calibrationIlluminant1: Int = 0,
    val calibrationIlluminant2: Int = 0,
    // AsShotWhitePoint xy chromaticity (2 values), when present.
    val asShotWhitePoint: DoubleArray? = null
) {
    val isUncompressedRaw: Boolean
        get() = compression == 1 && stripOffsets.isNotEmpty() && width > 0 && height > 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DngInfo) return false
        return make == other.make && model == other.model &&
            width == other.width && height == other.height
    }

    override fun hashCode(): Int {
        var r = make.hashCode()
        r = 31 * r + model.hashCode()
        r = 31 * r + width
        r = 31 * r + height
        return r
    }
}

private class TiffReader(private val bytes: ByteArray, val littleEndian: Boolean) {
    val size: Int
        get() = bytes.size

    fun u8(offset: Int): Int {
        if (offset < 0 || offset >= bytes.size) return 0
        return bytes[offset].toInt() and 0xFF
    }

    fun u16(offset: Int): Int {
        return if (littleEndian) {
            u8(offset) or (u8(offset + 1) shl 8)
        } else {
            (u8(offset) shl 8) or u8(offset + 1)
        }
    }

    fun u32(offset: Int): Long {
        return if (littleEndian) {
            u8(offset).toLong() or (u8(offset + 1).toLong() shl 8) or
                (u8(offset + 2).toLong() shl 16) or (u8(offset + 3).toLong() shl 24)
        } else {
            (u8(offset).toLong() shl 24) or (u8(offset + 1).toLong() shl 16) or
                (u8(offset + 2).toLong() shl 8) or u8(offset + 3).toLong()
        }
    }

    fun i32(offset: Int): Int = u32(offset).toInt()
}

private data class IfdEntry(
    val tag: Int,
    val type: Int,
    val count: Long,
    val valuePos: Int,
    val dataPos: Int
)

private fun typeSize(type: Int): Int {
    return when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 1
    }
}

private class IfdData(val entries: Map<Int, IfdEntry>, val nextIfdOffset: Long)

object DngParser {

    fun isTiff(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val little = bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 42.toByte() && bytes[3] == 0.toByte()
        val big = bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() &&
            bytes[2] == 0.toByte() && bytes[3] == 42.toByte()
        return little || big
    }

    private fun readIfd(reader: TiffReader, offset: Long): IfdData? {
        if (offset <= 0 || offset + 2 > reader.size) return null
        val base = offset.toInt()
        val count = reader.u16(base)
        val entries = HashMap<Int, IfdEntry>()
        var pos = base + 2
        for (i in 0 until count) {
            if (pos + 12 > reader.size) break
            val tag = reader.u16(pos)
            val type = reader.u16(pos + 2)
            val cnt = reader.u32(pos + 4)
            val totalBytes = cnt * typeSize(type).toLong()
            val dataPos = if (totalBytes <= 4) pos + 8 else reader.u32(pos + 8).toInt()
            entries[tag] = IfdEntry(tag, type, cnt, pos + 8, dataPos)
            pos += 12
        }
        val next = if (pos + 4 <= reader.size) reader.u32(pos) else 0L
        return IfdData(entries, next)
    }

    private fun entryLongs(reader: TiffReader, e: IfdEntry): LongArray {
        val out = LongArray(e.count.toInt().coerceAtMost(100000))
        for (i in out.indices) {
            out[i] = when (e.type) {
                1, 6, 7 -> reader.u8(e.dataPos + i).toLong()
                3 -> reader.u16(e.dataPos + i * 2).toLong()
                8 -> reader.u16(e.dataPos + i * 2).toLong()
                4 -> reader.u32(e.dataPos + i * 4)
                9 -> reader.i32(e.dataPos + i * 4).toLong()
                else -> 0L
            }
        }
        return out
    }

    private fun entryDoubles(reader: TiffReader, e: IfdEntry): DoubleArray {
        val out = DoubleArray(e.count.toInt().coerceAtMost(100000))
        for (i in out.indices) {
            out[i] = when (e.type) {
                1, 6, 7 -> reader.u8(e.dataPos + i).toDouble()
                3 -> reader.u16(e.dataPos + i * 2).toDouble()
                4 -> reader.u32(e.dataPos + i * 4).toDouble()
                9 -> reader.i32(e.dataPos + i * 4).toDouble()
                5 -> {
                    val num = reader.u32(e.dataPos + i * 8)
                    val den = reader.u32(e.dataPos + i * 8 + 4)
                    if (den == 0L) 0.0 else num.toDouble() / den.toDouble()
                }
                10 -> {
                    val num = reader.i32(e.dataPos + i * 8)
                    val den = reader.i32(e.dataPos + i * 8 + 4)
                    if (den == 0) 0.0 else num.toDouble() / den.toDouble()
                }
                else -> 0.0
            }
        }
        return out
    }

    private fun entryString(reader: TiffReader, bytes: ByteArray, e: IfdEntry): String {
        val n = e.count.toInt().coerceAtMost(256)
        if (n <= 0 || e.dataPos < 0 || e.dataPos >= bytes.size) return ""
        val sb = StringBuilder()
        for (i in 0 until n) {
            val c = reader.u8(e.dataPos + i)
            if (c == 0) break
            sb.append(c.toChar())
        }
        return sb.toString().trim()
    }

    private fun entryBytes(reader: TiffReader, e: IfdEntry): IntArray {
        val n = e.count.toInt().coerceAtMost(64)
        val out = IntArray(n)
        for (i in 0 until n) out[i] = reader.u8(e.dataPos + i)
        return out
    }

    fun parse(bytes: ByteArray): DngInfo? {
        if (!isTiff(bytes)) return null
        val little = bytes[0] == 'I'.code.toByte()
        val reader = TiffReader(bytes, little)
        val firstIfd = reader.u32(4)
        if (firstIfd <= 0) return null

        var make = ""
        var model = ""
        var orientation = 1
        var orientationFound = false
        var ifdCount = 0
        var bestRaw: DngInfo? = null
        var bestArea = -1L
        var previewOffset = -1L
        var previewLength = 0L

        val queue = ArrayDeque<Long>()
        val visited = HashSet<Long>()
        queue.add(firstIfd)
        while (queue.isNotEmpty()) {
            val off = queue.removeFirst()
            if (off <= 0 || !visited.add(off)) continue
            val ifd = readIfd(reader, off) ?: continue
            ifdCount++
            if (ifd.nextIfdOffset > 0) queue.add(ifd.nextIfdOffset)
            val ent = ifd.entries

            ent[330]?.let { queue.addAll(entryLongs(reader, it).toList()) }
            ent[34665]?.let {
                val v = entryLongs(reader, it)
                if (v.isNotEmpty()) queue.add(v[0])
            }

            if (make.isEmpty()) ent[271]?.let { make = entryString(reader, bytes, it) }
            if (model.isEmpty()) ent[272]?.let { model = entryString(reader, bytes, it) }
            // Orientation (tag 274). IFD0 is visited first, so the first
            // value found is the file-level orientation; later IFDs of
            // the same file carry the same value in practice.
            if (!orientationFound) {
                ent[274]?.let {
                    val v = entryLongs(reader, it).firstOrNull()?.toInt()
                    if (v != null && v in 1..8) {
                        orientation = v
                        orientationFound = true
                    }
                }
            }

            // Embedded JPEG preview via JPEGInterchangeFormat tags.
            val pOff = ent[513]?.let { entryLongs(reader, it).firstOrNull() }
            val pLen = ent[514]?.let { entryLongs(reader, it).firstOrNull() }
            if (pOff != null && pLen != null && pLen > previewLength && pOff + pLen <= bytes.size) {
                previewOffset = pOff
                previewLength = pLen
            }

            val w = ent[256]?.let { entryLongs(reader, it).firstOrNull()?.toInt() } ?: 0
            val h = ent[257]?.let { entryLongs(reader, it).firstOrNull()?.toInt() } ?: 0
            val comp = ent[259]?.let { entryLongs(reader, it).firstOrNull()?.toInt() } ?: -1
            val strips = ent[273]?.let { entryLongs(reader, it) } ?: LongArray(0)
            val stripCounts = ent[279]?.let { entryLongs(reader, it) } ?: LongArray(0)

            // JPEG-compressed strips in a sub-IFD are usually the preview.
            if (comp == 7 && strips.isNotEmpty() && stripCounts.isNotEmpty()) {
                var total = 0L
                for (c in stripCounts) total += c
                if (total > previewLength && strips[0] + total <= bytes.size) {
                    previewOffset = strips[0]
                    previewLength = total
                }
            }

            if (w > 0 && h > 0 && strips.isNotEmpty()) {
                val area = w.toLong() * h.toLong()
                if (area > bestArea) {
                    bestArea = area
                    val bits = ent[258]?.let { entryLongs(reader, it).firstOrNull()?.toInt() } ?: 16
                    val rps = ent[278]?.let { entryLongs(reader, it).firstOrNull()?.toInt() } ?: h
                    val pattern = ent[33422]?.let { entryBytes(reader, it) }
                        ?: intArrayOf(0, 1, 1, 2)
                    val black = ent[50714]?.let {
                        val d = entryDoubles(reader, it)
                        if (d.isEmpty()) 0.0 else d.average()
                    } ?: 0.0
                    val white = ent[50717]?.let {
                        entryLongs(reader, it).firstOrNull()?.toDouble()
                    } ?: ((1 shl bits) - 1).toDouble()
                    val neutral = ent[50728]?.let {
                        val d = entryDoubles(reader, it)
                        if (d.size >= 3) {
                            floatArrayOf(d[0].toFloat(), d[1].toFloat(), d[2].toFloat())
                        } else {
                            null
                        }
                    }
                    // Colour conversion tags (v0.5), stored in the
                    // same IFD as the RAW data in practice.
                    val cm1 = ent[50721]?.let {
                        val d = entryDoubles(reader, it)
                        if (d.size >= 9) d.copyOf(9) else null
                    }
                    val cm2 = ent[50722]?.let {
                        val d = entryDoubles(reader, it)
                        if (d.size >= 9) d.copyOf(9) else null
                    }
                    val ill1 = ent[50778]?.let {
                        entryLongs(reader, it).firstOrNull()?.toInt()
                    } ?: 0
                    val ill2 = ent[50779]?.let {
                        entryLongs(reader, it).firstOrNull()?.toInt()
                    } ?: 0
                    val whitePoint = ent[50736]?.let {
                        val d = entryDoubles(reader, it)
                        if (d.size >= 2) d.copyOf(2) else null
                    }
                    bestRaw = DngInfo(
                        make = make,
                        model = model,
                        width = w,
                        height = h,
                        compression = comp,
                        bitsPerSample = bits,
                        cfaPattern = pattern,
                        blackLevel = black.toFloat(),
                        whiteLevel = white.toFloat(),
                        asShotNeutral = neutral,
                        stripOffsets = strips,
                        stripByteCounts = stripCounts,
                        rowsPerStrip = if (rps > 0) rps else h,
                        previewOffset = -1L,
                        previewLength = 0L,
                        ifdCount = 0,
                        colorMatrix1 = cm1,
                        colorMatrix2 = cm2,
                        calibrationIlluminant1 = ill1,
                        calibrationIlluminant2 = ill2,
                        asShotWhitePoint = whitePoint
                    )
                }
            }
        }

        val base = bestRaw ?: DngInfo(
            make = make,
            model = model,
            width = 0,
            height = 0,
            compression = -1,
            bitsPerSample = 0,
            cfaPattern = intArrayOf(0, 1, 1, 2),
            blackLevel = 0f,
            whiteLevel = 65535f,
            asShotNeutral = null,
            stripOffsets = LongArray(0),
            stripByteCounts = LongArray(0),
            rowsPerStrip = 0,
            previewOffset = -1L,
            previewLength = 0L,
            ifdCount = 0
        )
        return base.copy(
            make = make,
            model = model,
            previewOffset = previewOffset,
            previewLength = previewLength,
            ifdCount = ifdCount,
            orientation = orientation
        )
    }

    fun extractLargestPreview(bytes: ByteArray, info: DngInfo): ByteArray? {
        if (info.previewOffset < 0 || info.previewLength <= 0) return null
        val start = info.previewOffset.toInt()
        val len = info.previewLength.toInt()
        if (start < 0 || start + len > bytes.size) return null
        return bytes.copyOfRange(start, start + len)
    }

    // ---- 3x3 matrix helpers (row-major DoubleArray(9)) ----

    private fun invert3x3(m: DoubleArray): DoubleArray? {
        val a = m[0]
        val b = m[1]
        val c = m[2]
        val d = m[3]
        val e = m[4]
        val f = m[5]
        val g = m[6]
        val h = m[7]
        val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (abs(det) < 1e-12) return null
        val s = 1.0 / det
        return doubleArrayOf(
            (e * i - f * h) * s, (c * h - b * i) * s, (b * f - c * e) * s,
            (f * g - d * i) * s, (a * i - c * g) * s, (c * d - a * f) * s,
            (d * h - e * g) * s, (b * g - a * h) * s, (a * e - b * d) * s
        )
    }

    private fun matMul3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                out[row * 3 + col] =
                    a[row * 3] * b[col] + a[row * 3 + 1] * b[3 + col] +
                    a[row * 3 + 2] * b[6 + col]
            }
        }
        return out
    }

    private fun matVec3(m: DoubleArray, v: DoubleArray): DoubleArray {
        return doubleArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
        )
    }

    // Planckian locus anchors in CIE 1931 xy, 2856K (illuminant
    // A) up to 6500K, used as the reference curve when a file has
    // no AsShotWhitePoint of its own.
    private val locusX = doubleArrayOf(
        0.44757, 0.43692, 0.40536, 0.38052, 0.35936,
        0.34466, 0.33245, 0.32211, 0.31348
    )
    private val locusY = doubleArrayOf(
        0.40745, 0.40405, 0.39071, 0.37681, 0.36107,
        0.35536, 0.34109, 0.33172, 0.32363
    )

    /** Distance from (x, y) to the Planckian locus polyline or D65. */
    private fun locusDistance(x: Double, y: Double): Double {
        var best = sqrt(
            (x - 0.31271) * (x - 0.31271) + (y - 0.32902) * (y - 0.32902)
        )
        for (i in 0 until locusX.size - 1) {
            val ax = locusX[i]
            val ay = locusY[i]
            val bx = locusX[i + 1]
            val by = locusY[i + 1]
            val abx = bx - ax
            val aby = by - ay
            val lenSq = abx * abx + aby * aby
            val t = if (lenSq > 0.0) {
                (((x - ax) * abx + (y - ay) * aby) / lenSq).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val dx = x - (ax + t * abx)
            val dy = y - (ay + t * aby)
            val d = sqrt(dx * dx + dy * dy)
            if (d < best) best = d
        }
        return best
    }

    /**
     * Builds the combined colour conversion for a DNG: a row-major
     * 3x3 matrix that maps white-balanced linear camera RGB to
     * linear sRGB, or null when the file lacks the tags (or they
     * fail the sanity checks), in which case callers keep the
     * historical behaviour of treating camera RGB as sRGB.
     *
     * Steps:
     * 1. Interpolate the two calibration matrices,
     *    CM(t) = (1 - t) * CM2 + t * CM1. The scene white implied
     *    by a candidate t is inv(CM(t)) * AsShotNeutral; t is the
     *    value (coarse search in 0.05 steps, then two refinement
     *    rounds) whose white chromaticity comes closest to the
     *    Planckian locus / D65 - or to the file's own
     *    AsShotWhitePoint xy when it has one.
     * 2. XYZ = inv(CM(t)) applied to the UNBALANCED camera RGB.
     *    ColorMatrix maps XYZ to camera RGB before white balance,
     *    so for the white-balanced pixels the developers produce,
     *    the neutral has to be folded back in: the combined
     *    matrix is XYZtoSRGB * Bradford * inv(CM(t)) *
     *    diag(AsShotNeutral). (Applying inv(CM) directly to the
     *    balanced values was verified numerically to give a
     *    strong blue cast on the Xperia sample.)
     * 3. Bradford adaptation from the scene white (the XYZ from
     *    step 2 applied to AsShotNeutral) to D65, then the
     *    standard XYZ -> sRGB matrix.
     * The result is normalised so a neutral (1, 1, 1) maps to
     * (1, 1, 1): before normalising, the three row sums (the
     * image of the neutral) must form a near-equal gray, which
     * doubles as a sanity check on the whole chain.
     */
    fun colorConversionMatrix(info: DngInfo): DoubleArray? {
        val cm1 = info.colorMatrix1 ?: return null
        val cm2 = info.colorMatrix2 ?: return null
        val neutralF = info.asShotNeutral ?: return null
        if (cm1.size < 9 || cm2.size < 9) return null
        val neutral = DoubleArray(3) { neutralF[it].toDouble() }
        if (neutral[0] <= 0.0 || neutral[1] <= 0.0 || neutral[2] <= 0.0) {
            return null
        }
        val wp = info.asShotWhitePoint
        val wpRef = if (wp != null && wp.size >= 2 && wp[1] > 0.0) wp else null

        fun whiteXy(t: Double): DoubleArray? {
            val cm = DoubleArray(9) { i -> (1.0 - t) * cm2[i] + t * cm1[i] }
            val inv = invert3x3(cm) ?: return null
            val w = matVec3(inv, neutral)
            val s = w[0] + w[1] + w[2]
            if (s <= 0.0) return null
            return doubleArrayOf(w[0] / s, w[1] / s)
        }

        fun distanceFor(t: Double): Double {
            val xy = whiteXy(t) ?: return Double.MAX_VALUE
            return if (wpRef != null) {
                val dx = xy[0] - wpRef[0]
                val dy = xy[1] - wpRef[1]
                sqrt(dx * dx + dy * dy)
            } else {
                locusDistance(xy[0], xy[1])
            }
        }

        var bestT = -1.0
        var bestD = Double.MAX_VALUE
        var scanT = 0.0
        while (scanT <= 1.0001) {
            val d = distanceFor(scanT.coerceIn(0.0, 1.0))
            if (d < bestD) {
                bestD = d
                bestT = scanT.coerceIn(0.0, 1.0)
            }
            scanT += 0.05
        }
        if (bestT < 0.0) return null
        var step = 0.05
        repeat(2) {
            step /= 5.0
            var cand = bestT - step * 5.0
            val end = bestT + step * 5.0
            while (cand <= end + 1e-9) {
                val c = cand.coerceIn(0.0, 1.0)
                val d = distanceFor(c)
                if (d < bestD) {
                    bestD = d
                    bestT = c
                }
                cand += step
            }
        }

        val cmT = DoubleArray(9) { i -> (1.0 - bestT) * cm2[i] + bestT * cm1[i] }
        val inv = invert3x3(cmT) ?: return null
        val white = matVec3(inv, neutral)
        if (white[1] <= 0.0) return null
        val ws = DoubleArray(3) { white[it] / white[1] }

        // Bradford chromatic adaptation, scene white -> D65.
        val bfd = doubleArrayOf(
            0.8951, 0.2664, -0.1614,
            -0.7502, 1.7135, 0.0367,
            0.0389, -0.0685, 1.0296
        )
        val coneSrc = matVec3(bfd, ws)
        val coneDst = matVec3(bfd, doubleArrayOf(0.95047, 1.0, 1.08883))
        if (coneSrc[0] == 0.0 || coneSrc[1] == 0.0 || coneSrc[2] == 0.0) {
            return null
        }
        val diag = DoubleArray(9)
        diag[0] = coneDst[0] / coneSrc[0]
        diag[4] = coneDst[1] / coneSrc[1]
        diag[8] = coneDst[2] / coneSrc[2]
        val invBfd = invert3x3(bfd) ?: return null
        val adapt = matMul3(matMul3(invBfd, diag), bfd)
        val xyzToSrgb = doubleArrayOf(
            3.2406, -1.5372, -0.4986,
            -0.9689, 1.8758, 0.0415,
            0.0557, -0.2040, 1.0570
        )
        var m = matMul3(xyzToSrgb, matMul3(adapt, inv))
        val diagN = DoubleArray(9)
        diagN[0] = neutral[0]
        diagN[4] = neutral[1]
        diagN[8] = neutral[2]
        m = matMul3(m, diagN)

        val rs0 = m[0] + m[1] + m[2]
        val rs1 = m[3] + m[4] + m[5]
        val rs2 = m[6] + m[7] + m[8]
        val gray = (rs0 + rs1 + rs2) / 3.0
        if (gray <= 0.2 || gray > 3.0) return null
        val lo = minOf(rs0, minOf(rs1, rs2))
        val hi = maxOf(rs0, maxOf(rs1, rs2))
        if (lo <= 0.0 || hi / lo > 1.25) return null
        for (v in m) {
            if (v.isNaN() || v.isInfinite() || abs(v) > 20.0) return null
        }
        return DoubleArray(9) { m[it] / gray }
    }

    /**
     * Applies an EXIF/TIFF orientation value (1-8) to a bitmap with a
     * Matrix rotation / flip. Orientation 1, out-of-range values and
     * any failure return the bitmap unchanged. Callers must apply this
     * exactly once per image: BitmapFactory never applies orientation
     * by itself, so every decode path in this app needs it once.
     */
    fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        if (orientation !in 1..8 || orientation == 1) return bitmap
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.postScale(-1f, 1f)
            3 -> matrix.postRotate(180f)
            4 -> matrix.postScale(1f, -1f)
            5 -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            6 -> matrix.postRotate(90f)
            7 -> {
                matrix.postRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            8 -> matrix.postRotate(-90f)
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (e: Exception) {
            bitmap
        }
    }

    /**
     * Develops uncompressed RAW: bilinear demosaic at full resolution
     * (stride == 1), per-channel block binning when downscaling
     * (stride >= 2). Returns null for anything outside the supported
     * scope so the caller can honestly fall back to the embedded
     * preview.
     */
    fun developUncompressed(
        bytes: ByteArray,
        info: DngInfo,
        maxDim: Int = 2048,
        useColorMatrix: Boolean = true
    ): Bitmap? {
        if (!info.isUncompressedRaw) return null
        val bits = info.bitsPerSample
        if (bits != 8 && bits != 10 && bits != 12 && bits != 14 && bits != 16) return null
        val w = info.width
        val h = info.height
        if (w < 2 || h < 2) return null
        val little = bytes[0] == 'I'.code.toByte()
        val reader = TiffReader(bytes, little)
        val rps = if (info.rowsPerStrip > 0) info.rowsPerStrip else h

        fun sampleAt(x: Int, y: Int): Double {
            val cx = x.coerceIn(0, w - 1)
            val cy = y.coerceIn(0, h - 1)
            val stripIndex = cy / rps
            if (stripIndex < 0 || stripIndex >= info.stripOffsets.size) return 0.0
            val stripStart = info.stripOffsets[stripIndex]
            val indexInStrip = (cy - stripIndex * rps).toLong() * w + cx
            return when (bits) {
                8 -> reader.u8((stripStart + indexInStrip).toInt()).toDouble()
                16 -> reader.u16((stripStart + indexInStrip * 2).toInt()).toDouble()
                else -> {
                    // Packed bits, most significant bit first within each byte.
                    val bitPos = indexInStrip * bits
                    val bytePos = stripStart + bitPos / 8
                    val shiftIn = (bitPos % 8).toInt()
                    var acc = 0L
                    var read = 0
                    var byteIndex = bytePos.toInt()
                    var bitOffset = shiftIn
                    while (read < bits) {
                        val b = reader.u8(byteIndex).toLong()
                        val take = minOf(8 - bitOffset, bits - read)
                        val chunk = (b shr (8 - bitOffset - take)) and ((1L shl take) - 1)
                        acc = (acc shl take) or chunk
                        read += take
                        byteIndex++
                        bitOffset = 0
                    }
                    acc.toDouble()
                }
            }
        }

        val pattern = if (info.cfaPattern.size >= 4) info.cfaPattern else intArrayOf(0, 1, 1, 2)
        fun patternAt(x: Int, y: Int): Int {
            val px = ((x % 2) + 2) % 2
            val py = ((y % 2) + 2) % 2
            return pattern[py * 2 + px]
        }

        var stride = 1
        val longest = maxOf(w, h)
        if (longest > maxDim) {
            stride = (longest + maxDim - 1) / maxDim
            if (stride % 2 == 1) stride += 1
        }
        val gw = w / stride
        val gh = h / stride
        if (gw < 2 || gh < 2) return null

        val black = info.blackLevel.toDouble()
        var white = info.whiteLevel.toDouble()
        if (white <= black) white = ((1 shl bits) - 1).toDouble()
        val range = white - black

        fun normAt(gx: Int, gy: Int): Double {
            val v = sampleAt(gx * stride, gy * stride)
            return ((v - black) / range).coerceIn(0.0, 1.0)
        }

        fun avgChannel(gx: Int, gy: Int, channel: Int, diagonal: Boolean): Double {
            var sum = 0.0
            var n = 0
            val offsets = if (diagonal) {
                arrayOf(intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
            } else {
                arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
            }
            for (o in offsets) {
                val nx = gx + o[0]
                val ny = gy + o[1]
                if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                if (patternAt(nx, ny) != channel) continue
                sum += normAt(nx, ny)
                n++
            }
            return if (n == 0) normAt(gx, gy) else sum / n
        }

        val neutral = info.asShotNeutral
        var gainR = 1.0
        var gainG = 1.0
        var gainB = 1.0
        if (neutral != null && neutral[0] > 0f && neutral[1] > 0f && neutral[2] > 0f) {
            gainR = (neutral[1] / neutral[0]).toDouble()
            gainG = 1.0
            gainB = (neutral[1] / neutral[2]).toDouble()
        }

        // Linear R/G/B per output pixel, before white balance and gamma.
        val rawR = DoubleArray(gw * gh)
        val rawG = DoubleArray(gw * gh)
        val rawB = DoubleArray(gw * gh)

        if (stride == 1) {
            // Full resolution: bilinear demosaic on the sampled grid,
            // which at stride 1 is the real Bayer grid.
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    val c = patternAt(gx, gy)
                    val v = normAt(gx, gy)
                    var r = 0.0
                    var g = 0.0
                    var b = 0.0
                    when (c) {
                        0 -> {
                            r = v
                            g = avgChannel(gx, gy, 1, false)
                            b = avgChannel(gx, gy, 2, true)
                        }
                        2 -> {
                            b = v
                            g = avgChannel(gx, gy, 1, false)
                            r = avgChannel(gx, gy, 0, true)
                        }
                        else -> {
                            g = v
                            r = avgChannel(gx, gy, 0, false)
                            b = avgChannel(gx, gy, 2, false)
                            if (r == v && b == v) {
                                r = avgChannel(gx, gy, 0, true)
                                b = avgChannel(gx, gy, 2, true)
                            }
                        }
                    }
                    val idx = gy * gw + gx
                    rawR[idx] = r
                    rawG[idx] = g
                    rawB[idx] = b
                }
            }
        } else {
            // Downscale (stride >= 2, always even): block binning.
            // Treating the strided samples as a Bayer grid is wrong -
            // at stride 2 every sample sits on an R position of the
            // real sensor, which destroys the colours. Instead, each
            // output pixel averages the source block per CFA channel,
            // so an even-sized block always contains R, G and B sites.
            fun normRaw(x: Int, y: Int): Double {
                val v = sampleAt(x, y)
                return ((v - black) / range).coerceIn(0.0, 1.0)
            }
            for (gy in 0 until gh) {
                val y0 = gy * stride
                val y1 = minOf(y0 + stride, h)
                for (gx in 0 until gw) {
                    val x0 = gx * stride
                    val x1 = minOf(x0 + stride, w)
                    var sumR = 0.0
                    var sumG = 0.0
                    var sumB = 0.0
                    var cntR = 0
                    var cntG = 0
                    var cntB = 0
                    for (sy in y0 until y1) {
                        for (sx in x0 until x1) {
                            val nv = normRaw(sx, sy)
                            when (patternAt(sx, sy)) {
                                0 -> {
                                    sumR += nv
                                    cntR++
                                }
                                2 -> {
                                    sumB += nv
                                    cntB++
                                }
                                else -> {
                                    sumG += nv
                                    cntG++
                                }
                            }
                        }
                    }
                    // A 1-pixel-wide edge block can miss a channel;
                    // fall back to the mean of the channels present.
                    val present = (if (cntR > 0) 1 else 0) +
                        (if (cntG > 0) 1 else 0) + (if (cntB > 0) 1 else 0)
                    var presentSum = 0.0
                    if (cntR > 0) presentSum += sumR / cntR
                    if (cntG > 0) presentSum += sumG / cntG
                    if (cntB > 0) presentSum += sumB / cntB
                    val fallback = if (present > 0) presentSum / present else 0.0
                    val idx = gy * gw + gx
                    rawR[idx] = if (cntR > 0) sumR / cntR else fallback
                    rawG[idx] = if (cntG > 0) sumG / cntG else fallback
                    rawB[idx] = if (cntB > 0) sumB / cntB else fallback
                }
            }
        }

        // Colour conversion (v0.5): combined camera -> sRGB
        // matrix, applied to the white-balanced linear values
        // before gamma. Null keeps the pre-v0.5 behaviour.
        val conv = if (useColorMatrix) colorConversionMatrix(info) else null
        val pixels = IntArray(gw * gh)
        for (i in pixels.indices) {
            var r = rawR[i] * gainR
            var g = rawG[i] * gainG
            var b = rawB[i] * gainB
            if (conv != null) {
                val nr = conv[0] * r + conv[1] * g + conv[2] * b
                val ng = conv[3] * r + conv[4] * g + conv[5] * b
                val nb = conv[6] * r + conv[7] * g + conv[8] * b
                r = nr
                g = ng
                b = nb
            }
            r = r.coerceIn(0.0, 1.0)
            g = g.coerceIn(0.0, 1.0)
            b = b.coerceIn(0.0, 1.0)
            val ri = (r.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
            val gi = (g.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
            val bi = (b.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
        val bmp = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, gw, 0, 0, gw, gh)
        return bmp
    }

    /**
     * Full-resolution development for export, done in horizontal
     * bands of [bandRows] rows so the only large allocations are the
     * output Bitmap itself and one band buffer (bandRows x width
     * ints). Unlike developUncompressed at stride 1, this never
     * builds full-size per-channel Double arrays.
     *
     * The bilinear demosaic reads its neighbours straight from the
     * RAW samples (sampleAt), not from neighbouring output pixels,
     * so a band needs no halo rows: rows at a band edge interpolate
     * from the same source samples they would use in a single-pass
     * development, and band boundaries are seamless.
     *
     * Returns the bitmap in sensor orientation; the caller applies
     * the Orientation tag with applyOrientation, exactly as with
     * developUncompressed. Returns null for anything outside the
     * supported scope. Bitmap.createBitmap can throw
     * OutOfMemoryError on huge images; that is deliberately left to
     * the caller, which falls back to the working-size export.
     */
    fun developFullResolution(
        bytes: ByteArray,
        info: DngInfo,
        bandRows: Int = 512,
        useColorMatrix: Boolean = true
    ): Bitmap? {
        if (!info.isUncompressedRaw) return null
        val bits = info.bitsPerSample
        if (bits != 8 && bits != 10 && bits != 12 && bits != 14 && bits != 16) return null
        val w = info.width
        val h = info.height
        if (w < 2 || h < 2) return null
        val little = bytes[0] == 'I'.code.toByte()
        val reader = TiffReader(bytes, little)
        val rps = if (info.rowsPerStrip > 0) info.rowsPerStrip else h

        fun sampleAt(x: Int, y: Int): Double {
            val cx = x.coerceIn(0, w - 1)
            val cy = y.coerceIn(0, h - 1)
            val stripIndex = cy / rps
            if (stripIndex < 0 || stripIndex >= info.stripOffsets.size) return 0.0
            val stripStart = info.stripOffsets[stripIndex]
            val indexInStrip = (cy - stripIndex * rps).toLong() * w + cx
            return when (bits) {
                8 -> reader.u8((stripStart + indexInStrip).toInt()).toDouble()
                16 -> reader.u16((stripStart + indexInStrip * 2).toInt()).toDouble()
                else -> {
                    // Packed bits, most significant bit first within each byte.
                    val bitPos = indexInStrip * bits
                    val bytePos = stripStart + bitPos / 8
                    val shiftIn = (bitPos % 8).toInt()
                    var acc = 0L
                    var read = 0
                    var byteIndex = bytePos.toInt()
                    var bitOffset = shiftIn
                    while (read < bits) {
                        val b = reader.u8(byteIndex).toLong()
                        val take = minOf(8 - bitOffset, bits - read)
                        val chunk = (b shr (8 - bitOffset - take)) and ((1L shl take) - 1)
                        acc = (acc shl take) or chunk
                        read += take
                        byteIndex++
                        bitOffset = 0
                    }
                    acc.toDouble()
                }
            }
        }

        val pattern = if (info.cfaPattern.size >= 4) info.cfaPattern else intArrayOf(0, 1, 1, 2)
        fun patternAt(x: Int, y: Int): Int {
            val px = ((x % 2) + 2) % 2
            val py = ((y % 2) + 2) % 2
            return pattern[py * 2 + px]
        }

        val black = info.blackLevel.toDouble()
        var white = info.whiteLevel.toDouble()
        if (white <= black) white = ((1 shl bits) - 1).toDouble()
        val range = white - black

        fun normAt(x: Int, y: Int): Double {
            val v = sampleAt(x, y)
            return ((v - black) / range).coerceIn(0.0, 1.0)
        }

        // Average of the neighbours of (x, y) whose CFA channel is
        // [channel]; cross neighbours when [diagonal] is false,
        // diagonal neighbours when true. Out-of-image neighbours are
        // skipped, mirroring the stride-1 path of
        // developUncompressed.
        fun avgChannel(x: Int, y: Int, channel: Int, diagonal: Boolean): Double {
            var sum = 0.0
            var n = 0
            val offsets = if (diagonal) {
                arrayOf(intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
            } else {
                arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
            }
            for (o in offsets) {
                val nx = x + o[0]
                val ny = y + o[1]
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                if (patternAt(nx, ny) != channel) continue
                sum += normAt(nx, ny)
                n++
            }
            return if (n == 0) normAt(x, y) else sum / n
        }

        val neutral = info.asShotNeutral
        var gainR = 1.0
        var gainG = 1.0
        var gainB = 1.0
        if (neutral != null && neutral[0] > 0f && neutral[1] > 0f && neutral[2] > 0f) {
            gainR = (neutral[1] / neutral[0]).toDouble()
            gainG = 1.0
            gainB = (neutral[1] / neutral[2]).toDouble()
        }

        // Colour conversion (v0.5), same combined matrix as the
        // working-size developer; null keeps the old behaviour.
        val conv = if (useColorMatrix) colorConversionMatrix(info) else null
        val rowsPerBand = if (bandRows > 0) bandRows else 512
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val band = IntArray(w * minOf(rowsPerBand, h))
        var y0 = 0
        while (y0 < h) {
            val bandH = minOf(rowsPerBand, h - y0)
            for (yy in 0 until bandH) {
                val y = y0 + yy
                for (x in 0 until w) {
                    val c = patternAt(x, y)
                    val v = normAt(x, y)
                    var r = 0.0
                    var g = 0.0
                    var b = 0.0
                    when (c) {
                        0 -> {
                            r = v
                            g = avgChannel(x, y, 1, false)
                            b = avgChannel(x, y, 2, true)
                        }
                        2 -> {
                            b = v
                            g = avgChannel(x, y, 1, false)
                            r = avgChannel(x, y, 0, true)
                        }
                        else -> {
                            g = v
                            r = avgChannel(x, y, 0, false)
                            b = avgChannel(x, y, 2, false)
                            if (r == v && b == v) {
                                r = avgChannel(x, y, 0, true)
                                b = avgChannel(x, y, 2, true)
                            }
                        }
                    }
                    r *= gainR
                    g *= gainG
                    b *= gainB
                    if (conv != null) {
                        val nr = conv[0] * r + conv[1] * g + conv[2] * b
                        val ng = conv[3] * r + conv[4] * g + conv[5] * b
                        val nb = conv[6] * r + conv[7] * g + conv[8] * b
                        r = nr
                        g = ng
                        b = nb
                    }
                    r = r.coerceIn(0.0, 1.0)
                    g = g.coerceIn(0.0, 1.0)
                    b = b.coerceIn(0.0, 1.0)
                    val ri = (r.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
                    val gi = (g.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
                    val bi = (b.pow(1.0 / 2.2) * 255.0).toInt().coerceIn(0, 255)
                    band[yy * w + x] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
            bmp.setPixels(band, 0, w, 0, y0, w, bandH)
            y0 += bandH
        }
        return bmp
    }
}
