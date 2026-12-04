package com.androidface.ui

import android.hardware.display.DisplayManager
import android.view.Surface as CameraSurface
import androidx.camera.viewfinder.compose.MutableCoordinateTransformer
import androidx.camera.viewfinder.compose.Viewfinder
import androidx.camera.viewfinder.core.ImplementationMode
import androidx.camera.viewfinder.core.TransformationInfo
import androidx.camera.viewfinder.core.ViewfinderSurfaceRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androidface.DetectionScreenModel
import com.androidface.ScreenResult
import com.androidface.detection.Backend
import com.androidface.detection.CaptureAspect
import com.androidface.detection.DetectionConfig
import com.androidface.detection.InputShape
import com.androidface.detection.milliseconds
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

private val background = Color(0xff101417)
private val panel = Color(0xff191f23)
private val border = Color(0xff323a3f)
private val ink = Color(0xffeef4f3)
private val secondary = Color(0xffaab8b9)
private val mint = Color(0xff83e4bd)
private val amber = Color(0xffffcc85)
private val frameShape = RoundedCornerShape(20.dp)

private enum class Sheet { SETTINGS, DIAGNOSTICS, ROSTER }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetectionScreen(
    model: DetectionScreenModel,
    granted: Boolean,
    useSystemSettings: Boolean,
    requestCamera: () -> Unit,
    openCameraSettings: () -> Unit
) {
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    val previewPanel = remember(model, requestCamera, openCameraSettings) {
        movableContentOf { permitted: Boolean, settings: Boolean, modifier: Modifier ->
            PreviewPanel(model, permitted, settings, requestCamera, openCameraSettings, modifier)
        }
    }
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = mint, onPrimary = Color(0xff08261b), surface = panel,
            onSurface = ink, onSurfaceVariant = secondary, background = background, outline = border
        )
    ) {
        Surface(color = background, modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(
                Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                    .padding(horizontal = 16.dp)
            ) {
                val wide = maxWidth >= 660.dp && maxHeight < 680.dp
                Column(Modifier.fillMaxSize().padding(top = 6.dp, bottom = 12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("人脸检测", color = ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                            Text("前置相机 · SCRFD-500M-KPS", color = secondary, fontSize = 12.sp)
                        }
                        TextButton(onClick = { sheet = Sheet.ROSTER }) { Text("名册") }
                        TextButton(onClick = { sheet = Sheet.DIAGNOSTICS }) { Text("诊断") }
                        TextButton(onClick = { sheet = Sheet.SETTINGS }) { Text("设置") }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (wide) {
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            previewPanel(granted, useSystemSettings, Modifier.weight(1f).fillMaxHeight())
                            Column(Modifier.weight(0.55f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                                StatusPanel(model)
                            }
                        }
                    } else {
                        previewPanel(granted, useSystemSettings, Modifier.weight(0.82f).fillMaxWidth())
                        Spacer(Modifier.height(12.dp))
                        Column(Modifier.weight(0.18f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                            StatusPanel(model)
                        }
                    }
                }
            }
        }
        if (sheet != null) {
            ModalBottomSheet(onDismissRequest = { sheet = null }, containerColor = panel) {
                when (sheet) {
                    Sheet.SETTINGS -> SettingsPanel(model.config, model.previewSpec?.aspects.orEmpty(), onApply = {
                        model.update(it)
                        sheet = null
                    })
                    Sheet.DIAGNOSTICS -> DiagnosticsPanel(model)
                    Sheet.ROSTER -> RosterPanel(model.recognition) { sheet = null }
                    null -> Unit
                }
            }
        }
    }
}

@Composable
private fun PreviewPanel(
    model: DetectionScreenModel,
    granted: Boolean,
    useSystemSettings: Boolean,
    requestCamera: () -> Unit,
    openCameraSettings: () -> Unit,
    modifier: Modifier
) {
    var badgeHeight by remember { mutableStateOf(0) }
    val result = model.result
    Box(
        modifier.clip(frameShape).background(Color(0xff090d0f)).border(1.dp, border, frameShape)
    ) {
        if (granted) {
            CameraPreview(model, badgeHeight, Modifier.matchParentSize())
            EnrollmentControls(model.recognition, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp))
            if (model.previewReady) {
                Row(
                    Modifier.align(Alignment.TopStart).onSizeChanged { badgeHeight = it.height }.padding(12.dp)
                        .background(Color(0xdb101417), RoundedCornerShape(9.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(7.dp).background(if (model.aiReady) mint else amber, CircleShape))
                    Text(if (model.aiReady) "前摄实时" else "AI 重连中", fontSize = 12.sp, color = ink)
                    if (model.overlay != null && result != null) {
                        Text("${milliseconds(result.detectorNs).roundToInt()} ms",
                            color = mint, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            } else {
                Box(Modifier.matchParentSize().background(Color(0xff090d0f)))
                Column(
                    Modifier.align(Alignment.Center).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(model.cameraMessage, color = secondary)
                    if (!model.cameraMessage.startsWith("正在")) {
                        TextButton(onClick = model::retryCamera) { Text("重试相机") }
                    }
                }
            }
        } else {
            Column(
                Modifier.align(Alignment.Center).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("开启前置相机", color = ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text("允许使用相机后开始实时检测", color = secondary, fontSize = 13.sp)
                Button(onClick = requestCamera) { Text(if (useSystemSettings) "打开系统设置" else "允许使用相机") }
                if (!useSystemSettings) {
                    TextButton(onClick = openCameraSettings) { Text("系统权限设置") }
                }
            }
        }
    }
}

@Composable
private fun CameraPreview(model: DetectionScreenModel, badgeHeight: Int, modifier: Modifier) {
    val spec = model.previewSpec ?: return
    val view = LocalView.current
    DisposableEffect(view, model) {
        val displays = view.context.getSystemService(DisplayManager::class.java)
        fun updateRotation() {
            val rotation = when (view.display?.rotation) {
                CameraSurface.ROTATION_90 -> 90
                CameraSurface.ROTATION_180 -> 180
                CameraSurface.ROTATION_270 -> 270
                else -> 0
            }
            model.setDisplayRotation(rotation)
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) { updateRotation() }
        }
        displays.registerDisplayListener(listener, null)
        updateRotation()
        onDispose { displays.unregisterDisplayListener(listener) }
    }

    val request = remember(spec.size) {
        ViewfinderSurfaceRequest(spec.size.width, spec.size.height, ImplementationMode.EMBEDDED)
    }
    val coordinates = remember { MutableCoordinateTransformer() }
    val geometry = model.previewGeometry
    val crop = geometry?.visibleCrop
    val rotation = model.previewRotation
    val sourceRatio = (crop?.width() ?: spec.size.width.toFloat()) / (crop?.height() ?: spec.size.height.toFloat())
    val viewRatio = if (rotation % 180 == 0) sourceRatio else 1f / sourceRatio
    val transform = TransformationInfo(
        sourceRotation = rotation,
        isSourceMirroredHorizontally = spec.transformation.isSourceMirroredHorizontally,
        isSourceMirroredVertically = spec.transformation.isSourceMirroredVertically,
        cropRectLeft = crop?.left ?: 0f,
        cropRectTop = crop?.top ?: 0f,
        cropRectRight = crop?.right ?: spec.size.width.toFloat(),
        cropRectBottom = crop?.bottom ?: spec.size.height.toFloat()
    )
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.aspectRatio(viewRatio)) {
            Viewfinder(request, Modifier.matchParentSize(), transform, coordinates) {
                onSurfaceSession {
                    val target = surface
                    model.attach(target)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { model.detach(target) }
                    }
                }
            }
            FaceOverlay(coordinates, geometry, model.overlay, model, badgeHeight, Modifier.matchParentSize())
        }
    }
}

@Composable
private fun StatusPanel(model: DetectionScreenModel) {
    val result = model.result
    val packet = result?.packet
    Column(
        Modifier.fillMaxWidth().clip(frameShape).background(panel).border(1.dp, border, frameShape)
            .padding(horizontal = 15.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Metric("画面人脸", model.overlay?.let { "${it.count} 张" } ?: "—", Modifier.weight(1f))
            Metric("检测耗时", formatTime(result?.let { milliseconds(it.detectorNs) }), Modifier.weight(1f))
            Metric("结果更新", model.snapshot.resultFps?.let { "${decimal(it)} FPS" } ?: "—", Modifier.weight(1f))
        }
        HorizontalDivider(color = border)
        val runtime = packet?.let {
            "${Backend.entries[it.backend].label} · ${it.threads} 线程${if (it.calibrating) " · 正在校准" else ""}"
        }
        val source = result?.let {
            "${it.frame.width}×${it.frame.height} 采集 · ${it.packet.inputHeight}×${it.packet.inputWidth} 输入"
        }
        Text(
            model.aiMessage.ifEmpty { runtime ?: if (model.aiReady) "等待首帧检测" else "等待 AI 服务" },
            color = if (model.aiMessage.isEmpty()) secondary else amber, fontSize = 12.sp, lineHeight = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(
            source ?: "— 采集 · ${model.config.shape.label} 输入",
            color = secondary, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        if (model.cameraNotice.isNotEmpty()) Text(model.cameraNotice, color = amber, fontSize = 12.sp)
    }
}

@Composable
private fun Metric(title: String, value: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, color = secondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = ink, fontSize = 17.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SettingsPanel(current: DetectionConfig, aspects: List<CaptureAspect>, onApply: (DetectionConfig) -> Unit) {
    var draft by remember(current) { mutableStateOf(current) }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        Text("检测设置", color = ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Choices("模型输入（高 × 宽）", InputShape.supported, draft.shape, { it.label }) {
            draft = draft.copy(shape = it)
        }
        Choices("前摄分析输出比例", aspects, draft.capture.aspect, CaptureAspect::label) {
            draft = draft.copy(capture = draft.capture.copy(aspect = it))
        }
        Choices("前摄分析宽度偏好（像素）", listOf(640, 960, 1280), draft.capture.width, Int::toString) {
            draft = draft.copy(capture = draft.capture.copy(width = it))
        }
        Choices("推理后端", Backend.entries, draft.backend, Backend::label) { draft = draft.copy(backend = it) }
        Choices("推理线程", (0..4).toList(), draft.threads, { if (it == 0) "自动" else it.toString() }) {
            draft = draft.copy(threads = it)
        }
        Threshold("检测分数阈值", draft.score, "调低可保留低分人脸候选，也可能增加误检。") {
            draft = draft.copy(score = it)
        }
        Threshold("NMS 重叠阈值", draft.nms, "调低会更积极地去除重复框，也可能压掉相邻人脸。") {
            draft = draft.copy(nms = it)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = {
                val defaults = DetectionConfig(calibrationEpoch = draft.calibrationEpoch)
                val aspect = defaults.capture.aspect.takeIf { it in aspects } ?: aspects.firstOrNull() ?: draft.capture.aspect
                draft = defaults.copy(capture = defaults.capture.copy(aspect = aspect))
            }) {
                Text("恢复默认")
            }
            TextButton(onClick = { onApply(draft.copy(calibrationEpoch = draft.calibrationEpoch + 1)) }) {
                Text("应用并重新校准")
            }
            Button(onClick = { onApply(draft) }, colors = ButtonDefaults.buttonColors()) { Text("应用") }
        }
    }
}

@Composable
private fun <T> Choices(title: String, values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column {
        Text(title, color = secondary, fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            values.forEach {
                FilterChip(selected = selected == it, onClick = { onSelect(it) }, label = { Text(label(it)) })
            }
        }
    }
}

@Composable
private fun Threshold(title: String, value: Float, hint: String, onChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = secondary, fontSize = 13.sp)
            Text(String.format(Locale.ROOT, "%.2f", value), color = mint, fontSize = 13.sp)
        }
        Slider(value = value, onValueChange = { onChange((it * 100).roundToInt() / 100f) },
            valueRange = 0.05f..0.95f)
        Text(hint, color = secondary, fontSize = 12.sp)
    }
}

