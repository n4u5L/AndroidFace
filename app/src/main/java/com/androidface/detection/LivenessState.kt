package com.androidface.detection

import com.androidface.ipc.FrameHeader
import com.androidface.ipc.LivenessPacket
import com.androidface.recognition.FaceTracks
import kotlin.math.expm1

internal data class LivenessJudgment(val risk: Float, val sourceNs: Long) {
    val attack: Boolean get() = risk >= ATTACK_THRESHOLD

    private companion object {
        // Initial binary decision point pending calibration on phone presentations.
        const val ATTACK_THRESHOLD = 0.5f
    }
}

internal class LivenessState {
    private data class Observation(val frame: FrameHeader, val tracks: List<FaceTracks.Slot>)

    private val tracker = FaceTracks(maxGapNs = 450_000_000L, minIoU = 0.55f)
    private val observations = ArrayDeque<Observation>()
    private val history = mutableMapOf<Long, LivenessJudgment>()
    private var lastSampleFrame = 0L

    fun clear() {
        tracker.clear()
        observations.clear()
        history.clear()
        lastSampleFrame = 0L
    }

    fun observe(frame: FrameHeader, faces: FloatArray) {
        val previous = observations.lastOrNull()?.frame
        if (previous != null && (previous.generation != frame.generation ||
                previous.cameraSessionId != frame.cameraSessionId || previous.rotation != frame.rotation ||
                previous.width != frame.width || previous.height != frame.height ||
                previous.cropLeft != frame.cropLeft || previous.cropTop != frame.cropTop ||
                previous.cropRight != frame.cropRight || previous.cropBottom != frame.cropBottom)
        ) clear()
        val tracks = tracker.update(faces, frame.analyzerEntryNs)
        val active = tracks.mapNotNull { it.track }.toSet()
        history.keys.retainAll(active)
        while (observations.isNotEmpty() && (observations.size >= MAX_OBSERVATIONS ||
                frame.analyzerEntryNs - observations.first().frame.analyzerEntryNs >= LIVENESS_MAX_AGE_NS)
        ) {
            observations.removeFirst()
        }
        observations.addLast(Observation(frame, tracks))
    }

    fun accept(result: LivenessPacket, now: Long): Boolean {
        if (result.frameId <= lastSampleFrame) return false
        val source = observations.firstOrNull {
            it.frame.generation == result.generation && it.frame.cameraSessionId == result.cameraSessionId &&
                it.frame.frameId == result.frameId
        } ?: return false
        val time = source.frame.analyzerEntryNs
        if (now - time !in 0 until LIVENESS_MAX_AGE_NS) return false
        lastSampleFrame = result.frameId
        if (result.failed) {
            history.clear()
            return true
        }
        val indices = result.faceIndices ?: return false
        val risks = result.risks ?: return false
        if (indices.size != risks.size) return false
        val active = observations.last().tracks.mapNotNull { it.track }.toSet()
        for (index in indices.indices) {
            val track = source.tracks.getOrNull(indices[index])?.track ?: continue
            if (track !in active) continue
            val risk = risks[index]
            if (risk !in 0f..1f) {
                history.remove(track)
                continue
            }
            val previous = history[track]
            val elapsed = previous?.let { time - it.sourceNs }
            val filtered = if (previous != null && elapsed != null && elapsed in 1 until LIVENESS_MAX_AGE_NS) {
                val weight = -expm1(-elapsed.toDouble() / SMOOTHING_NS)
                (previous.risk + weight * (risk - previous.risk)).toFloat()
            } else risk
            history[track] = LivenessJudgment(filtered, time)
        }
        return true
    }

    fun judgments(frame: FrameHeader, now: Long): List<LivenessJudgment?> {
        val current = observations.lastOrNull()?.takeIf { it.frame === frame } ?: return emptyList()
        return current.tracks.map { slot ->
            history[slot.track]?.takeIf { now - it.sourceNs in 0 until LIVENESS_MAX_AGE_NS }
        }
    }

    private companion object {
        const val MAX_OBSERVATIONS = 32
        const val SMOOTHING_NS = 180_000_000.0
    }
}
