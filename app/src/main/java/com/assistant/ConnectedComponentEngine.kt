package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object ConnectedComponentEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ConnectedComponentEngine")

    class Blob(
        var minX: Int,
        var minY: Int,
        var maxX: Int,
        var maxY: Int,
        var pixelCount: Int,
        var averageRed: Float,
        var averageGreen: Float,
        var averageBlue: Float
    )

    private val OFFSETS = arrayOf(
        -1 to -1, 0 to -1, 1 to -1,
        -1 to  0,          1 to  0,
        -1 to  1, 0 to  1, 1 to  1
    )

    // Reusable queue to prevent per-component ArrayDeque allocation (Phase 3)
    private val reusableQueue = ThreadLocal.withInitial { java.util.ArrayDeque<Int>(1024) }
    private val threadLocalLookup = ThreadLocal.withInitial { HashMap<Int, Int>(2048) }
    private val threadLocalVisited = ThreadLocal.withInitial { HashSet<Int>(2048) }

    // Fix 9 (#143): IntArray-indexed lookup replaces the HashMap above on the
    // hot path. Keys are packed (x shl 16) | y, so a direct index needs a
    // stride from the frame's own bounds (two cheap scalar passes over
    // `data`, no allocation). The table is ThreadLocal + grow-only; it is
    // reset by replaying a `touched` list (O(count), no full clear) and -1
    // means "absent". The HashMap is kept as the fallback for an absurdly
    // large frame (needed > MAX_LOOKUP_ENTRIES) so a garbage geometry can
    // never OOM the table. Duplicate keys keep LAST-wins, exactly like
    // HashMap put. (The visited HashSet and the ArrayDeque<Int> queue still
    // box per pixel — same churn class, separate follow-up, not this fix.)
    private const val MAX_LOOKUP_ENTRIES = 2_000_000 // 8 MB worst case

    private class LookupTable {
        var table = IntArray(184_320) { -1 } // 288x640 real geometry
        var touched = IntArray(8192)
        var touchedCount = 0
    }

    private val threadLocalLookupTable = ThreadLocal.withInitial { LookupTable() }

    fun extract(
        buffer: FrameScanner.PixelSampleBuffer
    ): List<Blob> {
        val count = buffer.count
        if (count == 0) return emptyList()
        
        val data = buffer.data

        // Fix 9 (#143): bounds pass first (the stride comes from the frame's
        // own data, so any geometry works), then fill the IntArray table —
        // or the HashMap fallback when the frame is absurdly large.
        // The table stores the INDEX in the PixelSampleBuffer to retrieve
        // RGB values, keyed by y * stride + x.
        var frameMaxX = 0
        var frameMaxY = 0
        for (i in 0 until count) {
            val packed = data[i]
            val x = (packed shr 40 and 0xFFFF).toInt()
            val y = (packed shr 24 and 0xFFFF).toInt()
            if (x > frameMaxX) frameMaxX = x
            if (y > frameMaxY) frameMaxY = y
        }
        val stride = frameMaxX + 1
        val needed = (frameMaxX + 1).toLong() * (frameMaxY + 1)
        val useArray = needed <= MAX_LOOKUP_ENTRIES
        val lookupTable = if (useArray) threadLocalLookupTable.get()!! else null
        val lookupMap = if (useArray) null else threadLocalLookup.get()!!
        if (useArray) {
            val t = lookupTable!!
            if (t.table.size < needed) {
                t.table = IntArray(needed.toInt()) { -1 }
                t.touchedCount = 0
            } else {
                for (k in 0 until t.touchedCount) t.table[t.touched[k]] = -1
                t.touchedCount = 0
            }
            if (t.touched.size < count) t.touched = IntArray(count)
            for (i in 0 until count) {
                val packed = data[i]
                val x = (packed shr 40 and 0xFFFF).toInt()
                val y = (packed shr 24 and 0xFFFF).toInt()
                val idx = y * stride + x
                if (t.table[idx] == -1) t.touched[t.touchedCount++] = idx
                t.table[idx] = i
            }
        } else {
            val lookup = lookupMap!!
            lookup.clear()
            for (i in 0 until count) {
                val packed = data[i]
                val x = (packed shr 40 and 0xFFFF).toInt()
                val y = (packed shr 24 and 0xFFFF).toInt()
                val key = (x shl 16) or y
                lookup[key] = i
            }
        }

        val visited = threadLocalVisited.get()!!
        visited.clear()
        val blobs = ArrayList<Blob>()
        val queue = reusableQueue.get()!!

        for (i in 0 until count) {
            val packed = data[i]
            val startX = (packed shr 40 and 0xFFFF).toInt()
            val startY = (packed shr 24 and 0xFFFF).toInt()
            val startKey = (startX shl 16) or startY

            if (!visited.add(startKey))
                continue

            queue.clear()
            queue.add(startKey)

            var minX = startX
            var minY = startY
            var maxX = startX
            var maxY = startY

            val startKind = ForegroundPixel.kind((packed shr 16 and 255).toInt(), (packed shr 8 and 255).toInt(), (packed and 255).toInt())
            var pixelCount = 0
            var r = 0f
            var g = 0f
            var b = 0f

            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                
                // Fix 9 (#143): array path indexes y * stride + x (-1 =
                // absent); map path is the HashMap fallback. `ushr` recovers
                // x for all 16-bit values (shr would sign-extend past 32767).
                val idx = if (useArray) {
                    val kx = current ushr 16
                    val ky = current and 0xFFFF
                    if (kx > frameMaxX || ky > frameMaxY) -1 else lookupTable!!.table[ky * stride + kx]
                } else {
                    lookupMap!![current] ?: -1
                }
                if (idx < 0) continue
                val currentPacked = data[idx]
                
                val cx = (currentPacked shr 40 and 0xFFFF).toInt()
                val cy = (currentPacked shr 24 and 0xFFFF).toInt()
                val cr = (currentPacked shr 16 and 0xFF).toInt()
                val cg = (currentPacked shr 8 and 0xFF).toInt()
                val cb = (currentPacked and 0xFF).toInt()

                pixelCount++

                if (cx < minX) minX = cx
                if (cy < minY) minY = cy
                if (cx > maxX) maxX = cx
                if (cy > maxY) maxY = cy

                r += cr
                g += cg
                b += cb

                for ((dx, dy) in OFFSETS) {
                    val nx = cx + dx
                    val ny = cy + dy
                    val nextKey = (nx shl 16) or ny

                    if (nx < 0 || ny < 0) continue
                    // Fix 9 (#143): same two-path lookup as above.
                    val neighbor = if (useArray) {
                        if (nx > frameMaxX || ny > frameMaxY) -1 else lookupTable!!.table[ny * stride + nx]
                    } else {
                        lookupMap!![nextKey] ?: -1
                    }
                    if (neighbor < 0) continue
                    val rgb = data[neighbor]
                    if (ForegroundPixel.kind((rgb shr 16 and 255).toInt(), (rgb shr 8 and 255).toInt(), (rgb and 255).toInt()) != startKind) continue
                    if (visited.add(nextKey)) queue.add(nextKey)
                }
            }

            blobs.add(
                Blob(
                    minX = minX,
                    minY = minY,
                    maxX = maxX,
                    maxY = maxY,
                    pixelCount = pixelCount,
                    averageRed = r / pixelCount,
                    averageGreen = g / pixelCount,
                    averageBlue = b / pixelCount
                )
            )
        }

        return blobs
    }
}

/* ========
CounterPressRecognitionEngine
======== */
