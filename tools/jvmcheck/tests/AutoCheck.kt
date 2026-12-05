package com.amano.rawlab.check

import com.amano.rawlab.*
import android.graphics.Bitmap
import kotlin.math.*

/** Synthetic scenes for the auto corrections, built in linear light and gamma-encoded. */
object AutoScenes {
    private fun enc(v: Double) = (v.coerceIn(0.0, 1.0).pow(1 / 2.2) * 255).roundToInt()

    /** f(u, v) -> linear rgb; ev shifts exposure; cast multiplies channels. */
    fun make(w: Int = 400, h: Int = 300, ev: Double = 0.0, cast: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0),
             seed: Long = 3, f: (Double, Double, java.util.Random) -> DoubleArray): Bitmap {
        val rnd = java.util.Random(seed)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        val m = 2.0.pow(ev)
        for (y in 0 until h) for (x in 0 until w) {
            val c = f(x / (w - 1.0), y / (h - 1.0), rnd)
            // Low-frequency shading + fine texture, like real surfaces.
            val n = (1 + 0.25 * sin(x * 0.045 + 1.3 * sin(y * 0.031)) * cos(y * 0.037)) * (1 + rnd.nextGaussian() * 0.04)
            val r = enc(c[0] * m * cast[0] * n); val g = enc(c[1] * m * cast[1] * n); val bl = enc(c[2] * m * cast[2] * n)
            px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        b.setPixels(px, 0, w, 0, 0, w, h)
        return b
    }

    // A "normal" daylight scene: sky, gray building, green trees, red object, white sign, dark doorway.
    val normal: (Double, Double, java.util.Random) -> DoubleArray = { u, v, _ ->
        when {
            v < 0.3 -> doubleArrayOf(0.25, 0.35, 0.55)                       // sky
            v < 0.75 && u < 0.35 -> doubleArrayOf(0.18, 0.18, 0.18)           // gray wall
            v < 0.75 && u < 0.45 -> doubleArrayOf(0.02, 0.02, 0.02)           // doorway
            v < 0.75 && u < 0.6 -> doubleArrayOf(0.70, 0.70, 0.70)            // white sign
            v < 0.75 && u < 0.8 -> doubleArrayOf(0.30, 0.04, 0.03)            // red object
            v < 0.75 -> doubleArrayOf(0.05, 0.12, 0.03)                       // trees
            else -> { val t = 0.04 + 0.2 * u; doubleArrayOf(t, t * 0.95, t * 0.85) } // ground ramp
        }
    }
    val night: (Double, Double, java.util.Random) -> DoubleArray = { u, v, rnd ->
        val lamp = (u - 0.3).pow(2) + (v - 0.4).pow(2) < 0.002 || (u - 0.75).pow(2) + (v - 0.35).pow(2) < 0.0015
        when {
            lamp -> doubleArrayOf(1.0, 0.85, 0.5)
            v < 0.5 -> doubleArrayOf(0.004, 0.005, 0.009)
            u in 0.2..0.4 -> doubleArrayOf(0.05, 0.035, 0.02)                // lit wall
            else -> doubleArrayOf(0.012, 0.010, 0.008)
        }
    }
    // Backlit: bright sky border, dark person in the centre.
    val backlit: (Double, Double, java.util.Random) -> DoubleArray = { u, v, _ ->
        val subject = abs(u - 0.5) < 0.2 && v > 0.25
        when {
            subject && v < 0.45 && abs(u - 0.5) < 0.08 -> doubleArrayOf(0.035, 0.025, 0.02) // face
            subject -> doubleArrayOf(0.015, 0.015, 0.02)
            v < 0.7 -> doubleArrayOf(0.85, 0.9, 1.0)
            else -> doubleArrayOf(0.25, 0.22, 0.18)
        }
    }
    val snow: (Double, Double, java.util.Random) -> DoubleArray = { u, v, _ ->
        when {
            v < 0.25 -> doubleArrayOf(0.45, 0.55, 0.8)
            abs(u - 0.6) < 0.03 && v > 0.4 -> doubleArrayOf(0.03, 0.025, 0.02) // tree trunk
            else -> { val t = 0.62 + 0.1 * u; doubleArrayOf(t, t, t * 1.02) }
        }
    }
    val haze: (Double, Double, java.util.Random) -> DoubleArray = { u, v, _ ->
        val base = normal(u, v, java.util.Random(0))
        DoubleArray(3) { 0.07 + base[it] * 0.5 }
    }
    val grass: (Double, Double, java.util.Random) -> DoubleArray = { u, v, _ ->
        when {
            v < 0.15 -> doubleArrayOf(0.3, 0.4, 0.6)
            u > 0.8 && v < 0.5 -> doubleArrayOf(0.35, 0.35, 0.35)           // small gray post
            else -> doubleArrayOf(0.06, 0.16, 0.03)
        }
    }
    val allGreen: (Double, Double, java.util.Random) -> DoubleArray = { u, _, _ ->
        doubleArrayOf(0.04 + 0.02 * u, 0.18, 0.04)
    }
}

