package com.androidface.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.viewfinder.core.TransformationInfo
import androidx.camera.viewfinder.core.camera2.Camera2TransformationInfo
import androidx.core.content.ContextCompat
import com.androidface.detection.CaptureAspect
import com.androidface.detection.CaptureOutput
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.TreeMap
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred

internal data class PreviewSpec(
    val size: Size,
    val transformation: TransformationInfo,
    val aspects: List<CaptureAspect>
) {
    val sensorRotation get() = transformation.sourceRotation
}

internal data class PreviewGeometry(
    val session: Long,
    val analysisInPreview: RectF,
    val visibleCrop: RectF
)

internal fun frontRotation(sensor: Int, display: Int) = (sensor + display) % 360

internal class FrontCamera(context: Context, private val analyzer: Executor, private val listener: Listener) {
    interface Listener {
        fun onPreviewSpec(spec: PreviewSpec)
        fun onCameraSession(geometry: PreviewGeometry?)
        fun onImage(image: Image, session: Long, cameraId: String, timestampRealtime: Boolean, rotation: Int)
        fun onCapture(session: Long, sensorNs: Long, exposureNs: Long)
        fun onCameraStatus(streaming: Boolean, message: String)
        fun onOutputRejected(requested: CaptureOutput, restored: CaptureOutput?)
    }

    private data class Profile(
        val id: String,
        val spec: PreviewSpec,
        val activeArray: Rect,
        val sizes: List<Size>,
        val timestampRealtime: Boolean,
        val disableRotateAndCrop: Boolean
    ) {
        fun candidates(output: CaptureOutput): List<Size> = sizes.filter { it.matches(output.aspect) }
            .sortedWith(compareBy<Size> { it.width > 1920 || it.height > 1080 }
                .thenBy { abs(it.width - output.width) }.thenBy { it.width })

        fun geometry(session: Long, size: Size, crop: Rect): PreviewGeometry {
            val preview = centerCrop(crop, spec.size)
            val analysis = centerCrop(crop, size)
            val scaleX = spec.size.width / preview.width()
            val scaleY = spec.size.height / preview.height()
            val mapped = RectF(
                (analysis.left - preview.left) * scaleX, (analysis.top - preview.top) * scaleY,
                (analysis.right - preview.left) * scaleX, (analysis.bottom - preview.top) * scaleY
            )
            val visible = RectF(mapped).apply { intersect(0f, 0f, spec.size.width.toFloat(), spec.size.height.toFloat()) }
            return PreviewGeometry(session, mapped, visible)
        }
    }

    private class Stream(
        val device: CameraDevice, val surface: Surface, var output: CaptureOutput, val size: Size,
        val reader: ImageReader, var geometry: PreviewGeometry, var crop: Rect
    ) {
        var session: CameraCaptureSession? = null
        val captureCrops = TreeMap<Long, Rect>()
        var waitingImage: Image? = null
        var frameAt = 0L
        var configuredAt = 0L
        var analyzing = false
        var retired = false
    }

