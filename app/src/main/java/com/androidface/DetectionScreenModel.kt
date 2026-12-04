package com.androidface

import android.content.Context
import android.media.Image
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtimeNanos
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.androidface.camera.FrontCamera
import com.androidface.camera.PreviewGeometry
import com.androidface.camera.PreviewSpec
import com.androidface.camera.frontRotation
import com.androidface.detection.CaptureOutput
import com.androidface.detection.DetectionConfig
import com.androidface.detection.DetectionStatus
import com.androidface.detection.FACE_FIELDS
import com.androidface.detection.FrameMetrics
import com.androidface.detection.LIVENESS_MAX_AGE_NS
import com.androidface.detection.LivenessJudgment
import com.androidface.detection.LivenessState
import com.androidface.detection.Settings
import com.androidface.detection.milliseconds
import com.androidface.ipc.DetectionClient
import com.androidface.ipc.DetectionPacket
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.LivenessPacket
import com.androidface.ipc.RecognitionPacket
import com.androidface.recognition.RecognitionController
import java.util.concurrent.Executors

internal data class ScreenResult(
    val frame: FrameHeader,
    val packet: DetectionPacket,
    val callbackNs: Long,
    val liveness: List<LivenessJudgment?> = emptyList()
) {
    val count get() = packet.faces.size / FACE_FIELDS
    val detectorNs get() = packet.preprocessNs + packet.runNs + packet.decodeNs
}

