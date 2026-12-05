package com.amano.rawlab

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared worker pool for splitting flat per-pixel loops
 * across CPU cores (v0.16).
 *
 * [runRanges] divides the index range [0, total) into one
 * band per core (at most 8) and runs [block] on each band
 * concurrently, waiting for all of them. Small ranges run
 * inline on the calling thread, where the dispatch overhead
 * would cost more than it saves. The first failure in any
 * band (including a cooperative CancellationException from
 * the processors' active checks) is rethrown on the calling
 * thread once every band has finished or aborted.
 *
 * Only safe for loops whose iterations are independent:
 * shared inputs read-only, each index written by exactly
 * one band.
 */
object ParallelRunner {

    private val cores = Runtime.getRuntime().availableProcessors()

    private val pool = if (cores > 1) {
        Executors.newFixedThreadPool(cores) { r ->
            Thread(r, "rawlab-parallel").apply { isDaemon = true }
        }
    } else {
        null
    }

    /** Below this many pixels, inline execution wins. */
    private const val MIN_PARALLEL_PIXELS = 262144

    fun runRanges(total: Int, block: (Int, Int) -> Unit) {
        runRanges(total, MIN_PARALLEL_PIXELS, block)
    }

    /**
     * Like [runRanges] with a caller-chosen parallel threshold,
     * for loops whose index is not a pixel count (for example
     * the row range of a resampling pass, where each row costs
     * a full image width of work).
     */
    fun runRanges(total: Int, minParallel: Int, block: (Int, Int) -> Unit) {
        val p = pool
        if (p == null || total < minParallel) {
            block(0, total)
            return
        }
        val bands = minOf(cores, 8)
        val chunk = (total + bands - 1) / bands
        val latch = CountDownLatch(bands)
        val failure = AtomicReference<Throwable?>(null)
        var from = 0
        repeat(bands) {
            val start = from
            val end = minOf(total, start + chunk)
            from = end
            if (start >= end) {
                latch.countDown()
            } else {
                p.execute {
                    try {
                        block(start, end)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
        }
        latch.await()
        failure.get()?.let { throw it }
    }
}
