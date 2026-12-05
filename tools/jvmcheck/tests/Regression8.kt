package com.amano.rawlab.check

import com.amano.rawlab.*

/** Uses only APIs that exist before AND after v0.18; prints hashes of every 8-bit stage. */
fun main() {
    for (cfa in listOf(intArrayOf(0, 1, 1, 2), intArrayOf(1, 2, 0, 1))) {
        val (bytes, info) = Scene.dng(420, 300, cfa)
        for (cm in listOf(true, false)) {
            val dev = DngParser.developFullResolution(bytes, info, bandRows = 97, useColorMatrix = cm)!!
            println("develop cfa=${cfa.joinToString("")} cm=$cm ${Scene.md5(dev)}")
            val small = DngParser.developUncompressed(bytes, info, maxDim = 200, useColorMatrix = cm)!!
            println("developSmall cm=$cm ${Scene.md5(small)}")
        }
    }
    val (bytes, info) = Scene.dng(420, 300)
    val base = ProfileProcessor.apply(DngParser.developFullResolution(bytes, info)!!)
    println("profile ${Scene.md5(base)}")
    for (k in 1..8) println("orient$k ${Scene.md5(DngParser.applyOrientation(base, k))}")
    for ((name, p) in Scene.paramSets()) {
        val a = ImageProcessor.apply(base, p)
        val d = DetailProcessor.apply(a, p)
        val l = LocalAdjustProcessor.apply(d, Scene.locals)
        val s = ImageProcessor.applyOutputSharpening(l, 2)
        println("$name apply=${Scene.md5(a)} detail=${Scene.md5(d)} local=${Scene.md5(l)} sharp=${Scene.md5(s)}")
    }
}
