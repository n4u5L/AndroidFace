package com.androidface.detection

import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.sqrt

internal class FaceAppearance private constructor(private val values: FloatArray) {
    fun agreesWith(other: FaceAppearance, minimum: Float): Boolean {
        var similarity = 0f
        for (index in values.indices) similarity += values[index] * other.values[index]
        return similarity >= minimum
    }

    companion object {
        private const val SIDE = 10
        private const val STEP = 6.0
        private const val MIN_CONTRAST = 8.0

        fun sample(frame: FrameHeader, pixels: ByteBuffer, faces: FloatArray, offset: Int): FaceAppearance? {
            if (faces[offset + 5].toInt() != 31) return null
            val transform = FaceAlignment.fit(faces, offset + 6)?.takeIf { it.rms <= 9.0 }?.inverse() ?: return null
            val values = FloatArray(SIDE * SIDE)
            var sum = 0.0
            var squares = 0.0
            for (row in 0 until SIDE) {
                val y = 42.0 + row * STEP
                for (column in 0 until SIDE) {
                    val x = 29.0 + column * STEP
                    val sourceX = transform.xx * x + transform.xy * y + transform.tx
                    val sourceY = transform.yx * x + transform.yy * y + transform.ty
                    if (sourceX !in frame.cropLeft.toDouble() ..< (frame.cropRight - 1.0) ||
                        sourceY !in frame.cropTop.toDouble() ..< (frame.cropBottom - 1.0)) return null
                    val left = floor(sourceX).toInt()
                    val top = floor(sourceY).toInt()
                    val start = top * frame.width + left
                    val dx = sourceX - left
                    val dy = sourceY - top
                    val upper = luma(pixels, start) * (1 - dx) + luma(pixels, start + 1) * dx
                    val lower = luma(pixels, start + frame.width) * (1 - dx) +
                        luma(pixels, start + frame.width + 1) * dx
                    val value = upper * (1 - dy) + lower * dy
                    values[row * SIDE + column] = value.toFloat()
                    sum += value
                    squares += value * value
                }
            }
            val mean = sum / values.size
            val variance = squares / values.size - mean * mean
            if (variance < MIN_CONTRAST * MIN_CONTRAST) return null
            val norm = sqrt(variance * values.size)
            for (index in values.indices) values[index] = ((values[index] - mean) / norm).toFloat()
            return FaceAppearance(values)
        }

        private fun luma(pixels: ByteBuffer, index: Int): Int = pixels.get(index).toInt() and 255
    }
}
