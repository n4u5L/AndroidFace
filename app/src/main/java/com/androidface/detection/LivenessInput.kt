package com.androidface.detection

import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import kotlin.math.floor

internal const val LIVENESS_SIZE = 80
internal const val LIVENESS_PIXELS = LIVENESS_SIZE * LIVENESS_SIZE

internal class LivenessInput(
    private val frame: FrameHeader,
    private val source: ByteBuffer,
    private val cachedRgb: IntArray?
) {
    private val rotation = frame.rotation
    private val sideways = rotation == 90 || rotation == 270
    private val uprightWidth = if (sideways) frame.height else frame.width
    private val uprightHeight = if (sideways) frame.width else frame.height
    private val converter = YuvToRgb(frame.dataSpace)
    private val chromaWidth = (frame.width + 1) / 2
    private val uStart = frame.width * frame.height
    private val vStart = uStart + chromaWidth * ((frame.height + 1) / 2)
    private val cropWidth = frame.cropRight - frame.cropLeft

    fun write(faces: FloatArray, offset: Int, target: FloatArray): Boolean {
        if (uprightWidth < 2 || uprightHeight < 2) return false
        val left = faces[offset].toDouble()
        val top = faces[offset + 1].toDouble()
        val right = faces[offset + 2].toDouble()
        val bottom = faces[offset + 3].toDouble()
        if (!(right > left && bottom > top) || !(left + top + right + bottom).isFinite()) return false

        val centerX = (left + right) * 0.5
        val centerY = (top + bottom) * 0.5
        val width = if (sideways) bottom - top else right - left
        val height = if (sideways) right - left else bottom - top
        val uprightX = when (rotation) {
            0 -> centerX
            90 -> frame.height - 1 - centerY
            180 -> frame.width - 1 - centerX
            else -> centerY
        }
        val uprightY = when (rotation) {
            0 -> centerY
            90 -> centerX
            180 -> frame.height - 1 - centerY
            else -> frame.width - 1 - centerX
        }
        val scale = minOf(2.7, (uprightWidth - 1) / width, (uprightHeight - 1) / height)
        val columns = axis(uprightX, width * scale, uprightWidth, horizontal = true)
        val rows = axis(uprightY, height * scale, uprightHeight, horizontal = false)
        for (y in rows.indices) {
            val row = rows[y]
            for (x in columns.indices) {
                val column = columns[x]
                val tl = rgb(column.low, row.low)
                val tr = rgb(column.high, row.low)
                val bl = rgb(column.low, row.high)
                val br = rgb(column.high, row.high)
                val index = y * LIVENESS_SIZE + x
                for (channel in 0..2) {
                    val shift = channel * 8
                    val a = (tl shr shift) and 255
                    val b = (tr shr shift) and 255
                    val c = (bl shr shift) and 255
                    val d = (br shr shift) and 255
                    val upper = (a * column.firstWeight + b * column.secondWeight) shr 4
                    val lower = (c * column.firstWeight + d * column.secondWeight) shr 4
                    // OpenCV's uint8 INTER_LINEAR rounds after reducing each vertical product.
                    val pixel = ((upper * row.firstWeight shr 16) + (lower * row.secondWeight shr 16) + 2) shr 2
                    target[channel * LIVENESS_PIXELS + index] = pixel.toFloat()
                }
            }
        }
        return true
    }

    private data class Sample(val low: Int, val high: Int, val firstWeight: Int, val secondWeight: Int)

    private fun axis(center: Double, span: Double, source: Int, horizontal: Boolean): Array<Sample> {
        // The upstream crop shifts into the image and includes both integer endpoints.
        val endLimit = source - 1.0
        var start = center - span / 2
        var end = center + span / 2
        if (start < 0) {
            end -= start
            start = 0.0
        }
        if (end > endLimit) {
            start -= end - endLimit
            end = endLimit
        }
        val first = start.toInt().coerceIn(0, source - 1)
        val last = end.toInt().coerceIn(first, source - 1)
        val length = last - first + 1
        val scale = length.toDouble() / LIVENESS_SIZE
        return Array(LIVENESS_SIZE) { index ->
            val position = ((index + 0.5) * scale - 0.5).toFloat()
            val low = floor(position).toInt()
            val fraction = if (horizontal && (low < 0 || low >= length - 1)) 0f else position - low
            // OpenCV clamps horizontal coefficients, and replicates border rows vertically.
            val from = first + low.coerceIn(0, length - 1)
            val to = first + (low + 1).coerceIn(0, length - 1)
            Sample(
                from, to, Math.rint(((1f - fraction) * 2048).toDouble()).toInt(),
                Math.rint((fraction * 2048).toDouble()).toInt()
            )
        }
    }

    private fun rgb(x: Int, y: Int): Int {
        val column = when (rotation) {
            0 -> x
            90 -> y
            180 -> frame.width - 1 - x
            else -> frame.width - 1 - y
        }
        val row = when (rotation) {
            0 -> y
            90 -> frame.height - 1 - x
            180 -> frame.height - 1 - y
            else -> x
        }
        if (cachedRgb != null && column in frame.cropLeft until frame.cropRight &&
            row in frame.cropTop until frame.cropBottom
        ) {
            return cachedRgb[(row - frame.cropTop) * cropWidth + column - frame.cropLeft]
        }
        val chroma = row / 2 * chromaWidth + column / 2
        return converter.rgb(
            source.get(row * frame.width + column).toInt() and 255,
            source.get(uStart + chroma).toInt() and 255,
            source.get(vStart + chroma).toInt() and 255
        )
    }
}
