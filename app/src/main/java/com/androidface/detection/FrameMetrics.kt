package com.androidface.detection

import android.os.SystemClock.elapsedRealtimeNanos
import com.androidface.ipc.DetectionClient
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.ceil

internal class FrameMetrics {
    private val drops = AtomicLongArray(DetectionClient.Drop.entries.size)
    private val analyzed = AtomicLong()
    private val results = ArrayDeque<ResultSample>()
    private val draws = ArrayDeque<DrawSample>()
    private val captures = ArrayDeque<CaptureSample>()
    private var capturesSession = 0L
    private var lastResultNs: Long? = null
    private var lastCapture: CaptureSample? = null
    private var errors = 0L
    private var timeouts = 0L
    private var expired = 0L
    private var recoveryMs: Double? = null

    fun drop(reason: DetectionClient.Drop) {
        drops.incrementAndGet(reason.ordinal)
    }

    fun analyze() { analyzed.incrementAndGet() }

    @Synchronized
    fun session(id: Long) {
        capturesSession = id
        captures.clear()
        results.clear()
        draws.clear()
        lastResultNs = null
        lastCapture = null
    }

    @Synchronized
    fun capture(session: Long, sensorNs: Long, exposureNs: Long) {
        if (session != capturesSession) return
        if (lastCapture?.let { sensorNs <= it.sensorNs } == true) return
        val now = elapsedRealtimeNanos()
        val sample = CaptureSample(now, sensorNs, exposureNs)
        lastCapture = sample
        captures.addLast(sample)
        while (captures.isNotEmpty() && now - captures.first().at > WINDOW_NS) captures.removeFirst()
    }

    @Synchronized
    fun result(sample: ResultSample) {
        lastResultNs = sample.at
        results.addLast(sample)
    }

    @Synchronized
    fun draw(sample: DrawSample) {
        draws.addLast(sample)
    }

    fun error() { errors++ }
    fun timeout() { timeouts++ }
    fun expire() { expired++ }
    fun recovery(value: Double) { recoveryMs = value }

    @Synchronized
    fun snapshot(now: Long): MetricsSnapshot {
        while (results.isNotEmpty() && now - results.first().at > WINDOW_NS) results.removeFirst()
        while (draws.isNotEmpty() && now - draws.first().at > WINDOW_NS) draws.removeFirst()
        while (captures.isNotEmpty() && now - captures.first().at > WINDOW_NS) captures.removeFirst()
        val resultTimes = results.map { it.at }
        val captureTimes = captures.map { it.sensorNs }
        val cameraIntervals = intervals(captureTimes)
        return MetricsSnapshot(
            ageP50 = percentile(results.map { it.ageNs }, 0.50),
            ageP95 = percentile(results.map { it.ageNs }, 0.95),
            runP50 = percentile(results.map { it.runNs }, 0.50),
            runP95 = percentile(results.map { it.runNs }, 0.95),
            drawP95 = percentile(draws.map { it.ageNs }, 0.95),
            sensorDrawP95 = percentile(draws.mapNotNull { it.sensorAgeNs }, 0.95),
            resultFps = frequency(resultTimes),
            resultGap = longestGap(resultTimes, now, lastResultNs),
            captureFps = frequency(captureTimes),
            captureGap = longestGap(captureTimes, now, lastCapture?.at),
            captureP95 = percentile(cameraIntervals, 0.95),
            exposure = captures.lastOrNull()?.exposure?.takeIf { it > 0 }?.let(::milliseconds),
            recoveryMs = recoveryMs,
            busy = drops.get(DetectionClient.Drop.BUSY.ordinal),
            offline = drops.get(DetectionClient.Drop.OFFLINE.ordinal),
            copyError = drops.get(DetectionClient.Drop.COPY.ordinal),
            transportError = drops.get(DetectionClient.Drop.TRANSPORT.ordinal),
            thermal = drops.get(DetectionClient.Drop.THERMAL.ordinal),
            analyzed = analyzed.get(),
            errors = errors,
            timeouts = timeouts,
            expired = expired
        )
    }

    private fun percentile(values: List<Long>, percentile: Double): Double? =
        if (values.isEmpty()) null
        else milliseconds(values.sorted()[ceil(values.size * percentile).toInt() - 1])

    private fun intervals(times: List<Long>) = times.zipWithNext { first, second -> second - first }

    private fun longestGap(times: List<Long>, now: Long, last: Long?): Double? {
        if (last == null) return null
        return milliseconds(maxOf(intervals(times).maxOrNull() ?: 0, now - last))
    }

    private fun frequency(times: List<Long>): Double? {
        if (times.size < 2) return null
        val span = times.last() - times.first()
        return if (span > 0) (times.size - 1) * 1e9 / span else null
    }

    data class ResultSample(val at: Long, val ageNs: Long, val runNs: Long)
    data class DrawSample(val at: Long, val ageNs: Long, val sensorAgeNs: Long?)

    private data class CaptureSample(val at: Long, val sensorNs: Long, val exposure: Long)

    private companion object {
        const val WINDOW_NS = 12_000_000_000L
    }
}

internal data class MetricsSnapshot(
    val ageP50: Double? = null,
    val ageP95: Double? = null,
    val runP50: Double? = null,
    val runP95: Double? = null,
    val drawP95: Double? = null,
    val sensorDrawP95: Double? = null,
    val resultFps: Double? = null,
    val resultGap: Double? = null,
    val captureFps: Double? = null,
    val captureGap: Double? = null,
    val captureP95: Double? = null,
    val exposure: Double? = null,
    val recoveryMs: Double? = null,
    val busy: Long = 0,
    val offline: Long = 0,
    val copyError: Long = 0,
    val transportError: Long = 0,
    val thermal: Long = 0,
    val analyzed: Long = 0,
    val errors: Long = 0,
    val timeouts: Long = 0,
    val expired: Long = 0
) {
    val analyzerDropPercent: Double?
        get() = if (analyzed == 0L) null else (busy + offline + copyError + transportError + thermal) * 100.0 / analyzed
}

internal fun milliseconds(ns: Long): Double = ns / 1e6
