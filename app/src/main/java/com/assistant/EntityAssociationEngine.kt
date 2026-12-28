package com.assistant

/*
 * Matches this frame's player detections to the tracks we already know.
 *
 * REPAIRED (Task B): the old pass consumed a track's nearest detection even
 * when it was far outside the association gate - the detection vanished
 * (no new track) while the old track coasted on as a ghost, and the
 * mutate-while-scanning duplicate sweep could delete BOTH tracks of an
 * equal-confidence pair or neither. Together with the tracker's zombie
 * refresh these bugs inflated the tracked count to impossible numbers
 * (55v51 on a 22-man pitch), which made VisionTrust reject the frame -
 * so the WHOLE contributor stack sat gated off for ~97% of frames.
 *
 * Now: the distance gate is applied BEFORE a detection is consumed,
 * duplicate merging is deterministic (stronger wins, fresher breaks ties),
 * and the association distances are fixed literals, not live-tuned.
 *
 * Q68-33 (batch 5b, QD-9): moved here from DefensiveLineResult.kt, where
 * it lived as a merged-file footer. This note documents THIS engine; the
 * copy in DefensiveLineResult.kt is deleted, not duplicated.
 */






































import com.assistant.runtime.*


























import kotlin.math.*


import kotlin.math.atan2










import kotlin.math.sqrt














object EntityAssociationEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "EntityAssociationEngine")

    private var nextTrackId = 1
    @Volatile private var lastCameraPanX = 0f
    @Volatile private var lastCameraPanY = 0f

    fun cameraPanX(): Float = lastCameraPanX
    fun cameraPanY(): Float = lastCameraPanY

    /**
     * Test hook (no53 round): resets the spawned-track id counter and camera-pan
     * estimate so unit tests start from a known state.
     */
    fun reset() {
        nextTrackId = 1
        lastCameraPanX = 0f
        lastCameraPanY = 0f
    }

    private val MAX_ASSOCIATION_DISTANCE: Float
        get() = 120f
    private val DUPLICATE_TRACK_DISTANCE: Float
        get() = 12f

    private const val VELOCITY_SMOOTHING = 0.35f
    private const val CONFIDENCE_SMOOTHING = 0.25f

    private fun distance(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private data class MatchCandidate(
        val trackIdx: Int,
        val detIdx: Int,
        val dist: Float
    )

    fun associate(
        trackedPlayers: MutableList<TrackedPlayer>,
        detections: List<PlayerDetection>,
        frameNumber: Long
    ) {
        trackedPlayers.removeAll { !it.x.isFinite() || !it.y.isFinite() ||
            !it.velocityX.isFinite() || !it.velocityY.isFinite() || !it.confidence.isFinite() ||
            // B6: a non-finite px/s velocity poisons the same consumers.
            !it.velocityXPerSecond.isFinite() || !it.velocityYPerSecond.isFinite() }
        val maxDist = MAX_ASSOCIATION_DISTANCE
        val trackCount = trackedPlayers.size
        val matchedTrack = BooleanArray(trackCount)
        val matchedDet = BooleanArray(detections.size)

        // 1. Global nearest-pair association (strictly same-team), preventing
        //    early list-order tracks from stealing another player's detection.
        val priorPanX = lastCameraPanX
        val priorPanY = lastCameraPanY
        val hasPriorPan = priorPanX != 0f || priorPanY != 0f
        val candidates = ArrayList<MatchCandidate>(minOf(trackCount * 4, 256))
        for (ti in 0 until trackCount) {
            val track = trackedPlayers[ti]
            val predX = track.x + track.velocityX.coerceIn(-25f, 25f)
            val predY = track.y + track.velocityY.coerceIn(-25f, 25f)
            val panPredX = track.x + priorPanX
            val panPredY = track.y + priorPanY
            for (di in detections.indices) {
                val detection = detections[di]
                if (detection.isUserTeam != track.isUserTeam ||
                    !detection.x.isFinite() || !detection.y.isFinite() ||
                    !detection.confidence.isFinite() || detection.confidence <= 0f) continue
                val baseDist = minOf(
                    distance(track.x, track.y, detection.x, detection.y),
                    distance(predX, predY, detection.x, detection.y)
                )
                val d = if (hasPriorPan) {
                    minOf(baseDist, distance(panPredX, panPredY, detection.x, detection.y))
                } else {
                    baseDist
                }
                if (d <= maxDist) {
                    candidates.add(MatchCandidate(ti, di, d))
                }
            }
        }
        candidates.sortBy { it.dist }

        val panDx = ArrayList<Float>(trackCount)
        val panDy = ArrayList<Float>(trackCount)
        for (c in candidates) {
            if (matchedTrack[c.trackIdx] || matchedDet[c.detIdx]) continue
            matchedTrack[c.trackIdx] = true
            matchedDet[c.detIdx] = true
            val track = trackedPlayers[c.trackIdx]
            val nearest = detections[c.detIdx]
            val prevX = track.x
            val prevY = track.y
            val dx = nearest.x - prevX
            val dy = nearest.y - prevY
            panDx.add(dx)
            panDy.add(dy)

            track.velocityX =
                track.velocityX * (1f - VELOCITY_SMOOTHING) + dx * VELOCITY_SMOOTHING
            track.velocityY =
                track.velocityY * (1f - VELOCITY_SMOOTHING) + dy * VELOCITY_SMOOTHING
            track.headingRadians = kotlin.math.atan2(track.velocityY, track.velocityX)
            track.x = nearest.x
            track.y = nearest.y
            track.confidence = (
                track.confidence * (1f - CONFIDENCE_SMOOTHING) +
                nearest.confidence * CONFIDENCE_SMOOTHING
            ).coerceIn(0f, 1f)
            track.lastSeenFrame = frameNumber
            track.isControlled = nearest.isControlled
        }

        // Estimate global broadcast camera pan from median shift of matched players.
        val hasNewPan = panDx.size >= 4
        if (hasNewPan) {
            panDx.sort()
            panDy.sort()
            val mid = panDx.size / 2
            lastCameraPanX = panDx[mid].coerceIn(-35f, 35f)
            lastCameraPanY = panDy[mid].coerceIn(-35f, 35f)
        } else {
            lastCameraPanX *= 0.5f
            lastCameraPanY *= 0.5f
        }

        // Unmatched existing tracks coast and fade.
        for (ti in 0 until trackCount) {
            if (matchedTrack[ti]) continue
            val track = trackedPlayers[ti]
            val coastVx = if (hasNewPan && kotlin.math.abs(track.velocityX) < 1f) lastCameraPanX else track.velocityX
            val coastVy = if (hasNewPan && kotlin.math.abs(track.velocityY) < 1f) lastCameraPanY else track.velocityY
            track.x += coastVx
            track.y += coastVy
            track.confidence = (track.confidence * 0.98f).coerceAtLeast(0f)
            track.isControlled = false
        }

        // 2. Detections no track claimed become new tracks.
        for (i in detections.indices) {
            if (matchedDet[i]) continue
            val detection = detections[i]
            if (!detection.x.isFinite() || !detection.y.isFinite() ||
                !detection.confidence.isFinite() || detection.confidence <= 0f) continue
            trackedPlayers.add(
                TrackedPlayer(
                    id = nextTrackId++,
                    x = detection.x,
                    y = detection.y,
                    velocityX = 0f,
                    velocityY = 0f,
                    confidence = detection.confidence,
                    isUserTeam = detection.isUserTeam,
                    isControlled = detection.isControlled,
                    lastSeenFrame = frameNumber
                )
            )
        }

        // 3. Deterministic duplicate merge protecting established track IDs.
        val dupDist = DUPLICATE_TRACK_DISTANCE
        val doomed = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<TrackedPlayer, Boolean>()
        )
        for (i in trackedPlayers.indices) {
            val a = trackedPlayers[i]
            if (a in doomed) continue
            for (j in i + 1 until trackedPlayers.size) {
                val b = trackedPlayers[j]
                if (b in doomed) continue
                if (a.isUserTeam == b.isUserTeam && distance(a.x, a.y, b.x, b.y) < dupDist) {
                    val aStale = (frameNumber - a.lastSeenFrame) > 2L
                    val bStale = (frameNumber - b.lastSeenFrame) > 2L
                    val loser = when {
                        aStale != bStale -> if (aStale) a else b
                        a.consecutiveSeen != b.consecutiveSeen ->
                            if (a.consecutiveSeen < b.consecutiveSeen) a else b
                        a.id != b.id ->
                            if (a.id > b.id) a else b
                        a.confidence != b.confidence ->
                            if (a.confidence < b.confidence) a else b
                        else -> b
                    }
                    val survivor = if (loser === a) b else a
                    survivor.confidence = maxOf(survivor.confidence, loser.confidence)
                    if (loser.isControlled) survivor.isControlled = true
                    doomed.add(loser)
                    if (loser === a) break
                }
            }
        }
        if (doomed.isNotEmpty()) {
            for (dead in doomed) {
                if (!dead.isControlled) continue
                val survivor = trackedPlayers.firstOrNull {
                    it !in doomed && it.isUserTeam == dead.isUserTeam &&
                        distance(it.x, it.y, dead.x, dead.y) < dupDist
                }
                if (survivor != null) survivor.isControlled = true
            }
            val it = trackedPlayers.iterator()
            while (it.hasNext()) {
                if (it.next() in doomed) it.remove()
            }
        }
    }
}

/* ========
FPSMonitor
======== */