@Composable
private fun DiagnosticsPanel(model: DetectionScreenModel) {
    val metrics = model.snapshot
    val current = model.result
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("运行诊断", color = ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text("最近 12 秒", color = secondary, fontSize = 12.sp)
        Data("分析入口至回调 P50 / P95", "${formatTime(metrics.ageP50)} / ${formatTime(metrics.ageP95)}")
        Data("SCRFD 推理 P50 / P95", "${formatTime(metrics.runP50)} / ${formatTime(metrics.runP95)}")
        Data("分析入口至 Canvas P95", formatTime(metrics.drawP95))
        Data("传感器至 Canvas P95", formatTime(metrics.sensorDrawP95))
        Data("有效结果更新率 / 最长间隔", "${formatFps(metrics.resultFps)} / ${formatTime(metrics.resultGap)}")
        Data("相机捕获率 / 最长间隔", "${formatFps(metrics.captureFps)} / ${formatTime(metrics.captureGap)}")
        Data("相机捕获间隔 P95 / 曝光时间", "${formatTime(metrics.captureP95)} / ${formatTime(metrics.exposure)}")
        Data("服务断开至首个有效结果", formatTime(metrics.recoveryMs))
        HorizontalDivider(color = border)
        Text("最近一帧", color = secondary, fontSize = 12.sp)
        if (current != null) FrameTimings(current)
        else Text("等待检测结果", color = secondary, fontSize = 13.sp)
        model.recognition.timings?.let { (crop, embedding) ->
            Data("最近识别：对齐 / 特征", "${formatTime(milliseconds(crop))} / ${formatTime(milliseconds(embedding))}")
        }
        model.recognition.confirmation?.let { (p50, p95) ->
            Data("识别首次确认 P50 / P95", "${formatTime(milliseconds(p50))} / ${formatTime(milliseconds(p95))}")
        }
        HorizontalDivider(color = border)
        Text("本次运行累计", color = secondary, fontSize = 12.sp)
        Data("进入分析器 / 丢帧率", "${metrics.analyzed} / ${metrics.analyzerDropPercent?.let { "${decimal(it)}%" } ?: "—"}")
        Data("繁忙 / 离线丢帧", "${metrics.busy} / ${metrics.offline}")
        Data("复制 / 传输失败", "${metrics.copyError} / ${metrics.transportError}")
        Data("热降频丢帧 / 超龄未绘制", "${metrics.thermal} / ${metrics.expired}")
        Data("推理失败 / 超时", "${metrics.errors} / ${metrics.timeouts}")
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun FrameTimings(result: ScreenResult) {
    val frame = result.frame
    val packet = result.packet
    Data("分析帧 / 旋转", "${frame.frameId} / ${frame.rotation}°")
    Data("实际取景裁切", "${frame.cropRight - frame.cropLeft}×${frame.cropBottom - frame.cropTop}")
    Data("复制 I420", timeBetween(frame.analyzerEntryNs, frame.copyFinishedNs))
    Data("跨进程交接", timeBetween(frame.copyFinishedNs, packet.serviceReceivedNs))
    Data("服务等待和准备", timeBetween(packet.serviceReceivedNs, packet.preprocessStartNs))
    Data("预处理 / 推理 / 解码", listOf(packet.preprocessNs, packet.runNs, packet.decodeNs)
        .joinToString(" / ") { formatTime(milliseconds(it)) })
    Data("结果至回调", timeBetween(packet.resultNs, result.callbackNs))
    Data("设备热状态", when (packet.thermalStatus) {
        0 -> "正常"
        1 -> "轻微"
        2 -> "中度"
        3 -> "严重"
        4 -> "临界"
        5 -> "紧急"
        6 -> "即将关机"
        else -> "—"
    })
}

@Composable
private fun Data(title: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = secondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, color = ink, fontSize = 13.sp)
    }
}

private fun timeBetween(first: Long, second: Long) = formatTime(milliseconds(second - first))
private fun formatTime(value: Double?) = value?.let { "${decimal(it)} ms" } ?: "—"
private fun formatFps(value: Double?) = value?.let { "${decimal(it)} FPS" } ?: "—"
private fun decimal(value: Double) = String.format(Locale.ROOT, "%.1f", value)
