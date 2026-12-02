package com.androidface.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androidface.DetectionScreenModel
import com.androidface.ScreenResult
import com.androidface.detection.FACE_FIELDS
import com.androidface.detection.traced
import java.util.Locale

@Composable
internal fun FaceOverlay(
    view: PreviewView?,
    result: ScreenResult?,
    model: DetectionScreenModel,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val line = with(density) { 2.dp.toPx() }
    val radius = with(density) { 3.dp.toPx() }
    val textSize = with(density) { 12.sp.toPx() }
    val painter = remember(line, radius, textSize) { FacePainter(line, radius, textSize) }
    Canvas(modifier) {
        val current = result ?: return@Canvas
        val now = elapsedRealtimeNanos()
        if (now - current.frame.analyzerEntryNs >= DetectionScreenModel.DISPLAY_MAX_AGE_NS) return@Canvas
        val sensorToView = view?.sensorToViewTransform ?: return@Canvas
        if (!painter.setMapping(current.frame.sensorToBuffer, sensorToView)) return@Canvas
        traced("AndroidFace draw overlay") {
            val labels = model.recognition.labelsFor(current.frame.frameId)
            drawIntoCanvas { painter.draw(it.nativeCanvas, current.packet.faces, labels, size.width, size.height) }
        }
        model.onDraw(current, elapsedRealtimeNanos())
    }
}

private class FacePainter(
    line: Float,
    private val radius: Float,
    private val textSize: Float
) {
    private val sensor = Matrix()
    private val bufferToSensor = Matrix()
    private val mapping = Matrix()
    private val box = RectF()
    private val points = FloatArray(10)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff70e8ba.toInt()
        strokeWidth = line
        style = Paint.Style.STROKE
    }
    private val point = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffffd58c.toInt() }
    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xee163c31.toInt() }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffebfff7.toInt()
        this.textSize = this@FacePainter.textSize
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun setMapping(sensorToSource: FloatArray, sensorToView: Matrix): Boolean {
        sensor.setValues(sensorToSource)
        if (!sensor.invert(bufferToSensor)) return false
        return mapping.setConcat(sensorToView, bufferToSensor)
    }

    fun draw(canvas: android.graphics.Canvas, records: FloatArray, identities: List<String?>, width: Float, height: Float) {
        val stack = canvas.save()
        try {
            canvas.clipRect(0f, 0f, width, height)
            for (offset in records.indices step FACE_FIELDS) {
                box.set(records[offset], records[offset + 1], records[offset + 2], records[offset + 3])
                mapping.mapRect(box)
                if (!box.intersect(0f, 0f, width, height)) continue
                canvas.drawRoundRect(box, radius, radius, edge)
                records.copyInto(points, 0, offset + 6, offset + FACE_FIELDS)
                mapping.mapPoints(points)
                val visible = records[offset + 5].toInt()
                for (index in 0..4) {
                    if (visible and (1 shl index) != 0) {
                        canvas.drawCircle(points[index * 2], points[index * 2 + 1], radius, point)
                    }
                }
                val score = String.format(Locale.ROOT, "%.2f", records[offset + 4])
                val identity = identities.getOrNull(offset / FACE_FIELDS)
                val value = if (identity == null) score else "$identity · $score"
                val padding = radius * 1.6f
                val available = (width - padding * 2).coerceAtLeast(0f)
                val count = label.breakText(value, true, available, null)
                val shown = value.take(count)
                val labelWidth = label.measureText(shown) + padding * 2
                val labelHeight = textSize + padding * 2
                val left = box.left.coerceAtMost((width - labelWidth).coerceAtLeast(0f))
                val top = (box.top - labelHeight - radius).coerceAtLeast(0f)
                canvas.drawRoundRect(left, top, left + labelWidth, top + labelHeight, radius, radius, background)
                canvas.drawText(shown, left + padding, top + padding - label.ascent(), label)
            }
        } finally {
            canvas.restoreToCount(stack)
        }
    }
}