fun yStats(b: Bitmap): DoubleArray {
    val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
    val ys = px.map { (0.2126 * ((it shr 16) and 255) + 0.7152 * ((it shr 8) and 255) + 0.0722 * (it and 255)) / 255 }.sorted()
    fun p(f: Double) = ys[(f * (ys.size - 1)).toInt()]
    val clip = px.count { ((it shr 16) and 255) >= 254 || ((it shr 8) and 255) >= 254 || (it and 255) >= 254 } * 100.0 / px.size
    return doubleArrayOf(p(0.005), p(0.05), p(0.5), p(0.95), p(0.995), clip)
}

/** Mean (R-G, B-G) in linear light over near-neutral reference region given by predicate. */
fun neutralError(b: Bitmap, region: (Double, Double) -> Boolean): Pair<Double, Double> {
    var su = 0.0; var sv = 0.0; var n = 0
    for (y in 0 until b.height) for (x in 0 until b.width) {
        if (!region(x / (b.width - 1.0), y / (b.height - 1.0))) continue
        val p = b.getPixel(x, y)
        val r = ((p shr 16) and 255) / 255.0; val g = ((p shr 8) and 255) / 255.0; val bl = (p and 255) / 255.0
        su += ln(r.pow(2.2) / g.pow(2.2)); sv += ln(bl.pow(2.2) / g.pow(2.2)); n++
    }
    return Pair(su / n, sv / n)
}

fun fmt(d: DoubleArray) = "p0.5=%.3f p5=%.3f p50=%.3f p95=%.3f p99.5=%.3f clip=%.2f%%".format(d[0], d[1], d[2], d[3], d[4], d[5])

fun autoAll(src: Bitmap): Triple<EditParams, AutoAdjust.ToneResult, AutoAdjust.WbResult> {
    val sample = AutoAdjust.sampleFor(src, EditParams())
    val wb = AutoAdjust.autoWhiteBalance(sample)
    val tone = AutoAdjust.autoTone(sample, wb.temperature, wb.tint)
    return Triple(tone.applyTo(wb.applyTo(EditParams())), tone, wb)
}

