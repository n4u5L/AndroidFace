package com.androidface.detection

import android.graphics.Matrix
import android.graphics.RectF
import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.roundToInt

internal class ScrfdInput(private val frame: FrameHeader) {
    private val cropWidth = frame.cropRight - frame.cropLeft
    private val cropHeight = frame.cropBottom - frame.cropTop
    private val sideways = frame.rotation == 90 || frame.rotation == 270
    private val uprightWidth = if (sideways) cropHeight else cropWidth
    private val uprightHeight = if (sideways) cropWidth else cropHeight
    private val fitHeight = uprightHeight * frame.inputWidth > uprightWidth * frame.inputHeight
    val width = if (fitHeight) (frame.inputHeight * uprightWidth / uprightHeight).coerceAtLeast(1)
        else frame.inputWidth
    val height = if (fitHeight) frame.inputHeight
        else (frame.inputWidth * uprightHeight / uprightWidth).coerceAtLeast(1)
    private val xScale = uprightWidth.toFloat() / width
    private val yScale = uprightHeight.toFloat() / height

    private val toBuffer = Matrix().apply {
        val left = frame.cropLeft.toFloat()
        val top = frame.cropTop.toFloat()
        val right = frame.cropRight - 1f
        val bottom = frame.cropBottom - 1f
        val rotation = when (frame.rotation) {
            0 -> floatArrayOf(1f, 0f, left, 0f, 1f, top)
            90 -> floatArrayOf(0f, 1f, left, -1f, 0f, bottom)
            180 -> floatArrayOf(-1f, 0f, right, 0f, -1f, bottom)
            270 -> floatArrayOf(0f, -1f, right, 1f, 0f, top)
            else -> error("Unsupported rotation")
        }
        setValues(
            floatArrayOf(
                rotation[0], rotation[1], rotation[2], rotation[3], rotation[4],
                rotation[5], 0f, 0f, 1f
            )
        )
        preConcat(Matrix().apply {
            setValues(
                floatArrayOf(
                    xScale, 0f, (xScale - 1) * 0.5f, 0f, yScale, (yScale - 1) * 0.5f,
                    0f, 0f, 1f
                )
            )
        })
    }
    private val columns = Axis(width, uprightWidth, xScale)
    private val rows = Axis(height, uprightHeight, yScale)

    fun matches(other: FrameHeader): Boolean =
        frame.width == other.width && frame.height == other.height &&
            frame.cropLeft == other.cropLeft && frame.cropTop == other.cropTop &&
            frame.cropRight == other.cropRight && frame.cropBottom == other.cropBottom &&
            frame.rotation == other.rotation && frame.dataSpace == other.dataSpace &&
            frame.inputWidth == other.inputWidth && frame.inputHeight == other.inputHeight

    fun mapBox(box: RectF) = toBuffer.mapRect(box)
    fun mapLandmarks(points: FloatArray) = toBuffer.mapPoints(points)

    fun write(yuv: ByteBuffer, target: FloatBuffer, work: InputWorkspace) {
        val rgb = work.rgb(cropWidth * cropHeight)
        unpackRgb(yuv, rgb)
        val count = frame.inputWidth * frame.inputHeight
        val channels = work.channels(count * 3)
        channels.fill(-127.5f / 128f)
        for (y in 0 until height) {
            val y0 = rows.low[y]
            val y1 = rows.high[y]
            val fy = rows.fraction[y]
            var index = y * frame.inputWidth
            for (x in 0 until width) {
                val x0 = columns.low[x]
                val x1 = columns.high[x]
                val fx = columns.fraction[x]
                val tl = rgb[rgbIndex(x0, y0)]
                val tr = rgb[rgbIndex(x1, y0)]
                val bl = rgb[rgbIndex(x0, y1)]
                val br = rgb[rgbIndex(x1, y1)]
                channels[index] = normalized(tl, tr, bl, br, 16, fx, fy)
                channels[count + index] = normalized(tl, tr, bl, br, 8, fx, fy)
                channels[2 * count + index] = normalized(tl, tr, bl, br, 0, fx, fy)
                index++
            }
        }
        target.clear()
        target.put(channels, 0, count * 3)
        target.flip()
    }

