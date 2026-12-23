package com.assistant.execution

// F49_PATCH_V1.execution

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.latency.AntiLatencyHub
import com.assistant.latency.EngineAntiLatency
import com.assistant.runtime.PassMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.atomic.AtomicBoolean

private val executionActionIdSeq = AtomicLong(0L)
internal fun nextExecutionActionId(): String = "ACT-${executionActionIdSeq.incrementAndGet()}"

enum class ExecutionSource {
    SMART_ASSIST,
    GOALKEEPER,
    INTERCEPTION,
    STUTTER
}

data class GestureIntentEnvelope(
    val gestureId: Long,
    val createdAtElapsedMs: Long,
    val lastActivityElapsedMs: Long
) {
    fun isExpired(nowElapsedMs: Long): Boolean =
        nowElapsedMs - lastActivityElapsedMs > 160L || nowElapsedMs - createdAtElapsedMs > 320L
}

data class ExecutionRequest(
    val source: ExecutionSource,
    val phase: Int,
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val duration: Long,
    val gestureEnvelope: GestureIntentEnvelope? = null,
    val createdAtNanos: Long = System.nanoTime(),
    val aimMotion: AimMotion? = null,
    val actionClass: com.assistant.runtime.ActionClass? = null,
    val actionId: String = nextExecutionActionId(),
    var busAccepted: Boolean = false,
    var busConsumed: Boolean = false,
    val engine: String = "",
    val passMode: PassMode = PassMode.DIRECT_TO_TARGET,
    val targetEntityId: Int? = null,
    val buttonHubTriggered: Boolean = false,
    val bypassOverFinger: Boolean = false
)

data class BusStatistics(
    val acceptedCount: Long = 0,
    val consumedCount: Long = 0,
    val pendingCount: Int = 0,
    val stoppedDrops: Long = 0,
    val uiBlockedDrops: Long = 0,
    val invalidDrops: Long = 0,
    val staleDrops: Long = 0,
    val capacityDrops: Long = 0,
    val reservationDrops: Long = 0,
    val ttlForceReleases: Long = 0,
    val aimNullCompensations: Long = 0
)

object CentralExecutionBus {

    val antiLatency = EngineAntiLatency(
        engineName = "CentralExecutionBus",
        maxFrameAgeMs = 145L,
        maxComputeBudgetMs = 2f,
        emergencyExempt = true
    )

    private const val RING_CAPACITY = 1024L
    private const val MASK = RING_CAPACITY - 1L

    private class RingBuffer {
        val buffer = AtomicReferenceArray<ExecutionRequest>(RING_CAPACITY.toInt())
        val writeCursor = AtomicLong(0)
        val readCursor = AtomicLong(0)
    }

    private val highRing = RingBuffer() // GK, Intercept
    private val medRing = RingBuffer()  // SmartAssist
    private val lowRing = RingBuffer()  // Stutter

    private val accepted = AtomicLong(0L)
    private val consumed = AtomicLong(0L)
    private val stoppedDrops = AtomicLong(0L)
    private val uiBlockedDrops = AtomicLong(0L)
    private val invalidDrops = AtomicLong(0L)
    private val staleDrops = AtomicLong(0L)
    private val capacityDrops = AtomicLong(0L)
    private val reservationDrops = AtomicLong(0L)
    private val ttlForceReleases = AtomicLong(0L)
    private val aimNullCompensations = AtomicLong(0L)
    private val running = AtomicBoolean(true)

    private const val STATS_UPDATE_INTERVAL_MS = 100L
    private val lastStatsUpdate = AtomicLong(0L)
    @Volatile private var lastDropLogMs = 0L

    private val _statistics = MutableStateFlow(BusStatistics())
    val statistics: StateFlow<BusStatistics> = _statistics.asStateFlow()

    private val reservations = mutableMapOf<Pair<ExecutionSource, Int>, String>()
    private val reservationSinceNanos = mutableMapOf<Pair<ExecutionSource, Int>, Long>()
    private const val RESERVATION_TTL_GRACE_MS = 185L
    @Volatile var onSubmitWake: (() -> Unit)? = null