    private val context = context.applicationContext
    private val manager = context.getSystemService(CameraManager::class.java)
    private val appOps = context.getSystemService(AppOpsManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("AndroidFace-camera").apply { start() }
    private val worker = Handler(thread.looper)
    private var running = false
    private var disposed = false
    private var opening = false
    private var discardOpen = false
    private var device: CameraDevice? = null
    private var closing: CameraDevice? = null
    private var nextOpenAt = 0L
    private var profile: Profile? = null
    private var surface: Surface? = null
    private var active: Stream? = null
    private val streams = mutableSetOf<Stream>()
    private val detached = mutableMapOf<Surface, CompletableDeferred<Unit>>()
    private var analysisInFlight = false
    private var requested = CaptureOutput()
    private var lastWorking: Pair<CaptureOutput, Size>? = null
    private val failedSizes = mutableSetOf<Size>()
    private var outputRejected = false
    private var recoveryAttempted = false
    private var status: Pair<Boolean, String>? = null
    @Volatile private var activeSession = 0L
    @Volatile var displayRotation = 0

    private val monitor = object : Runnable {
        override fun run() {
            if (!running) return
            reconcile()
            val stream = active
            if (stream != null && stream.configuredAt != 0L &&
                elapsedRealtimeNanos() - maxOf(stream.configuredAt, stream.frameAt) >= FRAME_TIMEOUT_NS
            ) {
                if (stream.frameAt == 0L && lastWorking?.second != stream.size) {
                    Log.w(TAG, "No first frame for YUV ${stream.size}; trying another output")
                    stream.session?.close()
                    configurationFailed(stream)
                } else if (!recoveryAttempted) {
                    recoveryAttempted = true
                    Log.w(TAG, "Recovering stalled capture session on camera ${stream.device.id}")
                    configure(stream.device, stream.surface, checkNotNull(profile), stream.size)
                } else report(false, "前置相机画面已中断")
            }
            worker.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    fun start(output: CaptureOutput) {
        worker.post {
            if (disposed) return@post
            if (!running || requested != output) resetAttempts()
            requested = output
            if (!running) {
                running = true
                status = null
                worker.post(monitor)
            }
            reconcile()
        }
    }

    fun attach(target: Surface) {
        worker.post {
            if (disposed) return@post
            surface = target
            reconcile()
        }
    }

    suspend fun detach(target: Surface) {
        val released = CompletableDeferred<Unit>()
        if (worker.post {
                if (surface === target) {
                    surface = null
                    setActive(null)
                    if (running) report(false, "正在等待前置相机画面")
                }
                detached[target] = released
                streams.filter { it.surface === target }.forEach { it.session?.close() }
                releaseDetached(target)
            }) released.await()
    }

    fun stop() {
        worker.post { stopOnWorker("activity stopped") }
    }

    fun close() {
        worker.post {
            disposed = true
            stopOnWorker("activity destroyed")
            finishThread()
        }
    }

    fun retry() {
        worker.post {
            if (!running) return@post
            resetAttempts()
            nextOpenAt = 0L
            val stream = active
            if (stream?.session != null && status?.first != true) {
                configure(stream.device, stream.surface, checkNotNull(profile), stream.size)
            } else reconcile()
        }
    }

    private fun resetAttempts() {
        failedSizes.clear()
        outputRejected = false
        recoveryAttempted = false
    }

    private fun reconcile() {
        if (!running) return
        if (cameraAccessBlocked()) {
            closeDevice("camera access blocked")
            report(false, "系统已限制相机访问，解除后将自动重连")
            return
        }
        val info = profile ?: loadProfile()?.also {
            profile = it
            main.post { listener.onPreviewSpec(it.spec) }
        } ?: return
        val target = surface?.takeIf { it.isValid } ?: return
        val current = active
        if (current != null && (current.session == null ||
                (current.surface === target && current.output == requested))) return
        if (outputRejected) return
        val choices = info.candidates(requested)
        val preferred = lastWorking?.takeIf { it.first == requested }?.second
        val size = preferred?.takeIf { it in choices && it !in failedSizes }
            ?: choices.firstOrNull { it !in failedSizes }
        if (size == null) {
            val rejected = requested
            val restore = lastWorking?.first?.takeUnless { it == rejected }
            outputRejected = true
            if (restore != null) {
                requested = restore
                resetAttempts()
            }
            main.post { listener.onOutputRejected(rejected, restore) }
            if (restore != null) reconcile() else if (current == null || current.frameAt == 0L) {
                report(false, "无法配置 ${rejected.aspect.label} 前摄分析输出")
            }
            return
        }
        val camera = device
        if (camera == null) {
            if (!opening && closing == null && elapsedRealtimeNanos() >= nextOpenAt) open(info.id)
            return
        }
        if (current != null && current.surface === target && current.size == size) {
            lastWorking = requested to size
            current.output = requested
            return
        }
        configure(camera, target, info, size)
    }

    private fun loadProfile(): Profile? = try {
        val id = manager.cameraIdList.firstOrNull { candidate ->
            manager.getCameraCharacteristics(candidate).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        } ?: error("No front camera")
        val chars = manager.getCameraCharacteristics(id)
        val map = checkNotNull(chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
        val sensor = checkNotNull(chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val preview = previewSizes.minWithOrNull(
            compareBy<Size> { it.width > 1280 || it.height > 720 }
                .thenBy { abs(it.width.toDouble() / it.height - sensor.width().toDouble() / sensor.height()) }
                .thenBy { abs(it.width - 640) }
        ) ?: error("No preview sizes")
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
            it.width in 1..8192 && it.height in 1..8192
        }
        val spec = PreviewSpec(preview, Camera2TransformationInfo.createFromCharacteristics(chars),
            CaptureAspect.entries.filter { aspect -> sizes.any { it.matches(aspect) } })
        Log.i(TAG, "Front camera $id: preview=$preview; YUV=${sizes.joinToString()}")
        Profile(id, spec, sensor, sizes, chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            Build.VERSION.SDK_INT >= 31 && CaptureRequest.SCALER_ROTATE_AND_CROP in chars.availableCaptureRequestKeys)
    } catch (failure: Exception) {
        if (status?.second != "无法读取前置相机输出") Log.w(TAG, "Cannot read front camera capabilities", failure)
        report(false, "无法读取前置相机输出")
        null
    }

    @SuppressLint("MissingPermission")
    private fun open(id: String) {
        opening = true
        discardOpen = false
        report(false, "正在打开前置相机")
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    device = camera
                    Log.i(TAG, "CameraDevice opened id=${camera.id}")
                    if (discardOpen || !running || cameraAccessBlocked()) closeDevice("open no longer needed")
                    else reconcile()
                }

                override fun onDisconnected(camera: CameraDevice) = lost(camera, "camera disconnected")

                override fun onError(camera: CameraDevice, error: Int) = lost(camera, "device error $error")

                override fun onClosed(camera: CameraDevice) {
                    Log.i(TAG, "CameraDevice closed id=${camera.id}")
                    if (closing === camera) closing = null
                    streams.filter { it.device === camera }.forEach(::retire)
                    finishThread()
                    reconcile()
                }
            }, worker)
        } catch (failure: Exception) {
            opening = false
            nextOpenAt = elapsedRealtimeNanos() + OPEN_RETRY_NS
            Log.w(TAG, "CameraDevice open failed", failure)
            report(false, "无法打开前置相机")
        }
    }

