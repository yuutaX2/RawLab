package com.amano.rawlab.check

import com.amano.rawlab.*
import android.graphics.Bitmap
import kotlin.math.*

var failures = 0
fun check(ok: Boolean, msg: String) { println((if (ok) "PASS " else "FAIL ") + msg); if (!ok) failures++ }

/** Per-channel difference stats between a 16-bit image (scaled to 8-bit units) and an 8-bit bitmap. */
fun diff(img: Image16, bmp: Bitmap): DoubleArray {
    require(img.width == bmp.width && img.height == bmp.height) { "size ${img.width}x${img.height} vs ${bmp.width}x${bmp.height}" }
    val px = IntArray(bmp.width * bmp.height); bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
    var maxD = 0.0; var sum = 0.0; var big = 0
    for (i in px.indices) for (c in 0 until 3) {
        val v8 = (px[i] shr (16 - 8 * c)) and 0xFF
        val d = abs(img.channel(i, c) / 257.0 - v8)
        maxD = max(maxD, d); sum += d; if (d > 10.0) big++
    }
    return doubleArrayOf(maxD, sum / (px.size * 3), big * 100.0 / (px.size * 3))
}

fun levels(img: Image16, row: Int, c: Int): Int = (0 until img.width).map { img.channel(row * img.width + it, c) }.toSet().size
fun levels8(b: Bitmap, row: Int, c: Int): Int = (0 until b.width).map { (b.getPixel(it, row) shr (16 - 8 * c)) and 0xFF }.toSet().size

