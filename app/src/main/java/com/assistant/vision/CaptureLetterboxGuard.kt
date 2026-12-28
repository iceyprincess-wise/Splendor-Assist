package com.assistant.vision

import java.nio.ByteBuffer

/**
 * Zero-allocation watchdog for Android 14+/HyperOS stuck-portrait MediaProjection surfaces.
 *
 * When a portrait VirtualDisplay (e.g. 216x480) fails to reconfigure its SurfaceFlinger
 * projection matrix after rotating into a landscape ImageReader (e.g. 480x216), the
 * landscape screen is rendered letterboxed into x in [0, height] and y in [~0.83h, h],
 * leaving the entire right region x in [height + 10, width - 8] solid black (RGB <= 2).
 *
 * Detects that exact signature over consecutive landscape frames so OverlayService can
 * detach the surface, force-nudge VirtualDisplay.resize(), and rebind cleanly.
 */
object CaptureLetterboxGuard {

    data class HealthSnapshot(
        val stuckFrame: Boolean,
        val shouldHeal: Boolean,
        val streak: Int,
        val rightLit: Int,
        val leftLit: Int,
        val attempts: Int
    )

    internal const val TRIGGER_STREAK = 10
    internal const val HEAL_COOLDOWN_MS = 4000L
    internal const val MAX_HEAL_ATTEMPTS = 4

    private val lock = Any()
    private var consecutiveStuck = 0
    private var healAttempts = 0
    private var lastHealMs = 0L
    private var lastWidth = 0
    private var lastHeight = 0

    @Volatile
    private var currentlyStuck = false

    fun isCurrentlyStuck(): Boolean = currentlyStuck

    fun reset() {
        synchronized(lock) {
            consecutiveStuck = 0
            healAttempts = 0
            lastHealMs = 0L
            lastWidth = 0
            lastHeight = 0
            currentlyStuck = false
        }
    }

    fun onSurfaceRecreated(width: Int, height: Int, resetAttempts: Boolean) {
        synchronized(lock) {
            consecutiveStuck = 0
            currentlyStuck = false
            if (resetAttempts || width != lastWidth || height != lastHeight) {
                healAttempts = 0
                lastHealMs = 0L
            }
            lastWidth = width
            lastHeight = height
        }
    }

    /**
     * Samples a tiny fixed grid (~60 pixels, < 0.01 ms) on landscape RGBA buffers.
     * Returns [HealthSnapshot.shouldHeal] == true only when the right region beyond the
     * portrait width (`x >= height + 10`) is completely black (`r,g,b <= 2`) while the
     * left portrait column (`x < height - 8`) contains real non-black pixels for
     * [TRIGGER_STREAK] consecutive frames.
     */
    fun inspect(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        nowMs: Long = System.currentTimeMillis()
    ): HealthSnapshot {
        // Only meaningful on landscape frames where width substantially exceeds height.
        if (width <= height + 40 || width < 200 || height < 100 ||
            pixelStride < 3 || rowStride < width * pixelStride
        ) {
            synchronized(lock) {
                consecutiveStuck = 0
                currentlyStuck = false
            }
            return HealthSnapshot(false, false, 0, 0, 0, healAttempts)
        }

        val limit = buffer.limit()
        val rightX0 = (height + 10).coerceIn(0, width - 1)
        val rightX1 = (width - 8).coerceAtLeast(rightX0 + 1)
        val yTop = 8.coerceAtMost(height - 1)
        val yBot = (height - 8).coerceAtLeast(yTop + 1)

        var rightLit = 0
        var rightSamples = 0
        val rCols = 6
        val rRows = 4
        for (ry in 0 until rRows) {
            val y = yTop + ((yBot - yTop) * ry) / (rRows - 1).coerceAtLeast(1)
            val rowBase = y.toLong() * rowStride
            for (rx in 0 until rCols) {
                val x = rightX0 + ((rightX1 - rightX0) * rx) / (rCols - 1).coerceAtLeast(1)
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    rightSamples++
                    if (r > 2 || g > 2 || b > 2) {
                        rightLit++
                    }
                }
            }
        }

        // Fast exit on every healthy landscape frame: right half has real rendered content.
        if (rightSamples == 0 || rightLit > 0) {
            synchronized(lock) {
                consecutiveStuck = 0
                currentlyStuck = false
            }
            return HealthSnapshot(false, false, 0, rightLit, 0, healAttempts)
        }

        // Right half is 100% solid black (0/24). Check whether the left portrait column
        // (and specifically the bottom-left letterbox band y in [0.85h..h-3]) has live pixels.
        val leftX0 = 8.coerceAtMost(height - 1)
        val leftX1 = (height - 8).coerceAtLeast(leftX0 + 1)
        var leftLit = 0

        // Broad left portrait column (6x4 = 24 points)
        for (ly in 0 until 4) {
            val y = yTop + ((yBot - yTop) * ly) / 3
            val rowBase = y.toLong() * rowStride
            for (lx in 0 until 6) {
                val x = leftX0 + ((leftX1 - leftX0) * lx) / 5
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val sum = (buffer.get(off).toInt() and 0xFF) +
                        (buffer.get(off + 1).toInt() and 0xFF) +
                        (buffer.get(off + 2).toInt() and 0xFF)
                    if (sum >= 24) leftLit++
                }
            }
        }

        // Targeted bottom-left letterbox sliver (6x2 = 12 points for 16:9..22:9 letterboxed games)
        val sliverY0 = (height * 0.86f).toInt().coerceIn(0, height - 1)
        val sliverY1 = (height - 3).coerceAtLeast(sliverY0)
        for (sy in 0 until 2) {
            val y = if (sy == 0) sliverY0 else sliverY1
            val rowBase = y.toLong() * rowStride
            for (lx in 0 until 6) {
                val x = leftX0 + ((leftX1 - leftX0) * lx) / 5
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val sum = (buffer.get(off).toInt() and 0xFF) +
                        (buffer.get(off + 1).toInt() and 0xFF) +
                        (buffer.get(off + 2).toInt() and 0xFF)
                    if (sum >= 24) leftLit++
                }
            }
        }

        val stuckNow = leftLit >= 2
        synchronized(lock) {
            if (!stuckNow) {
                consecutiveStuck = 0
                currentlyStuck = false
                return HealthSnapshot(false, false, 0, rightLit, leftLit, healAttempts)
            }
            consecutiveStuck++
            currentlyStuck = consecutiveStuck >= TRIGGER_STREAK
            val canHeal = currentlyStuck &&
                healAttempts < MAX_HEAL_ATTEMPTS &&
                (lastHealMs == 0L || nowMs - lastHealMs >= HEAL_COOLDOWN_MS)
            if (canHeal) {
                healAttempts++
                lastHealMs = nowMs
            }
            return HealthSnapshot(
                stuckFrame = true,
                shouldHeal = canHeal,
                streak = consecutiveStuck,
                rightLit = rightLit,
                leftLit = leftLit,
                attempts = healAttempts
            )
        }
    }
}