    private fun unpackRgb(source: ByteBuffer, target: IntArray) {
        val ySize = frame.width * frame.height
        val chromaWidth = (frame.width + 1) / 2
        val vStart = ySize + chromaWidth * ((frame.height + 1) / 2)
        val converter = YuvToRgb(frame.dataSpace)
        var out = 0
        for (row in frame.cropTop until frame.cropBottom) {
            val lumaStart = row * frame.width
            val chromaStart = row / 2 * chromaWidth
            var lastChroma = -1
            var u = 0
            var v = 0
            for (column in frame.cropLeft until frame.cropRight) {
                val chroma = chromaStart + column / 2
                if (chroma != lastChroma) {
                    u = source.get(ySize + chroma).toInt() and 255
                    v = source.get(vStart + chroma).toInt() and 255
                    lastChroma = chroma
                }
                val y = source.get(lumaStart + column).toInt() and 255
                target[out++] = converter.rgb(y, u, v)
            }
        }
    }

    private fun rgbIndex(x: Int, y: Int): Int = when (frame.rotation) {
        0 -> y * cropWidth + x
        90 -> (cropHeight - 1 - x) * cropWidth + y
        180 -> (cropHeight - 1 - y) * cropWidth + cropWidth - 1 - x
        else -> x * cropWidth + cropWidth - 1 - y
    }

    private fun normalized(
        tl: Int, tr: Int, bl: Int, br: Int, shift: Int, fx: Float, fy: Float
    ): Float {
        val leftTop = tl shr shift and 255
        val leftBottom = bl shr shift and 255
        val top = leftTop + ((tr shr shift and 255) - leftTop) * fx
        val bottom = leftBottom + ((br shr shift and 255) - leftBottom) * fx
        return ((top + (bottom - top) * fy).roundToInt() - 127.5f) / 128f
    }

    private class Axis(destination: Int, source: Int, scale: Float) {
        val low = IntArray(destination)
        val high = IntArray(destination)
        val fraction = FloatArray(destination)

        init {
            for (index in 0 until destination) {
                val coordinate = ((index + 0.5f) * scale - 0.5f).coerceIn(0f, source - 1f)
                low[index] = coordinate.toInt()
                high[index] = (low[index] + 1).coerceAtMost(source - 1)
                fraction[index] = coordinate - low[index]
            }
        }
    }
}

internal class InputWorkspace {
    private var rgb = IntArray(0)
    private var channels = FloatArray(0)

    fun rgb(size: Int): IntArray {
        if (rgb.size < size) rgb = IntArray(size)
        return rgb
    }

    fun channels(size: Int): FloatArray {
        if (channels.size != size) channels = FloatArray(size)
        return channels
    }
}

internal class YuvToRgb(dataSpace: Int) {
    // Android dataspace packs the standard in bits 16–21 and the range in bits 27–29.
    private val standard = dataSpace shr 16 and 63
    private val limited = (dataSpace shr 27 and 7) == 2
    private val kr = when (standard) {
        1 -> 0.2126f
        6, 7 -> 0.2627f
        else -> 0.299f
    }
    private val kb = when (standard) {
        1 -> 0.0722f
        6, 7 -> 0.0593f
        else -> 0.114f
    }
    private val kg = 1 - kr - kb
    private val cScale = if (limited) 255f / 224f else 1f
    private val redV = (2 - 2 * kr) * cScale
    private val blueU = (2 - 2 * kb) * cScale
    private val greenU = kb * blueU / kg
    private val greenV = kr * redV / kg

    fun rgb(y: Int, u: Int, v: Int): Int {
        val light = if (limited) (y - 16) * (255f / 219f) else y.toFloat()
        val cb = u - 128
        val cr = v - 128
        val red = channel(light + redV * cr)
        val green = channel(light - greenU * cb - greenV * cr)
        val blue = channel(light + blueU * cb)
        return (red shl 16) or (green shl 8) or blue
    }

    private fun channel(value: Float) = (value + 0.5f).toInt().coerceIn(0, 255)
}
