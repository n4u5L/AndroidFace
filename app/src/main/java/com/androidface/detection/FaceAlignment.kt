package com.androidface.detection

import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import kotlin.math.sqrt

internal const val EDGE_SIZE = 112
internal const val EDGE_DIMENSIONS = 512

internal object FaceAlignment {
    private val target = floatArrayOf(
        30.29459953f, 51.69630051f, 65.53179932f, 51.50139999f, 48.02519989f, 71.73660278f,
        33.54930115f, 92.3655014f, 62.72990036f, 92.20410156f
    ).mapIndexed { index, coordinate -> (if (index % 2 == 0) coordinate + 8f else coordinate).toDouble() }

    internal data class Similarity(
        val xx: Double, val xy: Double, val tx: Double,
        val yx: Double, val yy: Double, val ty: Double, val rms: Double
    ) {
        fun inverse(): Similarity {
            val determinant = xx * yy - xy * yx
            return Similarity(yy / determinant, -xy / determinant, (xy * ty - yy * tx) / determinant,
                -yx / determinant, xx / determinant, (yx * tx - xx * ty) / determinant, rms)
        }
    }

    fun fit(points: FloatArray, offset: Int): Similarity? {
        val sourceMeanX = (0 until 5).sumOf { points[offset + it * 2].toDouble() } / 5
        val sourceMeanY = (0 until 5).sumOf { points[offset + it * 2 + 1].toDouble() } / 5
        val targetMeanX = (0 until 5).sumOf { target[it * 2] } / 5
        val targetMeanY = (0 until 5).sumOf { target[it * 2 + 1] } / 5
        var spread = 0.0
        var targetSpread = 0.0
        var areaXX = 0.0
        var areaXY = 0.0
        var areaYY = 0.0
        var directCos = 0.0
        var directSin = 0.0
        var reflectedCos = 0.0
        var reflectedSin = 0.0
        for (point in 0 until 5) {
            val sourceX = points[offset + point * 2] - sourceMeanX
            val sourceY = points[offset + point * 2 + 1] - sourceMeanY
            val targetX = target[point * 2] - targetMeanX
            val targetY = target[point * 2 + 1] - targetMeanY
            spread += sourceX * sourceX + sourceY * sourceY
            targetSpread += targetX * targetX + targetY * targetY
            areaXX += sourceX * sourceX
            areaXY += sourceX * sourceY
            areaYY += sourceY * sourceY
            directCos += sourceX * targetX + sourceY * targetY
            directSin += sourceX * targetY - sourceY * targetX
            reflectedCos += sourceX * targetX - sourceY * targetY
            reflectedSin += sourceX * targetY + sourceY * targetX
        }
        if (!spread.isFinite() || spread <= 1e-8 || areaXX * areaYY - areaXY * areaXY <= spread * spread * 1e-8) {
            return null
        }
        fun candidate(cosine: Double, sine: Double, reflected: Boolean): Similarity? {
            val energy = cosine * cosine + sine * sine
            if (energy <= 1e-12) return null
            val xx = cosine * targetSpread / energy
            val yx = sine * targetSpread / energy
            val xy = if (reflected) yx else -yx
            val yy = if (reflected) -xx else xx
            if (xx * xx + yx * yx <= 1e-12) return null
            val tx = targetMeanX - xx * sourceMeanX - xy * sourceMeanY
            val ty = targetMeanY - yx * sourceMeanX - yy * sourceMeanY
            val error = (0 until 5).sumOf {
                val sourceX = points[offset + it * 2]
                val sourceY = points[offset + it * 2 + 1]
                val dx = xx * sourceX + xy * sourceY + tx - target[it * 2]
                val dy = yx * sourceX + yy * sourceY + ty - target[it * 2 + 1]
                dx * dx + dy * dy
            }
            return Similarity(xx, xy, tx, yx, yy, ty, sqrt(error / 5))
        }
        val direct = candidate(directCos, directSin, false)
        val reflected = candidate(reflectedCos, reflectedSin, true)
        return if (direct == null || (reflected != null && reflected.rms < direct.rms)) reflected else direct
    }

    fun sample(
        source: ByteBuffer, frame: FrameHeader, points: FloatArray, offset: Int, maxRms: Double,
        cachedRgb: IntArray? = null
    ): FloatArray? {
        val fit = fit(points, offset)?.takeIf { it.rms <= maxRms } ?: return null
        val transform = fit.inverse()
        val converter = YuvToRgb(frame.dataSpace)
        val chromaWidth = (frame.width + 1) / 2
        val uStart = frame.width * frame.height
        val vStart = uStart + chromaWidth * ((frame.height + 1) / 2)
        val cropWidth = frame.cropRight - frame.cropLeft
        fun rgb(column: Int, row: Int): Int {
            if (column !in frame.cropLeft until frame.cropRight || row !in frame.cropTop until frame.cropBottom) return 0
            if (cachedRgb != null) return cachedRgb[(row - frame.cropTop) * cropWidth + column - frame.cropLeft]
            val chroma = (row / 2) * chromaWidth + column / 2
            return converter.rgb(source.get(row * frame.width + column).toInt() and 255,
                source.get(uStart + chroma).toInt() and 255, source.get(vStart + chroma).toInt() and 255)
        }
        val area = EDGE_SIZE * EDGE_SIZE
        val channels = FloatArray(3 * area)
        val deltaX = IntArray(EDGE_SIZE) { Math.rint(transform.xx * it * 1024).toInt() }
        val deltaY = IntArray(EDGE_SIZE) { Math.rint(transform.yx * it * 1024).toInt() }
        for (row in 0 until EDGE_SIZE) {
            val startX = Math.rint((transform.xy * row + transform.tx) * 1024).toInt() + 16
            val startY = Math.rint((transform.yy * row + transform.ty) * 1024).toInt() + 16
            for (column in 0 until EDGE_SIZE) {
                val fixedX = (startX + deltaX[column]) shr 5
                val fixedY = (startY + deltaY[column]) shr 5
                val sourceX = fixedX shr 5
                val sourceY = fixedY shr 5
                val fractionX = fixedX and 31
                val fractionY = fixedY and 31
                val topLeft = rgb(sourceX, sourceY)
                val topRight = rgb(sourceX + 1, sourceY)
                val bottomLeft = rgb(sourceX, sourceY + 1)
                val bottomRight = rgb(sourceX + 1, sourceY + 1)
                for (channel in 0 until 3) {
                    val shift = (2 - channel) * 8
                    val top = (topLeft shr shift and 255) * (32 - fractionX) + (topRight shr shift and 255) * fractionX
                    val bottom = (bottomLeft shr shift and 255) * (32 - fractionX) + (bottomRight shr shift and 255) * fractionX
                    val pixel = (top * (32 - fractionY) + bottom * fractionY + 512) shr 10
                    channels[channel * area + row * EDGE_SIZE + column] = (pixel / 255f - 0.5f) / 0.5f
                }
            }
        }
        return channels
    }
}
