package com.assistant

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Passive OS memory-trim responder.
 * Replaces the old 3-second System.gc()/System.runFinalization() polling storm
 * (which continuously stalled ART and fought kswapd during eFootball matches on
 * 4 GB HyperOS 4) with bounded, cooldown-gated eviction of non-essential caches.
 */
class MemoryStabilityOptimizer(
    private val context: Context
) : ComponentCallbacks2 {

    private val isInitialized = AtomicBoolean(false)
    private val lastEvictMs = AtomicLong(0L)

    companion object {
        private const val EVICT_COOLDOWN_MS = 60_000L
    }

    fun initialize() {
        if (isInitialized.compareAndSet(false, true)) {
            context.registerComponentCallbacks(this)
        }
    }

    fun isInitialized(): Boolean = isInitialized.get()

    fun terminate() {
        if (isInitialized.compareAndSet(true, false)) {
            try { context.unregisterComponentCallbacks(this) } catch (_: Throwable) { }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                evictCachesWithCooldown()
            }
            else -> Unit
        }
    }

    @Deprecated("onLowMemory is deprecated in the platform; this override exists only to receive the callback.")
    override fun onLowMemory() {
        evictCachesWithCooldown()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // No memory action required for configuration changes
    }

    private fun evictCachesWithCooldown() {
        val now = System.currentTimeMillis()
        val prev = lastEvictMs.get()
        if (now - prev < EVICT_COOLDOWN_MS) return
        if (!lastEvictMs.compareAndSet(prev, now)) return
        try {
            NonEssentialCacheEvictor.evict()
        } catch (_: Throwable) { }
    }
}
