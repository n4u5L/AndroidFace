package com.androidface.detection

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.RecognitionPacket
import com.androidface.recognition.RecognitionProfile
import com.androidface.recognition.RecognitionRequest
import com.androidface.recognition.RecognitionStatus
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal class EdgeWorker(private val context: Context, private val main: Handler) : AutoCloseable {
    data class Crop(val index: Int, val pixels: FloatArray)
    data class Work(val frame: FrameHeader, val packet: RecognitionPacket, val crops: List<Crop>)

    private val profile = RecognitionProfile.installed(context)
    val deferred = profile?.deferred == true
    val cachedRgb = profile?.cachedRgb == true
    private val prefs = context.getSharedPreferences("edgeface_recovery", Context.MODE_PRIVATE)
    private val blockedKey = "blocked.${profile?.modelHash}"
    private val marker = runCatching { RandomAccessFile(File(context.noBackupFilesDir, "edgeface-native-state"), "rw") }.getOrNull()
    val previousEdgeFault: Boolean = recover()
    private var model: EdgeFaceModel? = null
    private var failed = marker == null || prefs.getBoolean(blockedKey, false)
    private var lastCamera = -1L
    private var lastGeneration = -1L
    private var lastEpoch = -1L
    private var lastNs = 0L
    private var nextFace = 0

    fun prepare(frame: FrameHeader, pixels: ByteBuffer, faces: FloatArray, thermal: Int, rgbCache: IntArray?): Work? {
        if (frame.recognitionMode == RecognitionRequest.OFF) return null
        val now = elapsedRealtimeNanos()
        val params = profile
        val sameStream = lastGeneration == frame.generation && lastCamera == frame.cameraSessionId && lastEpoch == frame.recognitionEpoch
        if (sameStream &&
            now - lastNs < (params?.intervalNs ?: 300_000_000L)) return null
        if (!sameStream) nextFace = 0
        lastGeneration = frame.generation
        lastCamera = frame.cameraSessionId
        lastEpoch = frame.recognitionEpoch
        lastNs = now
        val packet = RecognitionPacket().apply {
            generation = frame.generation
            cameraSessionId = frame.cameraSessionId
            frameId = frame.frameId
            recognitionEpoch = frame.recognitionEpoch
            evaluatedIndices = IntArray(0)
            faceIndices = IntArray(0)
            embeddings = FloatArray(0)
        }
        if (params == null || failed || thermal >= 3) {
            packet.status = if (params == null || failed) RecognitionStatus.UNAVAILABLE else RecognitionStatus.THERMAL
            return Work(frame, packet, emptyList())
        }
        val crops = try {
            val count = faces.size / FACE_FIELDS
            if (count !in 1..32 || (frame.recognitionMode == RecognitionRequest.ENROLL && count != 1)) emptyList() else {
                val slots = minOf(count, params.faceLimit)
                val indices = IntArray(slots) { (nextFace + it) % count }
                nextFace = (nextFace + slots) % count
                packet.evaluatedIndices = indices
                indices.asIterable().mapNotNull { index ->
                    val offset = index * FACE_FIELDS
                    val height = if (frame.rotation % 180 == 0) faces[offset + 3] - faces[offset + 1]
                    else faces[offset + 2] - faces[offset]
                    if (faces[offset + 5].toInt() != 31 || height < params.minFaceHeight) null
                    else FaceAlignment.sample(pixels, frame, faces, offset + 6, params.maxRms, rgbCache)
                        ?.takeIf { passesQuality(it, params) }?.let { Crop(index, it) }
                }
            }
        } catch (failure: Exception) {
            Log.w(TAG, "EdgeFace crop failed", failure)
            packet.status = RecognitionStatus.ERROR
            emptyList()
        }
        packet.cropNs = elapsedRealtimeNanos() - now
        return Work(frame, packet, crops)
    }

    fun run(work: Work): RecognitionPacket {
        val result = work.packet
        if (work.crops.isEmpty() || result.status != RecognitionStatus.OK) return result
        val active = AtomicBoolean(true)
        val watchdog = Runnable {
            if (active.compareAndSet(true, false)) {
                prefs.edit().putBoolean(blockedKey, true).commit()
                Log.e(TAG, "EdgeFace native call stalled; suspending this model and restarting AI")
                Process.killProcess(Process.myPid())
            }
        }
        val start = elapsedRealtimeNanos()
        main.postDelayed(watchdog, NATIVE_TIMEOUT_MS)
        try {
            mark(Process.myPid(), System.currentTimeMillis())
            val edge = model ?: EdgeFaceModel(context, requireNotNull(profile)).also { model = it }
            val values = FloatArray(work.crops.size * EDGE_DIMENSIONS)
            for ((slot, crop) in work.crops.withIndex()) {
                edge.embed(crop.pixels).copyInto(values, slot * EDGE_DIMENSIONS)
            }
            result.faceIndices = work.crops.map { it.index }.toIntArray()
            result.embeddings = values
        } catch (failure: Exception) {
            failed = true
            result.status = RecognitionStatus.ERROR
            Log.e(TAG, "EdgeFace failed", failure)
        } catch (failure: LinkageError) {
            failed = true
            result.status = RecognitionStatus.ERROR
            Log.e(TAG, "EdgeFace runtime failed", failure)
        } finally {
            active.set(false)
            main.removeCallbacks(watchdog)
            work.crops.forEach { it.pixels.fill(0f) }
            runCatching { mark(0, 0) }
            result.runNs = elapsedRealtimeNanos() - start
        }
        return result
    }

    private fun mark(pid: Int, started: Long) {
        requireNotNull(marker).apply {
            seek(0)
            writeLong(started)
            writeInt(pid)
        }
    }

    private fun recover(): Boolean {
        val state = marker ?: return false
        val fault = runCatching {
            if (state.length() != 12L) return@runCatching false
            val started = state.readLong()
            val pid = state.readInt()
            if (pid <= 0 || started <= 0) return@runCatching false
            if (prefs.getBoolean(blockedKey, false)) return@runCatching true
            if (LivenessRecovery(context).stopped(pid, started)) return@runCatching false
            if (Build.VERSION.SDK_INT < 30) return@runCatching true
            val manager = context.getSystemService(ActivityManager::class.java)
            val reason = manager?.getHistoricalProcessExitReasons(context.packageName, pid, 3)
                ?.firstOrNull { it.timestamp >= started && it.processName == "${context.packageName}:ai" }
            reason == null || reason.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                (reason.reason == ApplicationExitInfo.REASON_SIGNALED && reason.status in setOf(4, 6, 7, 8, 11))
        }.getOrDefault(false)
        if (fault) prefs.edit().putBoolean(blockedKey, true).commit()
        runCatching { mark(0, 0) }
        return fault
    }

    override fun close() {
        try {
            if (model != null) {
                mark(Process.myPid(), System.currentTimeMillis())
                model?.close()
            }
        } finally {
            runCatching { mark(0, 0) }
            marker?.close()
        }
    }

    private fun passesQuality(rgb: FloatArray, params: RecognitionProfile): Boolean {
        val area = EDGE_SIZE * EDGE_SIZE
        fun light(index: Int) = (rgb[index] * 0.2126 + rgb[area + index] * 0.7152 +
            rgb[2 * area + index] * 0.0722 + 1) / 2
        var sum = 0.0
        var differences = 0.0
        var count = 0
        for (row in 35..96 step 2) for (column in 26..86 step 2) {
            val index = row * EDGE_SIZE + column
            val center = light(index)
            sum += center
            differences += abs(center - light(index + 2)) + abs(center - light(index + 2 * EDGE_SIZE))
            count++
        }
        return sum / count in params.minLight..params.maxLight && differences / (count * 2) >= params.minSharpness
    }

    private companion object {
        const val NATIVE_TIMEOUT_MS = 5_000L
        const val TAG = "AndroidFaceEdge"
    }
}
