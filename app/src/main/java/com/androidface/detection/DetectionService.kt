package com.androidface.detection

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock.elapsedRealtimeNanos
import android.system.ErrnoException
import android.util.Log
import com.androidface.ipc.DetectionPacket
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.FrameRegion
import com.androidface.ipc.IDetectionCallback
import com.androidface.ipc.IDetectionService
import com.androidface.ipc.LivenessPacket
import com.androidface.ipc.RecognitionPacket
import com.androidface.ipc.SharedFrame
import com.androidface.recognition.FaceTracks
import com.androidface.recognition.RecognitionRequest
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class DetectionService : Service() {
    private data class Connection(val generation: Long, val callback: IDetectionCallback)
    private class SharedMappingFailure(cause: ErrnoException) : Exception(cause)

    private val worker = processWorker
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean()
    private val tracks = FaceTracks()
    @Volatile private var connection: Connection? = null
    @Volatile private var closing = false
    private var region: FrameRegion? = null
    private var regionGeneration = -1L
    private var pipeBuffer = ByteArray(0)
    @Volatile private var engine: DetectorEngine? = null
    private var edge: EdgeWorker? = null
    private var liveness: LivenessWorker? = null
    private var pendingEdge: Pair<Connection, EdgeWorker.Work>? = null
    private var edgeScheduled = false

    private val binder = object : IDetectionService.Stub() {
        override fun connect(generation: Long, callback: IDetectionCallback) {
            synchronized(this) {
                if (!closing) connection = Connection(generation, callback)
            }
        }

        override fun disconnect(generation: Long) {
            synchronized(this) {
                if (connection?.generation == generation) connection = null
                worker.post {
                    if (regionGeneration == generation) clearRegion()
                    if (connection == null) tracks.clear()
                    if (pendingEdge?.first?.generation == generation) clearPendingEdge()
                }
            }
        }

        override fun submitFrame(frame: FrameHeader, newSharedBuffer: Bundle?) {
            enqueue(frame, newSharedBuffer, null)
        }

        override fun submitPipeFrame(frame: FrameHeader): ParcelFileDescriptor? {
            val pipe = ParcelFileDescriptor.createReliablePipe()
            if (enqueue(frame, null, pipe[0])) return pipe[1]
            pipe[1].close()
            return null
        }

        private fun enqueue(frame: FrameHeader, newSharedBuffer: Bundle?, pipe: ParcelFileDescriptor?): Boolean {
            val received = elapsedRealtimeNanos()
            val link = connection
            if (closing || link == null || link.generation != frame.generation) {
                discard(newSharedBuffer, pipe)
                return false
            }
            if (!busy.compareAndSet(false, true)) {
                discard(newSharedBuffer, pipe)
                val result = packet(frame, received)
                result.status = DetectionStatus.TRANSPORT
                result.detail = "推理进程仍在归还上一帧"
                send(link, result, null)
                return false
            }
            if (!worker.post { process(link, frame, newSharedBuffer, pipe, received) }) {
                busy.set(false)
                discard(newSharedBuffer, pipe)
                return false
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun process(
        link: Connection,
        frame: FrameHeader,
        newSharedBuffer: Bundle?,
        pipe: ParcelFileDescriptor?,
        received: Long
    ) {
        if (closing || connection !== link) {
            discard(newSharedBuffer, pipe)
            busy.set(false)
            return
        }
        val done = AtomicBoolean()
        val watchdog = Runnable {
            if (!done.get()) {
                Log.e(TAG, "Inference worker stalled. Restarting isolated AI process.")
                try {
                    engine?.recordWatchdog()
                } finally {
                    Process.killProcess(Process.myPid())
                }
            }
        }
        main.postDelayed(watchdog, WORKER_DEADLINE_MS)
        val result = packet(frame, received)
        var faces: FloatArray? = null
        var failureStatus = DetectionStatus.TRANSPORT
        var sharedAccepted = false
        var recognition: EdgeWorker.Work? = null
        var inlineResult: RecognitionPacket? = null
        var livenessWork: LivenessWorker.Work? = null
        try {
            require(frame.cropLeft in 0 until frame.cropRight && frame.cropRight <= frame.width)
            require(frame.cropTop in 0 until frame.cropBottom && frame.cropBottom <= frame.height)
            require(frame.rotation in listOf(0, 90, 180, 270))
            require(frame.scoreThreshold in 0.05f..0.95f && frame.nmsThreshold in 0.05f..0.95f)
            val expected = i420Size(frame.width, frame.height)
            val pixels = traced("AndroidFace receive I420") { frameBytes(frame.generation, expected, newSharedBuffer, pipe) }
            sharedAccepted = newSharedBuffer != null && pipe == null
            failureStatus = DetectionStatus.INFERENCE
            val recognizer = edge ?: EdgeWorker(applicationContext, main).also { edge = it }
            val detector = engine ?: DetectorEngine(applicationContext, recognizer.previousEdgeFault).also { engine = it }
            faces = detector.detect(frame, pixels, result)
            result.faceTracks = tracks.update(frame, faces, pixels)
            result.status = DetectionStatus.OK
            if (faces.isNotEmpty()) {
                val classifier = liveness ?: LivenessWorker(applicationContext, processLivenessWorker, main).also { liveness = it }
                livenessWork = traced("AndroidFace MiniFASNetV2 crop") {
                    classifier.prepare(frame, pixels, faces, detector.sameFrameRgb(frame))
                }
                if (classifier.waitingToRetry) {
                    val detail = result.detail.orEmpty()
                    val status = "活体检测暂不可用，正在等待重试"
                    result.detail = if (detail.isEmpty()) status else "$detail · $status"
                }
            }
            if (frame.recognitionMode != RecognitionRequest.OFF) {
                recognition = traced("AndroidFace EdgeFace align") {
                    val cache = if (recognizer.cachedRgb) detector.sameFrameRgb(frame) else null
                    recognizer.prepare(frame, pixels, faces, result.thermalStatus, cache)
                }
            }
            result.recognitionSampled = recognition != null
            if (!recognizer.deferred && recognition != null) {
                done.set(true)
                main.removeCallbacks(watchdog)
                inlineResult = traced("AndroidFace EdgeFace serial") { recognizer.run(recognition) }
                recognition = null
            }
        } catch (failure: SharedMappingFailure) {
            Log.w(TAG, "Shared I420 mapping failed", failure)
            result.status = DetectionStatus.SHARED_MEMORY_UNAVAILABLE
            result.detail = "AI 进程无法映射共享内存，后续帧将使用管道"
        } catch (failure: Exception) {
            Log.e(TAG, "Frame ${frame.cameraSessionId}/${frame.frameId} failed", failure)
            result.status = failureStatus
            result.detail = if (failureStatus == DetectionStatus.TRANSPORT) "无法读取相机帧" else "SCRFD 推理失败"
        } catch (failure: LinkageError) {
            Log.e(TAG, "Android runtime cannot load ONNX Runtime", failure)
            result.status = DetectionStatus.INFERENCE
            result.detail = "无法加载 ONNX Runtime"
        } finally {
            if (result.status != DetectionStatus.OK) tracks.clear()
            if (!sharedAccepted) discard(newSharedBuffer, pipe)
            if (result.resultNs == 0L) result.resultNs = elapsedRealtimeNanos()
            busy.set(false)
            try {
                if (connection === link) {
                    traced("AndroidFace send detection") { send(link, result, faces) }
                    if (result.status == DetectionStatus.OK) {
                        livenessWork?.let { work ->
                            requireNotNull(liveness).submit(work, { connection === link }) { sendLiveness(link, it) }
                        }
                        livenessWork = null
                    }
                    inlineResult?.let { sendRecognition(link, it) }
                    recognition?.let { scheduleRecognition(link, it) }
                }
            } finally {
                if (livenessWork != null) liveness?.discard()
                done.set(true)
                main.removeCallbacks(watchdog)
            }
        }
    }

    private fun scheduleRecognition(link: Connection, work: EdgeWorker.Work) {
        clearPendingEdge()
        pendingEdge = link to work
        if (edgeScheduled) return
        edgeScheduled = worker.post {
            edgeScheduled = false
            val (owner, latest) = pendingEdge ?: return@post
            pendingEdge = null
            if (connection !== owner || elapsedRealtimeNanos() - latest.frame.analyzerEntryNs > 600_000_000L) {
                latest.crops.forEach { it.pixels.fill(0f) }
                return@post
            }
            val result = traced("AndroidFace EdgeFace deferred") { requireNotNull(edge).run(latest) }
            sendRecognition(owner, result)
        }
    }

    private fun clearPendingEdge() {
        pendingEdge?.second?.crops?.forEach { it.pixels.fill(0f) }
        pendingEdge = null
    }

    private fun sendRecognition(link: Connection, result: RecognitionPacket) {
        try {
            if (connection === link) link.callback.onRecognition(result)
        } catch (failure: RemoteException) {
            Log.w(TAG, "Client disconnected before receiving EdgeFace result", failure)
        } finally {
            result.embeddings?.fill(0f)
        }
    }

    private fun sendLiveness(link: Connection, result: LivenessPacket) {
        try {
            if (connection === link) link.callback.onLiveness(result)
        } catch (failure: RemoteException) {
            Log.w(TAG, "Client disconnected before receiving MiniFASNetV2 result", failure)
        }
    }

    private fun frameBytes(
        generation: Long,
        expected: Int,
        newSharedBuffer: Bundle?,
        pipe: ParcelFileDescriptor?
    ): ByteBuffer {
        if (pipe != null) {
            require(newSharedBuffer == null)
            if (pipeBuffer.size != expected) pipeBuffer = ByteArray(expected)
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe)).use {
                it.readFully(pipeBuffer)
                check(it.read() == -1) { "Unexpected bytes after the I420 frame" }
            }
            return ByteBuffer.wrap(pipeBuffer)
        }
        if (Build.VERSION.SDK_INT >= 27 && newSharedBuffer != null) {
            clearRegion()
            val mapped = try {
                SharedFrame.receive(newSharedBuffer, expected)
            } catch (failure: ErrnoException) {
                throw SharedMappingFailure(failure)
            }
            region = mapped
            regionGeneration = generation
        }
        val mapped = requireNotNull(region)
        check(regionGeneration == generation && mapped.bytes.capacity() == expected)
        return mapped.bytes
    }

    private fun discard(bundle: Bundle?, pipe: ParcelFileDescriptor?) {
        runCatching { pipe?.close() }
        if (Build.VERSION.SDK_INT >= 27 && bundle != null) runCatching { SharedFrame.discard(bundle) }
    }

    private fun send(link: Connection, result: DetectionPacket, faces: FloatArray?) {
        try {
            if (faces != null) {
                val chunkSize = 512 * FACE_FIELDS
                for (start in faces.indices step chunkSize) {
                    val chunk = faces.copyOfRange(start, minOf(start + chunkSize, faces.size))
                    link.callback.onFaces(result.generation, result.cameraSessionId, result.frameId, chunk)
                }
            }
            link.callback.onComplete(result)
        } catch (failure: RemoteException) {
            Log.w(TAG, "Client disconnected while receiving a result", failure)
        }
    }

    private fun packet(frame: FrameHeader, received: Long) = DetectionPacket().apply {
        generation = frame.generation
        cameraSessionId = frame.cameraSessionId
        frameId = frame.frameId
        inputHeight = frame.inputHeight
        inputWidth = frame.inputWidth
        serviceReceivedNs = received
        thermalStatus = -1
    }

    private fun clearRegion() {
        region?.close()
        region = null
        regionGeneration = -1L
    }

    override fun onDestroy() {
        closing = true
        connection = null
        worker.post {
            clearRegion()
            tracks.clear()
            clearPendingEdge()
            liveness?.close()
            liveness = null
            try {
                edge?.close()
            } finally {
                edge = null
                engine?.close()
                engine = null
            }
        }
        super.onDestroy()
    }

    private companion object {
        const val TAG = "AndroidFaceAI"
        const val WORKER_DEADLINE_MS = 20_000L
        // The next Service instance queues its first frame behind the previous instance's cleanup.
        val processWorker: Handler by lazy {
            val thread = HandlerThread("AndroidFace-inference").apply { start() }
            Handler(thread.looper)
        }
        val processLivenessWorker: Handler by lazy {
            val thread = HandlerThread("AndroidFace-liveness", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
            Handler(thread.looper)
        }
    }
}