    private fun lost(camera: CameraDevice, reason: String) {
        if (closing === camera) return
        opening = false
        device = camera
        nextOpenAt = elapsedRealtimeNanos() + OPEN_RETRY_NS
        closeDevice(reason)
        if (running) report(false, "前置相机暂不可用，正在等待恢复")
    }

    @Suppress("DEPRECATION")
    private fun configure(camera: CameraDevice, target: Surface, info: Profile, size: Size) {
        val reader = try {
            // Leave two slots for acquireLatestImage while one image is being analyzed and one awaits metadata.
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not allocate YUV $size", failure)
            failedSizes.add(size)
            reconcile()
            return
        }
        val stream = Stream(camera, target, requested, size, reader,
            info.geometry(elapsedRealtimeNanos(), size, info.activeArray), info.activeArray)
        streams.add(stream)
        val previous = active
        setActive(stream)
        report(false, "正在配置 ${requested.aspect.label} 前摄分析输出")
        reader.setOnImageAvailableListener({ readFrame(stream, info) }, worker)
        Log.i(TAG, "Configuring session ${stream.geometry.session} on camera ${camera.id}: YUV=$size")
        try {
            camera.createCaptureSession(listOf(target, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    stream.session = session
                    if (active !== stream || device !== camera || target !== surface) {
                        session.close()
                        return
                    }
                    if (stream.output != requested) {
                        reconcile()
                        if (active !== stream) return
                    }
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(target)
                            addTarget(reader.surface)
                            if (info.disableRotateAndCrop && Build.VERSION.SDK_INT >= 31) {
                                set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                            }
                        }.build()
                        session.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
                            ) {
                                if (active !== stream) return
                                val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                val crop = result.get(CaptureResult.SCALER_CROP_REGION)
                                    ?.takeUnless(Rect::isEmpty) ?: info.activeArray
                                val waiting = stream.waitingImage
                                if (waiting?.timestamp == timestamp) {
                                    stream.waitingImage = null
                                    submitImage(stream, info, waiting, crop)
                                } else {
                                    stream.captureCrops[timestamp] = crop
                                    if (stream.captureCrops.size > CAPTURE_METADATA_LIMIT) {
                                        stream.captureCrops.pollFirstEntry()
                                    }
                                }
                                listener.onCapture(stream.geometry.session, timestamp,
                                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
                            }
                        }, worker)
                        stream.configuredAt = elapsedRealtimeNanos()
                    } catch (failure: Exception) {
                        Log.w(TAG, "Repeating request failed for YUV $size", failure)
                        session.close()
                        configurationFailed(stream)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Unsupported preview + YUV $size combination on camera ${camera.id}")
                    retire(stream)
                    configurationFailed(stream)
                }