fun main() {
    // 1. Develop: 16-bit vs 8-bit (8-bit truncates, so 0 <= v16/257 - v8 < 1)
    for (cfa in listOf(intArrayOf(0, 1, 1, 2), intArrayOf(1, 2, 0, 1))) {
        val (bytes, info) = Scene.dng(420, 300, cfa)
        val d8 = DngParser.developFullResolution(bytes, info)!!
        val d16 = DngParser.developFullResolution16(bytes, info)!!
        val st = diff(d16, d8)
        check(st[0] < 1.0 + 1e-9, "develop16 matches develop8 (cfa ${cfa.joinToString("")}): max ${"%.3f".format(st[0])} mean ${"%.3f".format(st[1])}")
    }
    val (bytes, info) = Scene.dng(420, 300)
    val dev8 = DngParser.developFullResolution(bytes, info)!!
    val dev16 = DngParser.developFullResolution16(bytes, info)!!

    // 2. Orientation and rotation are exact permutations identical to the Matrix path
    for (k in 1..8) {
        val a = DngParser.applyOrientation(dev8, k)
        val b = Image16.fromBitmap(dev8).oriented(k).toBitmap()
        check(Scene.md5(a) == Scene.md5(b), "orientation $k identical")
    }
    // 3. Round trip 8 -> 16 -> 8 is lossless
    check(Scene.md5(Image16.fromBitmap(dev8).toBitmap()) == Scene.md5(dev8), "fromBitmap/toBitmap round trip")

    // 4. Profile
    val prof8 = ProfileProcessor.apply(dev8)
    val prof16 = ProfileProcessor.apply16(Image16.fromBitmap(dev8))
    val sp = diff(prof16, prof8)
    check(sp[0] <= 1.5, "profile16 vs profile8: max ${"%.3f".format(sp[0])} mean ${"%.3f".format(sp[1])}")

    // 5. Every param set: same 8-bit source through both pipelines
    for ((name, p) in Scene.paramSets()) {
        val a8 = ImageProcessor.apply(prof8, p)
        val a16 = ImageProcessor.apply16(Image16.fromBitmap(prof8), p)
        val s1 = diff(a16, a8)
        val d8 = DetailProcessor.apply(a8, p)
        val d16 = DetailProcessor.apply16(Image16.fromBitmap(a8), p)
        val s2 = diff(d16, d8)
        val l8 = LocalAdjustProcessor.apply(d8, Scene.locals)
        val l16 = LocalAdjustProcessor.apply16(Image16.fromBitmap(d8), Scene.locals)
        val s3 = diff(l16, l8)
        val o8 = ImageProcessor.applyOutputSharpening(l8, 3)
        val o16 = ImageProcessor.applyOutputSharpening16(Image16.fromBitmap(l8), 3)
        val s4 = diff(o16, o8)
        val worst = listOf(s1, s2, s3, s4)
        val ok = worst.all { it[1] < 0.6 && it[2] < 0.5 }
        check(ok, "%-10s apply max %.2f mean %.3f >10:%.2f%% | detail max %.2f mean %.3f | local max %.2f mean %.3f | sharp max %.2f mean %.3f".format(
            name, s1[0], s1[1], s1[2], s2[0], s2[1], s3[0], s3[1], s4[0], s4[1]))
    }

    // 6. Full pipeline end to end from RAW (16-bit) vs 8-bit export chain
    for ((name, p) in Scene.paramSets()) {
        val e8 = ImageProcessor.applyOutputSharpening(LocalAdjustProcessor.apply(DetailProcessor.apply(
            ImageProcessor.downscaleTo(ImageProcessor.apply(ProfileProcessor.apply(dev8), p), 300), p), Scene.locals), 1)
        val e16 = HighBitExport.process(DngParser.developFullResolution16(bytes, info)!!, true, p, Scene.locals, 300, 1)
        check(e16.width == e8.width && e16.height == e8.height, "$name export size ${e16.width}x${e16.height} == ${e8.width}x${e8.height}")
        val s = diff(e16, e8)
        check(s[1] < 2.0, "%-10s end-to-end max %.2f mean %.3f >10:%.2f%% (8-bit truncation + bilinear vs area downscale)".format(name, s[0], s[1], s[2]))
    }

    // 6b. End to end at full size (no downscale): only develop truncation and stage rounding differ
    for ((name, p) in Scene.paramSets()) {
        val e8 = LocalAdjustProcessor.apply(DetailProcessor.apply(ImageProcessor.apply(ProfileProcessor.apply(dev8), p), p), Scene.locals)
        val e16 = HighBitExport.process(DngParser.developFullResolution16(bytes, info)!!, true, p, Scene.locals, 0, 0)
        val s = diff(e16, e8)
        check(s[1] < 1.0 && s[2] < 0.5, "%-10s full-size end-to-end max %.2f mean %.3f >10:%.2f%%".format(name, s[0], s[1], s[2]))
    }

    // 7. Banding: a smooth gradient with a strong push keeps far more than 256 levels
    val gw = 2000
    val grad = Image16(gw, 4)
    for (x in 0 until gw) for (y in 0 until 4) for (c in 0 until 3) grad.data[(y * gw + x) * 3 + c] = (6000 + x * 5).toShort()
    val push = EditParams(exposure = 1.0f, contrast = 40f, shadows = 40f, curveDarks = 30f)
    val g16 = ImageProcessor.apply16(grad, push)
    val g8 = ImageProcessor.apply(grad.toBitmap(), push)
    val l16 = levels(g16, 1, 1); val l8 = levels8(g8, 1, 1)
    check(l16 > 1500 && l8 < 256, "banding: 16-bit keeps $l16 distinct levels across the ramp, 8-bit $l8")
    var mono = true
    for (x in 1 until gw) if (g16.channel(gw + x, 1) < g16.channel(gw + x - 1, 1)) mono = false
    check(mono, "16-bit ramp stays monotonic")

    // 8. Downscale area average: flat image stays flat, size rule matches
    val flat = Image16(1000, 700); flat.data.fill(12345)
    val fd = flat.downscaledTo(333)
    check(fd.width == (1000 * 0.333).toInt() && fd.height == (700 * 0.333).toInt() && fd.data.all { it.toInt() == 12345 },
        "area downscale keeps flat value, size ${fd.width}x${fd.height}")

    // 9. PNG
    val img = HighBitExport.process(DngParser.developFullResolution16(bytes, info)!!, true, Scene.paramSets()[1].second, emptyList(), 0, 0)
    java.io.FileOutputStream("build/test16.png").use { Png16Writer.write(img, it) }
    java.io.DataOutputStream(java.io.FileOutputStream("build/test16.raw")).use { o ->
        o.writeInt(img.width); o.writeInt(img.height); for (s in img.data) o.writeShort(s.toInt())
    }
    // 10. Speed on a 12 MP image
    val big = Scene.dng(4000, 3000, seed = 7)
    val t0 = System.nanoTime()
    val bimg = DngParser.developFullResolution16(big.first, big.second)!!
    val t1 = System.nanoTime()
    val out = HighBitExport.process(bimg, true, Scene.paramSets()[10].second, Scene.locals, 0, 2)
    val t2 = System.nanoTime()
    val bos = java.io.ByteArrayOutputStream(); Png16Writer.write(out, bos)
    val t3 = System.nanoTime()
    println("12MP timing (JVM, %d cores): develop16 %.1fs, pipeline %.1fs, png %.1fs, png size %.1f MB".format(
        Runtime.getRuntime().availableProcessors(), (t1 - t0) / 1e9, (t2 - t1) / 1e9, (t3 - t2) / 1e9, bos.size() / 1048576.0))
    println(if (failures == 0) "ALL CHECKS PASSED" else "$failures CHECK(S) FAILED")
}