internal class DetectionScreenModel(context: Context) :
    FrontCamera.Listener, DetectionClient.Listener {
    private val settings = Settings(context)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "AndroidFace-camera-analysis") }
    private val metrics = FrameMetrics()
    private val liveness = LivenessState()
    private val client = DetectionClient(context, executor, this)
    private val camera = FrontCamera(context, executor, this)
    val recognition = RecognitionController(context)

    var config by mutableStateOf(settings.read())
        private set
    @Volatile private var captureConfig = config
    @Volatile private var cameraSession = 0L
    private var running = false
    private var recognitionForeground = false
    private var hasConnected = false
    private var recoveryStarted = 0L
    private var pending: FrameHeader? = null
    private var timedOutFrame = 0L
    private var drawnFrame = 0L
    private var previewReadyNs = 0L
    private val expireOverlay = Runnable { setVisibleResult(overlay) }

    var previewReady by mutableStateOf(false)
        private set
    var previewSpec by mutableStateOf<PreviewSpec?>(null)
        private set
    var previewGeometry by mutableStateOf<PreviewGeometry?>(null)
        private set
    private var displayDegrees by mutableIntStateOf(0)
    val previewRotation get() = frontRotation(previewSpec?.sensorRotation ?: 0, displayDegrees)
    var cameraNotice by mutableStateOf("")
        private set
    var aiReady by mutableStateOf(false)
        private set
    var cameraMessage by mutableStateOf("正在打开前置相机")
        private set
    var aiMessage by mutableStateOf("正在启动 AI 服务")
        private set
    var result by mutableStateOf<ScreenResult?>(null)
        private set
    var overlay by mutableStateOf<ScreenResult?>(null)
        private set
    var snapshot by mutableStateOf(metrics.snapshot(elapsedRealtimeNanos()))
        private set

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = elapsedRealtimeNanos()
            snapshot = metrics.snapshot(now)
            recognition.tick(now)
            val inFlight = pending
            if (inFlight != null && now - inFlight.analyzerEntryNs >= RESULT_TIMEOUT_NS &&
                timedOutFrame != inFlight.frameId
            ) {
                timedOutFrame = inFlight.frameId
                overlay = null
                liveness.clear()
                recognition.onCamera(false)
                metrics.timeout()
                aiMessage = "正在等待 AI 进程归还超时帧"
            }
            main.postDelayed(this, 250)
        }
    }

    fun attach(surface: Surface) = camera.attach(surface)

    suspend fun detach(surface: Surface) = camera.detach(surface)

    fun setDisplayRotation(rotation: Int) {
        displayDegrees = rotation
        camera.displayRotation = rotation
    }

    fun setRecognitionForeground(visible: Boolean) {
        recognitionForeground = visible
        // A temporary pause suspends recognition. Leaving the screen ends the user's opt-in.
        recognition.onCamera(visible && running && previewReady && aiReady)
    }

    fun start() {
        if (running) return
        running = true
        previewReady = false
        aiReady = false
        cameraMessage = "正在打开前置相机"
        aiMessage = "正在启动 AI 服务"
        client.start()
        camera.start(config.capture)
        main.post(ticker)
    }

    fun stop() {
        if (!running) return
        running = false
        recognition.foregroundEnded()
        main.removeCallbacks(ticker)
        main.removeCallbacks(expireOverlay)
        camera.stop()
        client.stop()
        pending = null
        cameraSession = 0L
        liveness.clear()
        overlay = null
        result = null
        previewReady = false
        previewGeometry = null
        aiReady = false
        hasConnected = false
        recoveryStarted = 0
    }

    fun close() {
        stop()
        recognition.close()
        camera.close()
        client.close()
        executor.shutdown()
    }

    fun update(next: DetectionConfig) {
        if (next == config) return
        val captureChanged = config.capture != next.capture
        config = next
        captureConfig = next
        settings.write(next)
        liveness.clear()
        overlay = null
        result = null
        if (captureChanged) {
            cameraNotice = ""
            if (running) camera.start(next.capture)
        }
    }

    fun retryCamera() = camera.retry()

    override fun onPreviewSpec(spec: PreviewSpec) { previewSpec = spec }

    override fun onOutputRejected(requested: CaptureOutput, restored: CaptureOutput?) {
        if (config.capture != requested) return
        cameraNotice = if (restored == null) "无法配置 ${requested.aspect.label} 分析输出"
        else "无法配置 ${requested.aspect.label} 分析输出，设置已还原为 ${restored.aspect.label}（${restored.width} 像素偏好）"
        if (restored != null) {
            config = config.copy(capture = restored)
            captureConfig = config
            settings.write(config)
        }
    }

    override fun onCameraSession(geometry: PreviewGeometry?) {
        if (!running) return
        recognition.onCamera(false)
        cameraSession = geometry?.session ?: 0L
        previewGeometry = geometry
        liveness.clear()
        result = null
        overlay = null
        pending = null
        previewReady = false
        metrics.session(cameraSession)
    }

    override fun onImage(image: Image, session: Long, cameraId: String, timestampRealtime: Boolean, rotation: Int) {
        if (cameraSession != session) {
            image.close()
            return
        }
        metrics.analyze()
        client.offer(image, session, cameraId, timestampRealtime, rotation, captureConfig, recognition.request)
    }

    override fun onCapture(session: Long, sensorNs: Long, exposureNs: Long) =
        metrics.capture(session, sensorNs, exposureNs)

    override fun onCameraStatus(streaming: Boolean, message: String) {
        if (!running) return
        if (streaming && !previewReady) previewReadyNs = elapsedRealtimeNanos()
        previewReady = streaming
        recognition.onCamera(recognitionForeground && streaming && aiReady)
        cameraMessage = message
        if (!streaming) {
            liveness.clear()
            setVisibleResult(null)
        }
    }

    override fun onLink(ready: Boolean, detail: String) {
        if (!running) return
        aiReady = ready
        recognition.onCamera(recognitionForeground && ready && previewReady)
        aiMessage = detail
        if (ready) {
            hasConnected = true
        } else {
            if (hasConnected && recoveryStarted == 0L) recoveryStarted = elapsedRealtimeNanos()
            overlay = null
            liveness.clear()
            result = null
            pending = null
        }
    }

    override fun onSubmitted(frame: FrameHeader) {
        if (running && frame.cameraSessionId == cameraSession) pending = frame
    }

    override fun onResult(frame: FrameHeader, packet: DetectionPacket, config: DetectionConfig, callbackNs: Long) {
        if (!running || !aiReady || frame.cameraSessionId != cameraSession) return
        if (pending?.frameId == frame.frameId) pending = null
        if (config != this.config) return
        if (previewReady && frame.analyzerEntryNs < previewReadyNs) return
        if (packet.status != DetectionStatus.OK) {
            liveness.clear()
            setVisibleResult(overlay)
            recognition.onCamera(false)
            when (packet.status) {
                DetectionStatus.TRANSPORT, DetectionStatus.SHARED_MEMORY_UNAVAILABLE ->
                    metrics.drop(DetectionClient.Drop.TRANSPORT)
                else -> metrics.error()
            }
            aiMessage = packet.detail.orEmpty()
            return
        }
        val age = callbackNs - frame.analyzerEntryNs
        if (age >= RESULT_TIMEOUT_NS) {
            liveness.clear()
            setVisibleResult(null)
            recognition.onCamera(false)
            if (timedOutFrame != frame.frameId) metrics.timeout()
            aiMessage = "AI 已归还超时帧"
            return
        }
        aiMessage = packet.detail.orEmpty()
        metrics.result(FrameMetrics.ResultSample(callbackNs, age, packet.runNs))
        if (age >= DISPLAY_MAX_AGE_NS) metrics.expire()
        if (recoveryStarted != 0L) {
            metrics.recovery(milliseconds(callbackNs - recoveryStarted))
            recoveryStarted = 0L
        }
        val completed = ScreenResult(frame, packet, callbackNs)
        if (previewReady && age < DISPLAY_MAX_AGE_NS) {
            liveness.observe(frame, packet.faceTracks ?: LongArray(0))
        } else {
            liveness.clear()
        }
        if (recognitionForeground && previewReady && age < DISPLAY_MAX_AGE_NS) {
            recognition.onCamera(true)
            recognition.onDetection(frame, packet, callbackNs)
        }
        result = completed
        setVisibleResult(completed.takeIf { previewReady })
    }

    override fun onRecognition(result: RecognitionPacket, callbackNs: Long) {
        if (recognitionForeground && running && previewReady && aiReady && result.cameraSessionId == cameraSession) {
            recognition.onRecognition(result, elapsedRealtimeNanos())
        }
    }

    override fun onLiveness(result: LivenessPacket) {
        if (running && previewReady && aiReady && result.cameraSessionId == cameraSession &&
            liveness.accept(result, elapsedRealtimeNanos())
        ) {
            setVisibleResult(overlay)
        }
    }

    override fun onDrop(reason: DetectionClient.Drop) = metrics.drop(reason)

    private fun setVisibleResult(completed: ScreenResult?) {
        main.removeCallbacks(expireOverlay)
        if (completed == null) {
            overlay = null
            return
        }
        val now = elapsedRealtimeNanos()
        val frameExpiry = completed.frame.analyzerEntryNs + DISPLAY_MAX_AGE_NS
        if (now >= frameExpiry) {
            overlay = null
            return
        }
        val judgments = liveness.judgments(completed.frame, now)
        overlay = completed.copy(liveness = judgments)
        val nextExpiry = judgments.filterNotNull().minOfOrNull { it.sourceNs + LIVENESS_MAX_AGE_NS }
        val remaining = minOf(frameExpiry, nextExpiry ?: frameExpiry) - now
        main.postDelayed(expireOverlay, (remaining + 999_999) / 1_000_000)
    }

    fun onDraw(completed: ScreenResult, now: Long) {
        val frame = completed.frame
        if (frame.frameId == drawnFrame || now - frame.analyzerEntryNs >= DISPLAY_MAX_AGE_NS) return
        drawnFrame = frame.frameId
        val sensorAge = (now - frame.cameraTimestampNs).takeIf { frame.cameraTimestampRealtime && it >= 0 }
        metrics.draw(FrameMetrics.DrawSample(now, now - frame.analyzerEntryNs, sensorAge))
    }

    companion object {
        const val DISPLAY_MAX_AGE_NS = 600_000_000L
        private const val RESULT_TIMEOUT_NS = 3_000_000_000L
    }
}
