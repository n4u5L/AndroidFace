package com.androidface.detection

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import com.androidface.ipc.DetectionPacket
import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.ceil

internal object DetectionStatus {
    const val OK = 0
    const val TRANSPORT = 1
    const val INFERENCE = 2
    const val SHARED_MEMORY_UNAVAILABLE = 3
}

internal class DetectorEngine(context: Context, previousEdgeFault: Boolean) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private val model = context.assets.open("scrfd_500m_kps_dynamic.onnx").use { it.readBytes() }
    private val power = context.getSystemService(PowerManager::class.java)
    private val prefs = context.getSharedPreferences("detector_calibration", Context.MODE_PRIVATE)
    private val runtimeIdentity = "${Build.FINGERPRINT}|${Build.SUPPORTED_ABIS.firstOrNull()}|" +
        "${environment.version}|${checksum(model)}"
    private val health = NativeSessionHealth(context, checksum(runtimeIdentity), previousEdgeFault)
    private val maxThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private val supportsXnnpack = OrtProvider.XNNPACK in OrtEnvironment.getAvailableProviders()
    private val workspace = InputWorkspace()
    private val verified = mutableSetOf<Pair<InputShape, RuntimeChoice>>()
    private val rejected = mutableSetOf<Pair<InputShape, RuntimeChoice>>()
    @Volatile private var nativeCallInProgress = false
    private var transform: ScrfdInput? = null
    private var rgbFrame: FrameHeader? = null
    private var current: ScrfdModel? = null
    private var currentEpoch = Int.MIN_VALUE
    private var plan: Calibration? = null
    private var planFingerprint: CalibrationKey? = null

    fun detect(frame: FrameHeader, source: ByteBuffer, result: DetectionPacket): FloatArray {
        rgbFrame = null
        val shape = InputShape(frame.inputHeight, frame.inputWidth)
        require(shape in InputShape.supported)
        val start = elapsedRealtimeNanos()
        val thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
        val key = CalibrationKey(
            shape, frame.cameraId, frame.width, frame.height, frame.cropRight - frame.cropLeft,
            frame.cropBottom - frame.cropTop, frame.rotation, frame.threads,
            Backend.entries[frame.backend], frame.calibrationEpoch, frame.scoreThreshold, frame.nmsThreshold
        )
        val calibration = calibration(key)
        var choice = calibration.choice(thermal)
        val input = transform?.takeIf { it.matches(frame) } ?: ScrfdInput(frame).also { transform = it }
        val cpuStart = Process.getElapsedCpuTime()
        val faces = try {
            run(frame, source, result, input, shape, choice)
        } catch (failure: Exception) {
            if (choice.backend != Backend.XNNPACK) throw failure
            Log.w(TAG, "XNNPACK unavailable for $shape and $choice", failure)
            rejected.add(shape to choice)
            calibration.reject(choice)
            choice = calibration.choice(thermal)
            if (choice.backend != Backend.CPU) choice = calibration.fallbackCpu
            run(frame, source, result, input, shape, choice)
        }
        result.threads = choice.threads
        result.backend = choice.backend.ordinal
        result.thermalStatus = thermal
        result.resultNs = elapsedRealtimeNanos()
        calibration.record(
            choice, thermal, result.resultNs - frame.analyzerEntryNs, result.resultNs - start,
            result.runNs, Process.getElapsedCpuTime() - cpuStart, result.resultNs
        )
        result.calibrating = calibration.running
        result.detail = if (key.backend == Backend.XNNPACK && choice.backend == Backend.CPU) {
            "XNNPACK 不可用，当前使用 CPU"
        } else {
            ""
        }
        rgbFrame = frame
        return faces
    }

    fun sameFrameRgb(frame: FrameHeader): IntArray {
        check(rgbFrame === frame)
        return workspace.rgb((frame.cropRight - frame.cropLeft) * (frame.cropBottom - frame.cropTop))
    }

    private fun run(
        frame: FrameHeader,
        source: ByteBuffer,
        result: DetectionPacket,
        input: ScrfdInput,
        shape: InputShape,
        choice: RuntimeChoice
    ): FloatArray {
        val detector = session(shape, choice, frame.calibrationEpoch)
        val prepared = elapsedRealtimeNanos()
        result.preprocessStartNs = prepared
        traced("AndroidFace preprocess") { input.write(source, detector.pixels, workspace) }
        val beforeRun = elapsedRealtimeNanos()
        if (choice.backend == Backend.XNNPACK && (shape to choice) !in verified) {
            traced("AndroidFace validate XNNPACK") {
                nativeCall {
                    ScrfdModel(environment, model, shape, RuntimeChoice(Backend.CPU, 1)).use { cpu ->
                        cpu.pixels.put(detector.pixels.duplicate()).flip()
                        cpu.run()
                        detector.run()
                        check(detector.agreesWith(cpu)) { "XNNPACK output differs from CPU" }
                    }
                }
                verified.add(shape to choice)
            }
        }
        val runStarted = elapsedRealtimeNanos()
        traced("AndroidFace SCRFD Run") { nativeCall { detector.run() } }
        val beforeDecode = elapsedRealtimeNanos()
        val faces = traced("AndroidFace decode and NMS") {
            detector.decode(input, frame.scoreThreshold, frame.nmsThreshold)
        }
        result.preprocessNs = beforeRun - prepared
        result.runNs = beforeDecode - runStarted
        result.decodeNs = elapsedRealtimeNanos() - beforeDecode
        return faces
    }

    private fun session(shape: InputShape, choice: RuntimeChoice, epoch: Int): ScrfdModel {
        current?.takeIf { currentEpoch == epoch && it.shape == shape && it.choice == choice }?.let { return it }
        current?.let { nativeCall { it.close() } }
        current = null
        health.closeSession()
        return traced("AndroidFace create ORT session") {
            health.openSession(choice, epoch)
            Log.i(TAG, "Opening SCRFD ${shape.label} with ${choice.backend} and ${choice.threads} threads")
            try {
                nativeCall { ScrfdModel(environment, model, shape, choice) }.also {
                    current = it
                    currentEpoch = epoch
                }
            } catch (failure: Exception) {
                health.closeSession()
                throw failure
            }
        }
    }

    private fun calibration(key: CalibrationKey): Calibration {
        if (key == planFingerprint) return requireNotNull(plan)
        val threads = if (key.threads == 0) (1..maxThreads).toList()
            else listOf(key.threads.coerceIn(1, maxThreads))
        val cpu = threads.map { RuntimeChoice(Backend.CPU, it) }
            .filter { health.permits(it, key.epoch) }.ifEmpty { listOf(RuntimeChoice(Backend.CPU, 1)) }
        val xnn = if (supportsXnnpack && key.backend != Backend.CPU) {
            threads.map { RuntimeChoice(Backend.XNNPACK, it) }.filter {
                (key.shape to it) !in rejected && health.permits(it, key.epoch)
            }
        } else {
            emptyList()
        }
        val candidates = when (key.backend) {
            Backend.AUTO -> cpu + xnn
            Backend.CPU -> cpu
            Backend.XNNPACK -> xnn.ifEmpty { cpu }
        }
        val cacheKey = checksum("$runtimeIdentity|calibration-v3|$maxThreads|$key")
        val saved = prefs.getString(cacheKey, null)
        val savedChoice = candidates.firstOrNull { "${it.backend.name}:${it.threads}" == saved }
        return Calibration(candidates, cpu, savedChoice) { selected ->
            val edit = prefs.edit()
            if (selected == null) edit.remove(cacheKey)
            else edit.putString(cacheKey, "${selected.backend.name}:${selected.threads}")
            edit.apply()
        }.also {
            plan = it
            planFingerprint = key
        }
    }

    override fun close() {
        current?.let { nativeCall { it.close() } }
        current = null
        health.closeSession()
    }

    fun recordWatchdog() {
        if (nativeCallInProgress) health.recordWatchdog()
    }

    private inline fun <T> nativeCall(action: () -> T): T {
        nativeCallInProgress = true
        try {
            return action()
        } finally {
            nativeCallInProgress = false
        }
    }

    private data class CalibrationKey(
        val shape: InputShape,
        val cameraId: String,
        val width: Int,
        val height: Int,
        val cropWidth: Int,
        val cropHeight: Int,
        val rotation: Int,
        val threads: Int,
        val backend: Backend,
        val epoch: Int,
        val score: Float,
        val nms: Float
    )

    private companion object {
        const val TAG = "AndroidFaceDetector"
    }
}