                override fun onClosed(session: CameraCaptureSession) {
                    retire(stream)
                    if (active === stream) configurationFailed(stream)
                }
            }, worker)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not configure YUV $size", failure)
            previous?.session?.close()
            retire(stream)
            configurationFailed(stream)
        }
    }

    private fun configurationFailed(stream: Stream) {
        if (active !== stream) return
        setActive(null)
        if (stream.output == requested) failedSizes.add(stream.size)
        reconcile()
    }

    private fun readFrame(stream: Stream, info: Profile) {
        if (stream.retired) return
        val image = stream.reader.acquireLatestImage() ?: return
        if (active !== stream) {
            image.close()
            return
        }
        if (image.width != stream.size.width || image.height != stream.size.height) {
            Log.w(TAG, "Requested YUV ${stream.size}, received ${image.width}x${image.height}")
            image.close()
            stream.session?.close()
            configurationFailed(stream)
            return
        }
        if (stream.frameAt == 0L) {
            Log.i(TAG, "First frame session ${stream.geometry.session}: ${image.width}x${image.height}")
            lastWorking = stream.output to stream.size
        }
        stream.frameAt = elapsedRealtimeNanos()
        recoveryAttempted = false
        report(true, "")
        stream.waitingImage?.close()
        stream.waitingImage = null
        val crop = stream.captureCrops.remove(image.timestamp)
        stream.captureCrops.headMap(image.timestamp, false).clear()
        if (crop == null) {
            stream.waitingImage = image
        } else {
            submitImage(stream, info, image, crop)
        }
    }

    private fun submitImage(stream: Stream, info: Profile, image: Image, crop: Rect) {
        if (crop != stream.crop) {
            stream.crop = crop
            stream.geometry = info.geometry(elapsedRealtimeNanos(), stream.size, crop)
            publishSession(stream.geometry)
            // The model clears old results when the geometry changes. The preview is still streaming.
            main.post { listener.onCameraStatus(true, "") }
        }
        if (analysisInFlight) {
            image.close()
            return
        }
        val session = stream.geometry.session
        val rotation = frontRotation(info.spec.sensorRotation, displayRotation)
        analysisInFlight = true
        stream.analyzing = true
        try {
            analyzer.execute {
                try {
                    if (activeSession == session) listener.onImage(image, session, info.id, info.timestampRealtime, rotation)
                    else image.close()
                } finally {
                    worker.post {
                        stream.analyzing = false
                        analysisInFlight = false
                        releaseReader(stream)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            image.close()
            stream.analyzing = false
            analysisInFlight = false
        }
    }

    private fun setActive(stream: Stream?) {
        if (active === stream) return
        active?.waitingImage?.close()
        active?.waitingImage = null
        active = stream
        publishSession(stream?.geometry)
    }

    private fun publishSession(geometry: PreviewGeometry?) {
        activeSession = geometry?.session ?: 0L
        main.post { listener.onCameraSession(geometry) }
    }

    private fun retire(stream: Stream) {
        if (stream.retired) return
        stream.retired = true
        stream.reader.setOnImageAvailableListener(null, null)
        releaseDetached(stream.surface)
        releaseReader(stream)
    }

    private fun releaseDetached(target: Surface) {
        if (streams.none { it.surface === target && !it.retired }) detached.remove(target)?.complete(Unit)
    }

    private fun releaseReader(stream: Stream) {
        if (stream.retired && !stream.analyzing && streams.remove(stream)) {
            stream.reader.close()
            finishThread()
        }
    }

    private fun stopOnWorker(reason: String) {
        running = false
        worker.removeCallbacks(monitor)
        closeDevice(reason)
    }

    private fun closeDevice(reason: String) {
        discardOpen = true
        setActive(null)
        val camera = device ?: return
        device = null
        closing = camera
        Log.i(TAG, "Closing CameraDevice id=${camera.id} ($reason)")
        camera.close()
    }

    private fun finishThread() {
        if (disposed && !opening && device == null && closing == null && streams.isEmpty()) thread.quitSafely()
    }

    @Suppress("DEPRECATION")
    private fun cameraAccessBlocked(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return true
        }
        val mode = appOps?.checkOpNoThrow(AppOpsManager.OPSTR_CAMERA, Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED
    }

    private fun report(streaming: Boolean, message: String) {
        val next = streaming to message
        if (status == next) return
        status = next
        main.post { listener.onCameraStatus(streaming, message) }
    }

    private companion object {
        const val TAG = "AndroidFaceCamera"
        const val CHECK_INTERVAL_MS = 500L
        const val FRAME_TIMEOUT_NS = 4_000_000_000L
        const val OPEN_RETRY_NS = 2_000_000_000L
        const val CAPTURE_METADATA_LIMIT = 8

        fun Size.matches(aspect: CaptureAspect): Boolean = width * aspect.height == height * aspect.width

        fun centerCrop(sensor: Rect, size: Size): RectF {
            val scale = minOf(sensor.width().toFloat() / size.width, sensor.height().toFloat() / size.height)
            val halfWidth = size.width * scale / 2
            val halfHeight = size.height * scale / 2
            return RectF(sensor.exactCenterX() - halfWidth, sensor.exactCenterY() - halfHeight,
                sensor.exactCenterX() + halfWidth, sensor.exactCenterY() + halfHeight)
        }
    }
}
