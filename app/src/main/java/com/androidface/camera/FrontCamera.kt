package com.androidface.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import android.util.Size
import android.view.View
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import kotlin.math.abs

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal class FrontCamera(
    context: Context,
    private val owner: LifecycleOwner,
    private val analyzer: ExecutorService,
    private val listener: Listener
) {
    interface Listener {
        fun onCameraSession(session: Long)
        fun onImage(image: ImageProxy, session: Long, cameraId: String, timestampRealtime: Boolean)
        fun onCapture(session: Long, sensorNs: Long, exposureNs: Long)
        fun onCameraStatus(streaming: Boolean, message: String)
    }

    private data class ViewGeometry(val width: Int, val height: Int, val rotation: Int, val capture: Int)

    private val main = Handler(Looper.getMainLooper())
    private val providerFuture = ProcessCameraProvider.getInstance(context)
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private var provider: ProcessCameraProvider? = null
    private var view: PreviewView? = null
    private var analysis: ImageAnalysis? = null
    private var preview: Preview? = null
    private var cameraState: androidx.lifecycle.LiveData<androidx.camera.core.CameraState>? = null
    private var geometry: ViewGeometry? = null
    private var hadStreamingPreview = false
    private var running = false
    private var capture = 960
    private val bindLater = Runnable { bind() }
    private val onLayout = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (r - l != or - ol || b - t != ob - ot) scheduleBind()
    }
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (view?.display?.displayId == displayId) scheduleBind()
        }
    }

    init {
        providerFuture.addListener({
            try {
                provider = providerFuture.get()
                scheduleBind()
            } catch (failure: Exception) {
                Log.e(TAG, "CameraX initialization failed", failure)
                listener.onCameraStatus(false, "相机初始化失败")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun attach(previewView: PreviewView?) {
        if (view === previewView) return
        view?.removeOnLayoutChangeListener(onLayout)
        view?.previewStreamState?.removeObservers(owner)
        unbind()
        view = previewView
        previewView?.addOnLayoutChangeListener(onLayout)
        previewView?.previewStreamState?.observe(owner) { state ->
            if (running && geometry != null) {
                publishPreviewState(state == PreviewView.StreamState.STREAMING)
            }
        }
        scheduleBind()
    }

    fun start(captureWidth: Int) {
        capture = captureWidth
        if (!running) {
            running = true
            displayManager.registerDisplayListener(displays, main)
        }
        scheduleBind()
    }

    fun stop() {
        if (running) displayManager.unregisterDisplayListener(displays)
        running = false
        main.removeCallbacks(bindLater)
        unbind()
    }

    fun retry() {
        unbind()
        scheduleBind()
    }

    private fun scheduleBind() {
        main.removeCallbacks(bindLater)
        if (running) main.postDelayed(bindLater, 80)
    }

    private fun bind() {
        val cameraProvider = provider ?: return
        val target = view ?: return
        val rotation = target.display?.rotation ?: return
        val viewport = target.getViewPort(rotation) ?: return
        val next = ViewGeometry(target.width, target.height, rotation, capture)
        if (!running || geometry == next) return
        Log.d(TAG, "Binding front camera at ${next.width}×${next.height}, rotation ${next.rotation}")
        unbind()
        val selector = CameraSelector.DEFAULT_FRONT_CAMERA
        try {
            if (!cameraProvider.hasCamera(selector)) {
                listener.onCameraStatus(false, "设备没有可用的前置相机")
                return
            }
            val session = elapsedRealtimeNanos()
            listener.onCameraSession(session)
            val previewBuilder = Preview.Builder().setTargetRotation(rotation)
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        cameraSession: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        val time = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                        listener.onCapture(session, time, result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0)
                    }
                }
            )
            val visible = previewBuilder.build().also {
                it.setSurfaceProvider(target.surfaceProvider)
                preview = it
            }
            val analysisCase = ImageAnalysis.Builder()
                .setTargetRotation(rotation)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(resolution(next.capture))
                .build().also { analysis = it }
            val group = UseCaseGroup.Builder().setViewPort(viewport)
                .addUseCase(visible).addUseCase(analysisCase).build()
            val camera = cameraProvider.bindToLifecycle(owner, selector, group)
            val cameraInfo = Camera2CameraInfo.from(camera.cameraInfo)
            val timestampRealtime = cameraInfo.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE
            ) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val cameraId = cameraInfo.cameraId
            analysisCase.setAnalyzer(analyzer) { image ->
                listener.onImage(image, session, cameraId, timestampRealtime)
            }
            geometry = next
            cameraState = camera.cameraInfo.cameraState.also {
                it.observe(owner) { state ->
                    if (state.error != null) {
                        listener.onCameraStatus(false, "前置相机暂不可用（错误 ${state.error?.code}）")
                    }
                }
            }
            publishPreviewState(target.previewStreamState.value == PreviewView.StreamState.STREAMING)
        } catch (failure: Exception) {
            Log.e(TAG, "Could not bind front camera", failure)
            unbind()
            listener.onCameraStatus(false, "无法打开前置相机")
        }
    }

    private fun publishPreviewState(streaming: Boolean) {
        if (streaming) hadStreamingPreview = true
        val message = when {
            streaming -> ""
            hadStreamingPreview -> "前置相机画面已中断"
            else -> "正在等待前置相机画面"
        }
        listener.onCameraStatus(streaming, message)
    }

    private fun resolution(preferredWidth: Int): ResolutionSelector {
        val preferredHeight = preferredWidth * 3 / 4
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionFilter { supported, _ ->
                supported.sortedWith(
                    compareBy<Size> {
                        val width = maxOf(it.width, it.height)
                        val height = minOf(it.width, it.height)
                        when {
                            width == preferredWidth && height == preferredHeight -> 0
                            width <= 1280 && height <= 960 && abs(width * 3 - height * 4) <= 4 -> 1
                            width <= 1280 && height <= 960 -> 2
                            else -> 3
                        }
                    }.thenBy {
                        abs(maxOf(it.width, it.height) - preferredWidth) +
                            abs(minOf(it.width, it.height) - preferredHeight)
                    }
                )
            }.build()
    }

    private fun unbind() {
        if (geometry != null || preview != null || analysis != null) listener.onCameraSession(0L)
        geometry = null
        hadStreamingPreview = false
        cameraState?.removeObservers(owner)
        cameraState = null
        analysis?.clearAnalyzer()
        val previous = listOfNotNull(preview, analysis)
        if (previous.isNotEmpty()) provider?.unbind(*previous.toTypedArray())
        analysis = null
        preview = null
    }

    private companion object {
        const val TAG = "AndroidFaceCamera"
    }
}
