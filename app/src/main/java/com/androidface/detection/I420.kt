package com.androidface.detection

import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

internal fun i420Size(width: Int, height: Int): Int {
    require(width in 1..8192 && height in 1..8192)
    return width * height + 2 * ((width + 1) / 2) * ((height + 1) / 2)
}

internal fun copyI420(image: ImageProxy, target: ByteBuffer, scratch: ByteArray) {
    val destination = target.duplicate().apply { clear() }
    require(image.planes.size == 3 && destination.remaining() >= i420Size(image.width, image.height))
    image.planes.forEachIndexed { index, plane ->
        val width = if (index == 0) image.width else (image.width + 1) / 2
        val height = if (index == 0) image.height else (image.height + 1) / 2
        copyPlane(plane, width, height, destination, scratch)
    }
}

private fun copyPlane(
    plane: ImageProxy.PlaneProxy,
    width: Int,
    height: Int,
    destination: ByteBuffer,
    scratch: ByteArray
) {
    val source = plane.buffer.duplicate()
    val base = source.position()
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val rowBytes = (width - 1) * pixelStride + 1
    require(pixelStride > 0 && rowStride >= rowBytes)
    require(base.toLong() + (height - 1L) * rowStride + rowBytes <= source.limit())
    if (pixelStride == 1 && rowStride == width) {
        source.limit(base + width * height)
        destination.put(source)
        return
    }
    for (row in 0 until height) {
        source.limit(source.capacity())
        val start = base + row * rowStride
        source.position(start)
        if (pixelStride == 1) {
            source.limit(start + width)
            destination.put(source)
        } else {
            source.get(scratch, 0, rowBytes)
            for (column in 0 until width) destination.put(scratch[column * pixelStride])
        }
    }
}
