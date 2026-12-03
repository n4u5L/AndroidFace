package com.androidface.recognition

import com.androidface.detection.FACE_FIELDS
import kotlin.math.abs

internal class FaceTracks(
    private val maxGapNs: Long = 300_000_000L,
    private val minIoU: Float = 0.30f
) {
    data class Face(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width get() = right - left
        val height get() = bottom - top

        fun near(other: Face): Boolean =
            abs(left + right - other.left - other.right) < maxOf(width, other.width) * 1.35f &&
                abs(top + bottom - other.top - other.bottom) < maxOf(height, other.height) * 1.15f

        fun overlaps(other: Face, minIoU: Float = 0.30f): Boolean {
            val intersection = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0f) *
                (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0f)
            return intersection >= minIoU * (width * height + other.width * other.height - intersection)
        }
    }

    data class Slot(val face: Face, val track: Long?)

    private var sequence = 0L
    private var time = 0L
    private var previous = emptyList<Slot>()

    fun clear() {
        previous = emptyList()
        time = 0L
    }

    fun update(faces: FloatArray, now: Long): List<Slot> {
        if (now <= time || now - time > maxGapNs) clear()
        time = now
        if (faces.size / FACE_FIELDS > 32) {
            previous = emptyList()
            return previous
        }
        val boxes = faces.indices.step(FACE_FIELDS).map { offset ->
            Face(faces[offset], faces[offset + 1], faces[offset + 2], faces[offset + 3])
        }
        val links = boxes.map { box -> previous.indices.filter { box.near(previous[it].face) } }
        val usage = IntArray(previous.size)
        links.forEach { candidates -> candidates.forEach { usage[it]++ } }
        previous = boxes.mapIndexed { index, box ->
            val candidates = links[index]
            val contested = boxes.indices.any { it != index && box.near(boxes[it]) } ||
                candidates.size > 1 || candidates.any { usage[it] > 1 }
            val source = candidates.singleOrNull()?.let(previous::get)
            val identity = when {
                contested -> null
                source != null && box.overlaps(source.face, minIoU) && source.track != null -> source.track
                else -> ++sequence
            }
            Slot(box, identity)
        }
        return previous
    }
}
