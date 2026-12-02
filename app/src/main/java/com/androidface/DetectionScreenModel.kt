package com.androidface

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.LifecycleOwner
import com.androidface.camera.FrontCamera
import com.androidface.detection.DetectionConfig
import com.androidface.detection.DetectionStatus
import com.androidface.detection.FACE_FIELDS
import com.androidface.detection.FrameMetrics
import com.androidface.detection.Settings
import com.androidface.detection.milliseconds
import com.androidface.ipc.DetectionClient
import com.androidface.ipc.DetectionPacket
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.RecognitionPacket
import com.androidface.recognition.RecognitionController
import java.util.concurrent.Executors

internal data class ScreenResult(
    val frame: FrameHeader,
    val packet: DetectionPacket,
    val callbackNs: Long
) {
    val count get() = packet.faces.size / FACE_FIELDS
    val detectorNs get() = packet.preprocessNs + packet.runNs + packet.decodeNs
}

internal class DetectionScreenModel(context: Context, owner: LifecycleOwner) :
    FrontCamera.Listener, DetectionClient.Listener {
    private val settings = Settings(context)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "AndroidFace-camera-analysis") }
    private val metrics = FrameMetrics()
    private val client = DetectionClient(context, executor, this)
    private val camera = FrontCamera(context, owner, executor, this)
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
    private val clearStaleOverlay = Runnable {
        if (overlay?.let { elapsedRealtimeNanos() - it.frame.analyzerEntryNs >= DISPLAY_MAX_AGE_NS } == true) {
            overlay = null
        }
    }

    var previewReady by mutableStateOf(false)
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
            clearStaleOverlay.run()
            val inFlight = pending
            if (inFlight != null && now - inFlight.analyzerEntryNs >= RESULT_TIMEOUT_NS &&
                timedOutFrame != inFlight.frameId
            ) {
                timedOutFrame = inFlight.frameId
                overlay = null
                recognition.onCamera(false)
                metrics.timeout()
                aiMessage = "正在等待 AI 进程归还超时帧"
            }
            main.postDelayed(this, 250)
        }
    }

    fun attach(view: PreviewView?) = camera.attach(view)

    fun setRecognitionForeground(visible: Boolean) {
        recognitionForeground = visible
        if (visible) recognition.onCamera(running && previewReady && aiReady) else recognition.foregroundEnded()
    }

    fun start() {
        if (running) return
        running = true
        previewReady = false
        aiReady = false
        cameraMessage = "正在打开前置相机"
        aiMessage = "正在启动 AI 服务"
        client.start()
        camera.start(config.captureWidth)
        main.post(ticker)
    }

    fun stop() {
        if (!running) return
        running = false
        recognition.foregroundEnded()
        main.removeCallbacks(ticker)
        main.removeCallbacks(clearStaleOverlay)
        camera.stop()
        client.stop()
        pending = null
        overlay = null
        result = null
        previewReady = false
        aiReady = false
        hasConnected = false
        recoveryStarted = 0
    }

    fun close() {
        stop()
        recognition.close()
        camera.attach(null)
        client.close()
        executor.shutdown()
    }

    fun update(next: DetectionConfig) {
        if (next == config) return
        val captureChanged = config.captureWidth != next.captureWidth
        config = next
        captureConfig = next
        settings.write(next)
        overlay = null
        result = null
        if (running && captureChanged) camera.start(next.captureWidth)
    }

    fun retryCamera() = camera.retry()

    override fun onCameraSession(session: Long) {
        recognition.onCamera(false)
        cameraSession = session
        result = null
        overlay = null
        pending = null
        previewReady = false
        metrics.session(session)
    }

    override fun onImage(image: ImageProxy, session: Long, cameraId: String, timestampRealtime: Boolean) {
        if (cameraSession != session) {
            image.close()
            return
        }
        metrics.analyze()
        client.offer(image, session, cameraId, timestampRealtime, captureConfig, recognition.request)
    }

    override fun onCapture(session: Long, sensorNs: Long, exposureNs: Long) =
        metrics.capture(session, sensorNs, exposureNs)

    override fun onCameraStatus(streaming: Boolean, message: String) {
        if (!running) return
        previewReady = streaming
        recognition.onCamera(recognitionForeground && streaming && aiReady)
        cameraMessage = message
        setVisibleResult(if (streaming) result else null)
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
        if (packet.status != DetectionStatus.OK) {
            recognition.onCamera(false)
            if (packet.status == DetectionStatus.TRANSPORT) metrics.drop(DetectionClient.Drop.TRANSPORT)
            else metrics.error()
            aiMessage = packet.detail.orEmpty()
            return
        }
        val age = callbackNs - frame.analyzerEntryNs
        if (age >= RESULT_TIMEOUT_NS) {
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

    override fun onDrop(reason: DetectionClient.Drop) = metrics.drop(reason)

    private fun setVisibleResult(completed: ScreenResult?) {
        main.removeCallbacks(clearStaleOverlay)
        if (completed == null) {
            overlay = null
            return
        }
        val remaining = DISPLAY_MAX_AGE_NS - (elapsedRealtimeNanos() - completed.frame.analyzerEntryNs)
        overlay = completed.takeIf { remaining > 0 }
        if (remaining > 0) main.postDelayed(clearStaleOverlay, (remaining + 999_999) / 1_000_000)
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
