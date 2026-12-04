package com.androidface.detection

import android.content.Context
import android.os.Handler
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.LivenessPacket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal class LivenessWorker(
    private val context: Context, private val worker: Handler, private val watchdogHandler: Handler
) {
    class Work(val frame: FrameHeader, val indices: IntArray, val valid: BooleanArray)

    // The detection thread hands over these buffers before releasing the source frame.
    private val occupied = AtomicBoolean(false)
    private val inputs = Array(FACES_PER_SAMPLE) { FloatArray(3 * LIVENESS_PIXELS) }
    private val recovery = LivenessRecovery(context)
    @Volatile private var retryAfterNs = elapsedRealtimeNanos() + recovery.retryDelayMs() * 1_000_000
    private var lastGeneration = -1L
    private var lastSession = -1L
    private var nextFace = 0
    private var model: MiniFasModel? = null
    val waitingToRetry get() = elapsedRealtimeNanos() < retryAfterNs

    fun prepare(frame: FrameHeader, pixels: ByteBuffer, faces: FloatArray, rgb: IntArray): Work? {
        val count = faces.size / FACE_FIELDS
        if (count !in 1..32 || waitingToRetry || !occupied.compareAndSet(false, true)) {
            return null
        }
        try {
            if (lastGeneration != frame.generation || lastSession != frame.cameraSessionId) {
                lastGeneration = frame.generation
                lastSession = frame.cameraSessionId
                nextFace = 0
            }
            val indices = IntArray(minOf(count, FACES_PER_SAMPLE)) { (nextFace + it) % count }
            nextFace = (nextFace + indices.size) % count
            val input = LivenessInput(frame, pixels, rgb)
            val valid = BooleanArray(indices.size) { slot ->
                input.write(faces, indices[slot] * FACE_FIELDS, inputs[slot])
            }
            return Work(frame, indices, valid)
        } catch (failure: Exception) {
            discard()
            Log.w(TAG, "MiniFASNetV2 crop failed", failure)
            return null
        }
    }

    fun submit(work: Work, connected: () -> Boolean, publish: (LivenessPacket) -> Unit) {
        if (!worker.post {
            try {
                if (!connected() || elapsedRealtimeNanos() - work.frame.analyzerEntryNs >= LIVENESS_MAX_AGE_NS) {
                    return@post
                }
                val result = traced("AndroidFace MiniFASNetV2") { run(work) }
                if (result != null && connected()) publish(result)
            } finally {
                discard()
            }
        }) discard()
    }

    fun discard() {
        inputs.forEach { it.fill(0f) }
        occupied.set(false)
    }

    fun close() {
        worker.post {
            if (model != null) withWatchdog { closeModel() }
        }
    }

    private fun run(work: Work): LivenessPacket? {
        val result = LivenessPacket().apply {
            generation = work.frame.generation
            cameraSessionId = work.frame.cameraSessionId
            frameId = work.frame.frameId
            faceIndices = work.indices
            risks = FloatArray(work.indices.size) { Float.NaN }
        }
        if (work.valid.none { it }) return result
        return withWatchdog {
            try {
                val session = model ?: MiniFasModel(context).also { model = it }
                for (index in work.indices.indices) {
                    if (work.valid[index]) result.risks[index] = session.attackRisk(inputs[index])
                }
            } catch (failure: Exception) {
                fail(result, failure)
            } catch (failure: LinkageError) {
                fail(result, failure)
            }
            result
        }
    }

    private inline fun <T : Any> withWatchdog(action: () -> T): T? {
        val active = AtomicBoolean(true)
        val watchdog = Runnable {
            if (active.compareAndSet(true, false)) {
                try {
                    Log.e(TAG, "MiniFASNetV2 native call stalled; restarting the AI process")
                    if (!recovery.recordWatchdogRestart()) Log.e(TAG, "Could not persist liveness restart cause")
                } finally {
                    Process.killProcess(Process.myPid())
                }
            }
        }
        watchdogHandler.postDelayed(watchdog, NATIVE_TIMEOUT_MS)
        return try {
            action().takeIf { active.compareAndSet(true, false) }
        } finally {
            active.set(false)
            watchdogHandler.removeCallbacks(watchdog)
        }
    }

    private fun fail(result: LivenessPacket, failure: Throwable) {
        result.failed = true
        result.risks.fill(Float.NaN)
        retryAfterNs = elapsedRealtimeNanos() + 2_000_000_000L
        Log.w(TAG, "MiniFASNetV2 inference unavailable", failure)
        closeModel()
    }

    private fun closeModel() {
        runCatching { model?.close() }.onFailure { Log.w(TAG, "MiniFASNetV2 close failed", it) }
        model = null
    }

    private companion object {
        const val FACES_PER_SAMPLE = 3
        const val NATIVE_TIMEOUT_MS = 5_000L
        const val TAG = "AndroidFaceLiveness"
    }
}

internal const val LIVENESS_MAX_AGE_NS = 900_000_000L