fun main() {
    var fails = 0
    fun check(ok: Boolean, msg: String) { println((if (ok) "PASS " else "FAIL ") + msg); if (!ok) fails++ }
    val cases = listOf(
        "normal -1EV" to AutoScenes.make(ev = -1.0, f = AutoScenes.normal),
        "normal" to AutoScenes.make(f = AutoScenes.normal),
        "normal +1EV" to AutoScenes.make(ev = 1.0, f = AutoScenes.normal),
        "night" to AutoScenes.make(f = AutoScenes.night),
        "backlit" to AutoScenes.make(f = AutoScenes.backlit),
        "snow" to AutoScenes.make(f = AutoScenes.snow),
        "haze" to AutoScenes.make(f = AutoScenes.haze),
        "tungsten" to AutoScenes.make(f = AutoScenes.normal, cast = doubleArrayOf(1.35, 1.0, 0.62)),
        "shade(blue)" to AutoScenes.make(f = AutoScenes.normal, cast = doubleArrayOf(0.85, 1.0, 1.25)),
        "grass" to AutoScenes.make(f = AutoScenes.grass),
        "allGreen" to AutoScenes.make(f = AutoScenes.allGreen)
    )
    val results = HashMap<String, Pair<Bitmap, Bitmap>>()
    for ((name, src) in cases) {
        val t0 = System.nanoTime()
        val (p, tone, wb) = autoAll(src)
        val ms = (System.nanoTime() - t0) / 1e6
        val out = ImageProcessor.apply(src, p)
        results[name] = Pair(src, out)
        println("== %-12s %.0f ms  scene=%s | %s | WB: %s (conf %.2f)".format(name, ms, tone.scene, tone.actions, wb.note, wb.confidence))
        println("   params: exp %.2f con %.0f hi %.0f sh %.0f wh %.0f bl %.0f dhz %.0f vib %.0f sat %.0f temp %.0f tint %.0f".format(
            p.exposure, p.contrast, p.highlights, p.shadows, p.whites, p.blacks, p.dehaze, p.vibrance, p.saturation, p.temperature, p.tint))
        println("   in : " + fmt(yStats(src)))
        println("   out: " + fmt(yStats(out)))
    }
    val ys = { n: String -> yStats(results[n]!!.second) }
    // Expectations
    check(ys("normal -1EV")[2] in 0.36..0.52, "underexposed scene brought to a normal median (${"%.3f".format(ys("normal -1EV")[2])})")
    check(abs(ys("normal")[2] - yStats(results["normal"]!!.first)[2]) < 0.08, "well-exposed scene stays close in brightness")
    check(ys("normal +1EV")[2] in 0.36..0.58 && ys("normal +1EV")[5] < 2.0, "overexposed scene pulled down, little clipping")
    check(ys("night")[2] < 0.30, "night stays dark (median ${"%.3f".format(ys("night")[2])})")
    run {
        val (src, out) = results["backlit"]!!
        val face = { b: Bitmap -> val p = b.getPixel(200, 100); (0.2126 * ((p shr 16) and 255) + 0.7152 * ((p shr 8) and 255) + 0.0722 * (p and 255)) / 255 }
        check(face(out) > face(src) + 0.08, "backlit subject lifted (%.3f -> %.3f)".format(face(src), face(out)))
    }
    check(ys("snow")[2] > 0.70, "snow stays bright (median ${"%.3f".format(ys("snow")[2])})")
    check(ys("haze")[3] - ys("haze")[1] > yStats(results["haze"]!!.first).let { it[3] - it[1] } + 0.05, "haze gains tonal spread")
    val wall = { u: Double, v: Double -> v in 0.35..0.7 && u in 0.05..0.3 }
    val sign = { u: Double, v: Double -> v in 0.35..0.7 && u in 0.47..0.58 }
    for (n in listOf("tungsten", "shade(blue)")) {
        val before = neutralError(results[n]!!.first, wall)
        val after = neutralError(results[n]!!.second, wall)
        val eb = hypot(before.first, before.second); val ea = hypot(after.first, after.second)
        check(ea < eb * 0.4, "$n cast removed on gray wall: |cast| %.3f -> %.3f".format(eb, ea))
    }
    run {
        val e = neutralError(results["normal"]!!.second, sign)
        check(hypot(e.first, e.second) < 0.06, "neutral scene stays neutral (white sign cast %.3f)".format(hypot(e.first, e.second)))
    }
    run {
        val post = { u: Double, v: Double -> u > 0.82 && v in 0.2..0.48 }
        val e = neutralError(results["grass"]!!.second, post)
        check(hypot(e.first, e.second) < 0.10, "grass scene: gray post stays neutral (cast %.3f)".format(hypot(e.first, e.second)))
    }
    run {
        val p = autoAll(results["allGreen"]!!.first).first
        check(abs(p.temperature) <= 8 && abs(p.tint) <= 8, "all-green scene: WB barely touched (temp %.0f tint %.0f)".format(p.temperature, p.tint))
    }
    // Stability: auto on an auto-corrected result should change little.
    for (n in listOf("normal -1EV", "tungsten")) {
        val again = autoAll(results[n]!!.second).first
        check(abs(again.exposure) < 0.25 && abs(again.contrast) <= 12 && abs(again.shadows) <= 15 && abs(again.highlights) <= 40,
            "$n: re-running auto tone is stable (exp %.2f con %.0f sh %.0f hi %.0f)".format(again.exposure, again.contrast, again.shadows, again.highlights))
    }
    println(if (fails == 0) "ALL AUTO CHECKS PASSED" else "$fails AUTO CHECK(S) FAILED")
}