private fun checksum(text: String): String = checksum(text.toByteArray())

private fun checksum(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

private class Calibration(
    candidates: List<RuntimeChoice>,
    private val cpu: List<RuntimeChoice>,
    saved: RuntimeChoice?,
    private val persist: (RuntimeChoice?) -> Unit
) {
    private val remaining = candidates.toMutableList()
    private val measurements = mutableListOf<Measurement>()
    private var selected = saved ?: candidates.singleOrNull()
    private var batch = Batch()
    val running get() = selected == null
    val fallbackCpu get() = cpu.first()

    fun choice(thermal: Int): RuntimeChoice {
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE ||
            running && thermal >= PowerManager.THERMAL_STATUS_MODERATE
        ) return cpu.first()
        return selected ?: remaining.firstOrNull() ?: cpu.first()
    }

    fun reject(choice: RuntimeChoice) {
        remaining.remove(choice)
        measurements.removeAll { it.choice == choice }
        if (selected == choice) {
            selected = null
            persist(null)
        }
        if (remaining.isEmpty() && measurements.isEmpty()) remaining.addAll(cpu)
        batch = Batch()
        finishIfReady()
    }

    fun record(
        choice: RuntimeChoice, thermal: Int, age: Long, work: Long, run: Long, cpuMs: Long, at: Long
    ) {
        if (!running) return
        if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) {
            batch = Batch()
            return
        }
        if (remaining.firstOrNull() != choice) return
        val analyzerEntry = at - age
        if (batch.thermal != thermal || analyzerEntry - batch.last > 1_500_000_000L) {
            batch = Batch(thermal)
        }
        batch.last = at
        if (batch.warmups++ < 4) return
        if (batch.age.isEmpty()) batch.first = at
        batch.age.add(age)
        batch.work.add(work)
        batch.run.add(run)
        batch.cpuMs += cpuMs
        if (batch.age.size < 24 || at - batch.first < 900_000_000L) return
        measurements.add(
            Measurement(choice, percentile(batch.age), percentile(batch.work), percentile(batch.run),
                (batch.age.size - 1) * 1e9 / (at - batch.first), batch.cpuMs.toDouble() / batch.age.size)
        )
        remaining.removeAt(0)
        batch = Batch()
        finishIfReady()
    }

    private fun finishIfReady() {
        if (remaining.isNotEmpty()) return
        val fastest = measurements.minOf { it.ageP95 }
        val highestRate = measurements.maxOf { it.updatesPerSecond }
        val acceptable = measurements.filter {
            it.ageP95 <= fastest * 1.15 && it.updatesPerSecond >= highestRate * 0.90
        }.ifEmpty {
            // On a saturated device, prefer the most frequent results within the age envelope.
            measurements.filter { it.ageP95 <= fastest * 1.15 }
        }
        val best = acceptable.minWith(
            compareBy<Measurement> { it.cpuMs }.thenBy { it.choice.threads }
                .thenBy { it.workP95 }.thenBy { it.runP95 }
        ).choice
        selected = best
        persist(best)
    }

    private fun percentile(values: List<Long>): Long = values.sorted()[ceil(values.size * 0.95).toInt() - 1]

    private class Batch(val thermal: Int = Int.MIN_VALUE) {
        var warmups = 0
        var first = 0L
        var last = 0L
        var cpuMs = 0L
        val age = mutableListOf<Long>()
        val work = mutableListOf<Long>()
        val run = mutableListOf<Long>()
    }

    private data class Measurement(
        val choice: RuntimeChoice,
        val ageP95: Long,
        val workP95: Long,
        val runP95: Long,
        val updatesPerSecond: Double,
        val cpuMs: Double
    )
}
