package com.androidface.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import com.androidface.detection.DetectionConfig
import com.androidface.detection.DetectionService
import com.androidface.detection.DetectionStatus
import com.androidface.detection.FACE_FIELDS
import com.androidface.recognition.RecognitionRequest
import com.androidface.detection.copyI420
import com.androidface.detection.i420Size
import com.androidface.detection.traced
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal class DetectionClient(
    private val context: Context,
    private val executor: ExecutorService,
    private val listener: Listener
) {
    interface Listener {
        fun onLink(ready: Boolean, detail: String)
        fun onSubmitted(frame: FrameHeader)
        fun onResult(frame: FrameHeader, packet: DetectionPacket, config: DetectionConfig, callbackNs: Long)
        fun onRecognition(result: RecognitionPacket, callbackNs: Long)
        fun onLiveness(result: LivenessPacket)
        fun onDrop(reason: Drop)
    }

    enum class Drop { BUSY, OFFLINE, COPY, TRANSPORT, THERMAL }

    private data class Pending(
        val frame: FrameHeader,
        val config: DetectionConfig,
        val chunks: MutableList<FloatArray> = mutableListOf()
    ) {
        fun matches(generation: Long, session: Long, frameId: Long): Boolean =
            frame.generation == generation && frame.cameraSessionId == session && frame.frameId == frameId
    }

    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "AndroidFace-pipe-writer") }
    private var connection: ServiceConnection? = null // Accessed on the main thread.
    private var connectingGeneration = 0L // Accessed on the main thread.
    private var visibleGeneration = 0L // Accessed on the main thread.
    private var shouldBind = false
    private var disposed = false

    // The camera analysis executor owns the connection, frame slot, and its mappings.
    private var remote: IDetectionService? = null
    private var pending: Pending? = null
    private var shared: FrameRegion? = null
    private var sharedInstalled = false
    private var usePipe = Build.VERSION.SDK_INT < 27
    private var nextFrame = 0L
    private var generation = 0L
    private var thermalStatus = -1
    private var lastSubmissionNs = 0L
    private var scratch = ByteArray(0)
    private var pipePixels = ByteArray(0)

    private val callback = object : IDetectionCallback.Stub() {
        override fun onFaces(generation: Long, cameraSessionId: Long, frameId: Long, faces: FloatArray) {
            onAnalysis {
                val current = pending
                if (current != null && current.matches(generation, cameraSessionId, frameId) &&
                    faces.size % FACE_FIELDS == 0
                ) current.chunks.add(faces)
            }
        }

        override fun onComplete(result: DetectionPacket) {
            val callbackNs = elapsedRealtimeNanos()
            onAnalysis {
                val current = pending ?: return@onAnalysis
                if (!current.matches(result.generation, result.cameraSessionId, result.frameId)) {
                    return@onAnalysis
                }
                pending = null
                when (result.status) {
                    DetectionStatus.SHARED_MEMORY_UNAVAILABLE -> {
                        if (!usePipe) {
                            clearShared()
                            usePipe = true
                        }
                    }
                    DetectionStatus.TRANSPORT -> sharedInstalled = false
                }
                if (result.status == DetectionStatus.OK) {
                    thermalStatus = result.thermalStatus
                    result.faces = FloatArray(current.chunks.sumOf { it.size })
                    var position = 0
                    current.chunks.forEach { values ->
                        values.copyInto(result.faces, position)
                        position += values.size
                    }
                }
                main.post {
                    if (visibleGeneration == result.generation) {
                        listener.onResult(current.frame, result, current.config, callbackNs)
                    }
                }
            }
        }

        override fun onRecognition(result: RecognitionPacket) {
            val callbackNs = elapsedRealtimeNanos()
            onAnalysis {
                main.post {
                    try {
                        if (visibleGeneration == result.generation) listener.onRecognition(result, callbackNs)
                    } finally {
                        result.embeddings?.fill(0f)
                    }
                }
            }
        }

        override fun onLiveness(result: LivenessPacket) {
            onAnalysis {
                main.post {
                    if (visibleGeneration == result.generation) listener.onLiveness(result)
                }
            }
        }
    }

    fun start() {
        shouldBind = true
        bind()
    }

    private fun bind() {
        if (connection != null || !shouldBind || disposed) return
        val link = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (connection !== this) return
                val epoch = elapsedRealtimeNanos()
                connectingGeneration = epoch
                visibleGeneration = 0L
                onAnalysis {
                    resetLink()
                    try {
                        val api = IDetectionService.Stub.asInterface(service)
                        api.connect(epoch, callback)
                        generation = epoch
                        remote = api
                        main.post {
                            if (connection === this && connectingGeneration == epoch) {
                                visibleGeneration = epoch
                                listener.onLink(true, "")
                            }
                        }
                    } catch (failure: Exception) {
                        Log.w(TAG, "Could not connect to inference process", failure)
                        main.post {
                            if (connection === this && connectingGeneration == epoch) rebind("AI 服务连接失败")
                        }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                connectingGeneration = 0L
                visibleGeneration = 0L
                onAnalysis { resetLink() }
                listener.onLink(false, "正在重连 AI 服务")
            }

            override fun onBindingDied(name: ComponentName) {
                if (connection === this) rebind("正在重连 AI 服务")
            }

            override fun onNullBinding(name: ComponentName) {
                if (connection === this) rebind("AI 服务绑定失败")
            }
        }
        connection = link
        val bound = runCatching {
            context.bindService(Intent(context, DetectionService::class.java), link, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) rebind("无法启动 AI 服务")
    }

    private fun rebind(detail: String) {
        listener.onLink(false, detail)
        unbind()
        main.postDelayed({ bind() }, 750)
    }

    fun stop() {
        shouldBind = false
        unbind()
    }

    private fun unbind() {
        val link = connection
        connection = null
        connectingGeneration = 0L
        visibleGeneration = 0L
        onAnalysis { resetLink() }
        if (link != null) runCatching { context.unbindService(link) }
    }

    fun close() {
        disposed = true
        stop()
        writer.shutdown()
    }

    fun offer(
        image: Image,
        session: Long,
        cameraId: String,
        timestampRealtime: Boolean,
        rotation: Int,
        config: DetectionConfig,
        recognition: RecognitionRequest
    ) {
        val entry = elapsedRealtimeNanos()
        val api = remote
        val reason = when {
            api == null -> Drop.OFFLINE
            pending != null -> Drop.BUSY
            entry - lastSubmissionNs < analysisInterval() -> Drop.THERMAL
            else -> null
        }
        if (reason != null || api == null) {
            try {
                listener.onDrop(reason ?: Drop.OFFLINE)
            } finally {
                image.close()
            }
            return
        }
        val header: FrameHeader
        try {
            header = FrameHeader().apply {
                generation = this@DetectionClient.generation
                cameraSessionId = session
                frameId = ++nextFrame
                cameraTimestampNs = image.timestamp
                cameraTimestampRealtime = timestampRealtime
                analyzerEntryNs = entry
                width = image.width
                height = image.height
                val crop = image.cropRect
                cropLeft = crop.left
                cropTop = crop.top
                cropRight = crop.right
                cropBottom = crop.bottom
                this.rotation = rotation
                dataSpace = if (Build.VERSION.SDK_INT >= 33) image.dataSpace else 0
                inputHeight = config.shape.height
                inputWidth = config.shape.width
                threads = config.threads
                backend = config.backend.ordinal
                scoreThreshold = config.score
                nmsThreshold = config.nms
                calibrationEpoch = config.calibrationEpoch
                recognitionMode = recognition.mode
                recognitionEpoch = recognition.epoch
                this.cameraId = cameraId
            }
            val size = i420Size(image.width, image.height)
            val target = buffer(size)
            val rowBytes = image.planes.maxOf { it.rowStride }
            if (scratch.size < rowBytes) scratch = ByteArray(rowBytes)
            traced("AndroidFace copy I420") { copyI420(image, target, scratch) }
            header.copyFinishedNs = elapsedRealtimeNanos()
        } catch (failure: Exception) {
            Log.w(TAG, "Could not copy camera frame", failure)
            listener.onDrop(Drop.COPY)
            return
        } finally {
            image.close()
        }
        pending = Pending(header, config)
        try {
            traced("AndroidFace submit camera frame") {
                if (usePipe) submitPipe(api, header)
                else api.submitFrame(header, if (sharedInstalled) null else requireNotNull(shared).handoff())
            }
            sharedInstalled = !usePipe
            lastSubmissionNs = entry
            main.post {
                if (visibleGeneration == header.generation) listener.onSubmitted(header)
            }
        } catch (failure: Exception) {
            Log.w(TAG, "Could not send frame to AI process", failure)
            pending = null
            sharedInstalled = false
            listener.onDrop(Drop.TRANSPORT)
        }
    }

    private fun buffer(size: Int): ByteBuffer {
        if (Build.VERSION.SDK_INT >= 27 && !usePipe) {
            try {
                if (shared?.bytes?.capacity() != size) {
                    clearShared()
                    shared = SharedFrame.create(size)
                }
                return requireNotNull(shared).bytes
            } catch (failure: Exception) {
                Log.w(TAG, "SharedMemory unavailable; using a reliable pipe", failure)
                usePipe = true
            }
        }
        if (pipePixels.size != size) pipePixels = ByteArray(size)
        return ByteBuffer.wrap(pipePixels)
    }

    private fun submitPipe(api: IDetectionService, header: FrameHeader) {
        // An AIDL return value transfers the write FD without signaling a premature pipe close.
        val writeEnd = requireNotNull(api.submitPipeFrame(header))
        // Copy ownership to the writer before the analysis executor can reuse its staging array.
        val bytes = pipePixels
        pipePixels = ByteArray(0)
        try {
            writer.execute {
                try {
                    val output = ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)
                    output.write(bytes)
                    output.close()
                } catch (failure: Exception) {
                    Log.w(TAG, "Camera pipe was closed", failure)
                    runCatching { writeEnd.closeWithError("Camera pipe write failed") }
                } finally {
                    onAnalysis { if (pipePixels.isEmpty()) pipePixels = bytes }
                }
            }
        } catch (failure: Exception) {
            writeEnd.close()
            throw failure
        }
    }

    private fun clearShared() {
        shared?.close()
        shared = null
        sharedInstalled = false
    }

    private fun resetLink() {
        runCatching { remote?.disconnect(generation) }
        remote = null
        pending = null
        clearShared()
        usePipe = Build.VERSION.SDK_INT < 27
        thermalStatus = -1
        lastSubmissionNs = 0
    }

    private fun analysisInterval(): Long = when {
        thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> 250_000_000
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> 125_000_000
        thermalStatus == PowerManager.THERMAL_STATUS_MODERATE -> 66_666_667
        else -> 0
    }

    private fun onAnalysis(action: () -> Unit) {
        try {
            executor.execute(action)
        } catch (_: RejectedExecutionException) {
            // Activity teardown already relinquished the transport.
        }
    }

    private companion object {
        const val TAG = "AndroidFaceIpc"
    }
}