    private fun logDropThrottled(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastDropLogMs >= 500L) {
            lastDropLogMs = now
            RuntimeLogger.log(message, "CentralExecutionBus")
        }
    }

    @Synchronized fun complete(actionId: String) {
        val it = reservations.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value == actionId) {
                val key = entry.key
                it.remove()
                reservationSinceNanos.remove(key)
            }
        }
    }

    @Synchronized fun submit(request: ExecutionRequest): Boolean {
        val runningNow = running.get()
        val uiBlocked = UiExecutionGate.blocked()
        if (!runningNow) {
            stoppedDrops.incrementAndGet()
            AntiLatencyHub.recordDropped(stale = false)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-stopped")
            logDropThrottled("CentralExecutionBus submit dropped: stopped running=false uiBlocked=$uiBlocked source=${request.source} phase=${request.phase} actionId=${request.actionId}")
            return false
        }
        if (uiBlocked) {
            uiBlockedDrops.incrementAndGet()
            AntiLatencyHub.recordDropped(stale = false)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-ui-blocked")
            logDropThrottled("CentralExecutionBus submit dropped: ui-blocked running=true uiBlocked=true reason=${UiExecutionGate.reason} source=${request.source} phase=${request.phase} actionId=${request.actionId}")
            return false
        }
        val nowNanos = System.nanoTime()
        if (!requestIsValid(request, nowNanos)) {
            invalidDrops.incrementAndGet()
            AntiLatencyHub.recordDropped(stale = false)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-invalid")
            logDropThrottled("CentralExecutionBus submit dropped: invalid source=${request.source} phase=${request.phase} actionId=${request.actionId}")
            return false
        }
        if (requestIsStale(request, nowNanos)) {
            staleDrops.incrementAndGet()
            AntiLatencyHub.recordDropped(stale = true)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-stale-submit")
            logDropThrottled("CentralExecutionBus submit dropped: stale source=${request.source} phase=${request.phase} actionId=${request.actionId}")
            return false
        }

        discardStaleHeads(highRing)
        discardStaleHeads(medRing)
        discardStaleHeads(lowRing)
        sweepExpiredReservations(nowNanos)
        val key = request.source to request.phase
        if (reservations.containsKey(key)) {
            reservationDrops.incrementAndGet()
            val holderActionId = reservations[key]
            val holderAgeMs = (nowNanos - (reservationSinceNanos[key] ?: nowNanos)) / 1_000_000L
            AntiLatencyHub.recordDropped(stale = false)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-reservation")
            logDropThrottled("CentralExecutionBus submit dropped: reservation source=${request.source} phase=${request.phase} actionId=${request.actionId} holder=$holderActionId holderAgeMs=$holderAgeMs")
            return false
        }
        val ring = when (request.source) {
            ExecutionSource.GOALKEEPER, ExecutionSource.INTERCEPTION -> highRing
            ExecutionSource.SMART_ASSIST -> medRing
            ExecutionSource.STUTTER -> lowRing
        }

        while (true) {
            val writePos = ring.writeCursor.get()
            val readPos = ring.readCursor.get()

            if (writePos - readPos >= RING_CAPACITY) {
                capacityDrops.incrementAndGet()
                AntiLatencyHub.recordDropped(stale = false)
                AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-capacity")
                logDropThrottled("CentralExecutionBus submit dropped: capacity source=${request.source} phase=${request.phase} actionId=${request.actionId}")
                return false
            }

            if (ring.writeCursor.compareAndSet(writePos, writePos + 1)) {
                reservations[key] = request.actionId
                reservationSinceNanos[key] = nowNanos
                request.busAccepted = true
                ring.buffer.set((writePos and MASK).toInt(), request)
                accepted.incrementAndGet()
                updateStatistics()
                try { onSubmitWake?.invoke() } catch (_: Throwable) { }
                return true
            }
        }
    }

    @Synchronized fun consume(): ExecutionRequest? {
        if (UiExecutionGate.blocked()) { clearPending(); return null }
        consumeFrom(highRing)?.let { return it }
        consumeFrom(medRing)?.let { return it }
        return consumeFrom(lowRing)
    }

    private fun consumeFrom(ring: RingBuffer): ExecutionRequest? {
        while (true) {
            val readPos = ring.readCursor.get()
            val writePos = ring.writeCursor.get()
            if (readPos >= writePos) return null // Empty

            val index = (readPos and MASK).toInt()
            val request = ring.buffer.get(index)
            if (request == null) return null // In-flight write, do not skip slot

            if (ring.readCursor.compareAndSet(readPos, readPos + 1)) {
                ring.buffer.compareAndSet(index, request, null)
                if (requestIsStale(request)) {
                    complete(request.actionId)
                    staleDrops.incrementAndGet()
                    AntiLatencyHub.recordDropped(stale = true)
                    AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-stale-consume")
                    continue // Drop stale and try next
                }
                consumed.incrementAndGet()
                request.busConsumed = true
                updateStatistics()
                val point = request.aimMotion?.endpoint(request.startX, request.startY, System.nanoTime())
                if (point == null && request.aimMotion != null) {
                    aimNullCompensations.incrementAndGet()
                    RuntimeLogger.log("CentralExecutionBus: AimMotion.endpoint returned null, executing uncompensated actionId=${request.actionId}", "CentralExecutionBus")
                }
                return if (point == null) request else request.copy(endX = point.first, endY = point.second)
            }
        }
    }

    private fun discardStaleHeads(ring: RingBuffer) {
        while (ring.readCursor.get() < ring.writeCursor.get()) {
            val index = (ring.readCursor.get() and MASK).toInt()
            val request = ring.buffer.get(index) ?: break
            if (!requestIsStale(request)) break
            ring.buffer.set(index, null)
            ring.readCursor.incrementAndGet()
            complete(request.actionId)
            staleDrops.incrementAndGet()
            AntiLatencyHub.recordDropped(stale = true)
            AntiLatencyHub.notifyActionCancelled(request.actionId, "bus-stale-head")
        }
    }

    private fun sweepExpiredReservations(nowNanos: Long) {
        if (reservationSinceNanos.isEmpty()) return
        val it = reservationSinceNanos.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val key = entry.key
            val sinceNanos = entry.value
            val ageMs = (nowNanos - sinceNanos) / 1_000_000L
            if (ageMs > maxAgeMs(key.first) + RESERVATION_TTL_GRACE_MS) {
                val holderActionId = reservations.remove(key)
                it.remove()
                ttlForceReleases.incrementAndGet()
                if (holderActionId != null) {
                    AntiLatencyHub.notifyActionCancelled(holderActionId, "bus-reservation-ttl")
                    RuntimeLogger.log("CentralExecutionBus reservation TTL force-release source=${key.first} phase=${key.second} actionId=$holderActionId holderAgeMs=$ageMs", "CentralExecutionBus")
                }
            }
        }
    }

    @Synchronized fun peekSource(): ExecutionSource? {
        discardStaleHeads(highRing)
        discardStaleHeads(medRing)
        discardStaleHeads(lowRing)
        val hRead = highRing.readCursor.get()
        if (hRead < highRing.writeCursor.get()) {
            val req = highRing.buffer.get((hRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.source
        }
        val mRead = medRing.readCursor.get()
        if (mRead < medRing.writeCursor.get()) {
            val req = medRing.buffer.get((mRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.source
        }
        val lRead = lowRing.readCursor.get()
        if (lRead < lowRing.writeCursor.get()) {
            val req = lowRing.buffer.get((lRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.source
        }
        return null
    }

    @Synchronized fun peekActionClass(): com.assistant.runtime.ActionClass? {
        discardStaleHeads(highRing)
        discardStaleHeads(medRing)
        discardStaleHeads(lowRing)
        val hRead = highRing.readCursor.get()
        if (hRead < highRing.writeCursor.get()) {
            val req = highRing.buffer.get((hRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.actionClass
        }
        val mRead = medRing.readCursor.get()
        if (mRead < medRing.writeCursor.get()) {
            val req = medRing.buffer.get((mRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.actionClass
        }
        val lRead = lowRing.readCursor.get()
        if (lRead < lowRing.writeCursor.get()) {
            val req = lowRing.buffer.get((lRead and MASK).toInt())
            if (req != null && !requestIsStale(req)) return req.actionClass
        }
        return null
    }

    @Synchronized fun start() { running.set(true); RuntimeLogger.log("CentralExecutionBus started", "CentralExecutionBus"); updateStatistics(force = true) }

    @Synchronized fun stop(reason: String = "unspecified") {
        RuntimeLogger.log("CentralExecutionBus stopped reason=$reason", "CentralExecutionBus")
        running.set(false)
        drainAndNotify(highRing, "bus-stop")
        drainAndNotify(medRing, "bus-stop")
        drainAndNotify(lowRing, "bus-stop")
        reservations.clear()
        reservationSinceNanos.clear()
        GestureBudgetGate.clearDeferred()
        GestureBudgetGate.resetPacing()
        updateStatistics(force = true)
    }

    @Synchronized fun clearPending() {
        drainAndNotify(highRing, "bus-clear")
        drainAndNotify(medRing, "bus-clear")
        drainAndNotify(lowRing, "bus-clear")
        GestureBudgetGate.clearDeferred()
        GestureBudgetGate.resetPacing()
        updateStatistics(force = true)
    }

    private fun drainAndNotify(ring: RingBuffer, reason: String) {
        while (ring.readCursor.get() < ring.writeCursor.get()) {
            val req = ring.buffer.getAndSet((ring.readCursor.getAndIncrement() and MASK).toInt(), null)
            if (req != null) {
                complete(req.actionId)
                stoppedDrops.incrementAndGet()
                AntiLatencyHub.notifyActionCancelled(req.actionId, reason)
            }
        }
    }

    fun pendingCount(): Int {
        var count = 0
        count += maxOf(0, (highRing.writeCursor.get() - highRing.readCursor.get()).toInt())
        count += maxOf(0, (medRing.writeCursor.get() - medRing.readCursor.get()).toInt())
        count += maxOf(0, (lowRing.writeCursor.get() - lowRing.readCursor.get()).toInt())
        return count
    }

    private fun updateStatistics(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val last = lastStatsUpdate.get()
        if (force || now - last >= STATS_UPDATE_INTERVAL_MS) {
            if (force || lastStatsUpdate.compareAndSet(last, now)) {
                _statistics.value = BusStatistics(
                    acceptedCount = accepted.get(), consumedCount = consumed.get(),
                    pendingCount = pendingCount(),
                    stoppedDrops = stoppedDrops.get(), uiBlockedDrops = uiBlockedDrops.get(),
                    invalidDrops = invalidDrops.get(),
                    staleDrops = staleDrops.get(), capacityDrops = capacityDrops.get(),
                    reservationDrops = reservationDrops.get(),
                    ttlForceReleases = ttlForceReleases.get(),
                    aimNullCompensations = aimNullCompensations.get()
                )
            }
        }
    }

    private fun requestIsValid(req: ExecutionRequest, nowNanos: Long = System.nanoTime()): Boolean =
        req.phase >= 0 && req.startX.isFinite() && req.startY.isFinite() &&
        req.endX.isFinite() && req.endY.isFinite() && req.duration > 0L &&
        req.createdAtNanos <= nowNanos

    fun maxAgeMs(source: ExecutionSource): Long = when (source) {
        ExecutionSource.GOALKEEPER -> 165L
        ExecutionSource.INTERCEPTION -> 165L
        ExecutionSource.SMART_ASSIST -> 145L
        ExecutionSource.STUTTER -> 185L
    }

    private fun requestIsStale(req: ExecutionRequest, nowNanos: Long = System.nanoTime()): Boolean {
        val envelope = req.gestureEnvelope
        if (envelope != null && envelope.isExpired(android.os.SystemClock.elapsedRealtime())) return true
        return nowNanos - req.createdAtNanos > maxAgeMs(req.source) * 1_000_000L
    }
}
