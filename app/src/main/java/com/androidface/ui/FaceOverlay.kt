package com.androidface.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.camera.viewfinder.compose.CoordinateTransformer
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.setFrom
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androidface.DetectionScreenModel
import com.androidface.ScreenResult
import com.androidface.camera.PreviewGeometry
import com.androidface.detection.FACE_FIELDS
import com.androidface.detection.LIVENESS_MAX_AGE_NS
import com.androidface.detection.LivenessJudgment
import com.androidface.detection.traced
import java.util.Locale

@Composable
internal fun FaceOverlay(
    coordinates: CoordinateTransformer,
    geometry: PreviewGeometry?,
    result: ScreenResult?,
    model: DetectionScreenModel,
    badgeHeight: Int,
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
        if (geometry == null || geometry.session != current.frame.cameraSessionId ||
            current.frame.rotation != model.previewRotation) return@Canvas
        if (!painter.setMapping(coordinates, geometry, current.frame.width, current.frame.height)) return@Canvas
        traced("AndroidFace draw overlay") {
            val labels = model.recognition.labelsFor(current.frame.frameId)
            drawIntoCanvas {
                painter.draw(
                    it.nativeCanvas, current.packet.faces, labels, current.liveness, now, size.width, size.height,
                    badgeHeight.toFloat()
                )
            }
        }
        model.onDraw(current, elapsedRealtimeNanos())
    }
}

private class FacePainter(
    line: Float,
    private val radius: Float,
    private val textSize: Float
) {
    private val viewToPreview = Matrix()
    private val analysisToPreview = Matrix()
    private val analysisBounds = RectF()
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
    private val placement = RectF()
    private val usedLabels = mutableListOf<RectF>()
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffebfff7.toInt()
        this.textSize = this@FacePainter.textSize
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun setMapping(coordinates: CoordinateTransformer, geometry: PreviewGeometry, width: Int, height: Int): Boolean {
        viewToPreview.setFrom(coordinates.transformMatrix)
        if (!viewToPreview.invert(mapping)) return false
        analysisBounds.set(0f, 0f, width.toFloat(), height.toFloat())
        analysisToPreview.setRectToRect(analysisBounds, geometry.analysisInPreview, Matrix.ScaleToFit.FILL)
        return mapping.preConcat(analysisToPreview)
    }

    fun draw(
        canvas: android.graphics.Canvas, records: FloatArray, identities: List<String?>,
        judgments: List<LivenessJudgment?>, now: Long, width: Float, height: Float, topInset: Float
    ) {
        val stack = canvas.save()
        usedLabels.clear()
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
                val index = offset / FACE_FIELDS
                val detection = String.format(Locale.ROOT, "检测 %.2f", records[offset + 4])
                val identity = identities.getOrNull(index)
                val judgment = judgments.getOrNull(index)?.takeIf { now - it.sourceNs < LIVENESS_MAX_AGE_NS }
                val status = judgment?.let {
                    val category = if (it.attack) "攻击" else "活体"
                    val displayedRisk = (it.risk.toDouble() * 1000).toInt() / 1000.0
                    String.format(Locale.ROOT, "%s · 风险 %.3f", category, displayedRisk)
                }
                drawLabel(
                    canvas, if (identity == null) detection else "$detection · $identity", status, width, height, topInset
                )
            }
        } finally {
            canvas.restoreToCount(stack)
        }
    }

    private fun drawLabel(
        canvas: android.graphics.Canvas, detection: String, status: String?, width: Float, height: Float, topInset: Float
    ) {
        val padding = radius * 1.6f
        val available = (width - padding * 2).coerceAtLeast(1f)
        val shown = detection.take(label.breakText(detection, true, available, null))
        val statusWidth = status?.let { label.measureText(it) } ?: 0f
        val labelWidth = minOf(available, maxOf(label.measureText(shown), statusWidth)) + padding * 2
        val lineHeight = label.descent() - label.ascent()
        val labelHeight = lineHeight * if (status == null) 1 else 2
        val totalHeight = labelHeight + padding * 2
        val left = box.left.coerceAtMost((width - labelWidth).coerceAtLeast(0f))
        val maxTop = (height - totalHeight).coerceAtLeast(0f)
        val minTop = topInset.coerceAtMost(maxTop)
        val above = (box.top - totalHeight - radius).coerceIn(minTop, maxTop)
        val below = (box.bottom + radius).coerceIn(minTop, maxTop)
        placement.set(left, above, left + labelWidth, above + totalHeight)
        if (usedLabels.any { RectF.intersects(it, placement) }) placement.offsetTo(left, below)
        if (usedLabels.any { RectF.intersects(it, placement) }) {
            placement.offsetTo(left, box.top.coerceIn(minTop, maxTop))
        }
        usedLabels.add(RectF(placement))
        canvas.drawRoundRect(placement, radius, radius, background)
        val baseline = placement.top + padding - label.ascent()
        canvas.drawText(shown, left + padding, baseline, label)
        if (status != null) {
            val scale = label.textScaleX
            if (statusWidth > available) label.textScaleX = scale * available / statusWidth
            canvas.drawText(status, left + padding, baseline + lineHeight, label)
            label.textScaleX = scale
        }
    }
}
