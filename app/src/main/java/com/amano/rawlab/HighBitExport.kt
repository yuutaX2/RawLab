package com.amano.rawlab

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * The 16-bit export pipeline (v0.18).
 *
 * [process] runs the same stages, in the same order, as the 8-bit
 * full-resolution export in MainActivity.buildExportBitmap - the
 * standard profile, ImageProcessor (lens, rotation / crop, pixel
 * edits), the long-edge cap, the detail filters, the local
 * adjustments and the output sharpening - but every stage is its
 * *16 variant, so the image is never rounded to 8 bits between
 * stages. The caller supplies the source already developed (or
 * decoded) and oriented.
 *
 * Every stage consumes its input to keep at most two full-size
 * images alive at once; [source] must not be used afterwards.
 */
object HighBitExport {

    fun process(
        source: Image16,
        applyProfile: Boolean,
        params: EditParams,
        localAdjustments: List<LocalAdjustment>,
        maxLongEdge: Int,
        sharpen: Int
    ): Image16 {
        var img = source
        if (applyProfile) img = ProfileProcessor.apply16(img)
        img = ImageProcessor.apply16(img, params)
        if (maxLongEdge > 0) img = img.downscaledTo(maxLongEdge)
        img = DetailProcessor.apply16(img, params)
        img = LocalAdjustProcessor.apply16(img, localAdjustments)
        if (sharpen > 0) img = ImageProcessor.applyOutputSharpening16(img, sharpen)
        return img
    }
}

/**
 * Minimal streaming PNG encoder for 16-bit RGB (v0.18). Android's
 * Bitmap.compress only writes 8 bits per channel, so the 16-bit
 * export writes the file itself: colour type 2 (RGB), bit depth
 * 16, no interlace, big-endian samples as the PNG spec requires.
 *
 * Each row picks the PNG filter (None / Sub / Up / Average /
 * Paeth) with the smallest sum of absolute filtered bytes - the
 * usual libpng heuristic - and is fed straight into one Deflater,
 * whose output is flushed as IDAT chunks of about 1 MB, so the
 * only buffers are a few rows and one chunk.
 *
 * Colour tagging: an sRGB chunk plus the gAMA / cHRM values the
 * PNG spec recommends alongside it, matching what the 8-bit
 * exports are (sRGB). Wide-gamut tagging (ICC) is planned for
 * v0.19.
 */
object Png16Writer {

    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private const val IDAT_CHUNK = 1 shl 20

    /**
     * Writes [img] as a 16-bit RGB PNG to [out] (not closed).
     * [level] is the zlib compression level; 6 is a fair
     * size / time balance for photographic 16-bit data, which
     * compresses poorly anyway (the low bytes are mostly noise).
     */
    fun write(img: Image16, out: OutputStream, level: Int = 6) {
        val w = img.width
        val h = img.height
        out.write(SIGNATURE)

        val ihdr = ByteArrayOutputStream()
        writeInt(ihdr, w)
        writeInt(ihdr, h)
        ihdr.write(16) // bit depth
        ihdr.write(2) // colour type: RGB
        ihdr.write(0) // compression
        ihdr.write(0) // filter method
        ihdr.write(0) // interlace: none
        writeChunk(out, "IHDR", ihdr.toByteArray())
        writeChunk(out, "sRGB", byteArrayOf(0)) // perceptual
        val gama = ByteArrayOutputStream()
        writeInt(gama, 45455)
        writeChunk(out, "gAMA", gama.toByteArray())
        val chrm = ByteArrayOutputStream()
        for (v in intArrayOf(31270, 32900, 64000, 33000, 30000, 60000, 15000, 6000)) {
            writeInt(chrm, v)
        }
        writeChunk(out, "cHRM", chrm.toByteArray())

        val rowBytes = w * 6
        var prev = ByteArray(rowBytes)
        var cur = ByteArray(rowBytes)
        // Candidate filtered rows: [0] None .. [4] Paeth, each
        // with its filter-type byte in front.
        val cand = Array(5) { ByteArray(rowBytes + 1) }
        val deflater = Deflater(level)
        val chunkBuf = ByteArray(IDAT_CHUNK)
        var chunkLen = 0
        val data = img.data

        fun drain(finishing: Boolean) {
            while (true) {
                if (!finishing && deflater.needsInput()) return
                if (finishing && deflater.finished()) return
                val n = deflater.deflate(chunkBuf, chunkLen, IDAT_CHUNK - chunkLen)
                chunkLen += n
                if (chunkLen == IDAT_CHUNK) {
                    writeChunk(out, "IDAT", chunkBuf, IDAT_CHUNK)
                    chunkLen = 0
                }
                if (n == 0 && !finishing) return
            }
        }

        try {
            for (y in 0 until h) {
                var s = y * w * 3
                var j = 0
                for (k in 0 until w * 3) {
                    val v = data[s++].toInt()
                    cur[j++] = (v shr 8).toByte()
                    cur[j++] = v.toByte()
                }
                val best = filterRow(cur, prev, cand, rowBytes)
                deflater.setInput(cand[best], 0, rowBytes + 1)
                drain(false)
                val t = prev
                prev = cur
                cur = t
            }
            deflater.finish()
            drain(true)
            if (chunkLen > 0) writeChunk(out, "IDAT", chunkBuf, chunkLen)
        } finally {
            deflater.end()
        }
        writeChunk(out, "IEND", ByteArray(0))
    }

    /**
     * Fills [cand] with the five filtered versions of [cur] (bpp
     * 6) and returns the index of the one with the smallest sum
     * of absolute (signed) bytes.
     */
    private fun filterRow(
        cur: ByteArray,
        prev: ByteArray,
        cand: Array<ByteArray>,
        n: Int
    ): Int {
        val bpp = 6
        val sums = LongArray(5)
        for (f in 0 until 5) cand[f][0] = f.toByte()
        for (i in 0 until n) {
            val x = cur[i].toInt() and 0xFF
            val a = if (i >= bpp) cur[i - bpp].toInt() and 0xFF else 0
            val b = prev[i].toInt() and 0xFF
            val c = if (i >= bpp) prev[i - bpp].toInt() and 0xFF else 0
            val v0 = x
            val v1 = x - a
            val v2 = x - b
            val v3 = x - ((a + b) shr 1)
            val p = a + b - c
            val pa = kotlin.math.abs(p - a)
            val pb = kotlin.math.abs(p - b)
            val pc = kotlin.math.abs(p - c)
            val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
            val v4 = x - pred
            cand[0][i + 1] = v0.toByte()
            cand[1][i + 1] = v1.toByte()
            cand[2][i + 1] = v2.toByte()
            cand[3][i + 1] = v3.toByte()
            cand[4][i + 1] = v4.toByte()
            sums[0] += kotlin.math.abs(v0.toByte().toInt()).toLong()
            sums[1] += kotlin.math.abs(v1.toByte().toInt()).toLong()
            sums[2] += kotlin.math.abs(v2.toByte().toInt()).toLong()
            sums[3] += kotlin.math.abs(v3.toByte().toInt()).toLong()
            sums[4] += kotlin.math.abs(v4.toByte().toInt()).toLong()
        }
        var best = 0
        for (f in 1 until 5) if (sums[f] < sums[best]) best = f
        return best
    }

    private fun writeInt(out: OutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeChunk(out: OutputStream, type: String, body: ByteArray, len: Int = body.size) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        writeInt(out, len)
        out.write(typeBytes)
        out.write(body, 0, len)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(body, 0, len)
        writeInt(out, crc.value.toInt())
    }
}
