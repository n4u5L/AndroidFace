package com.androidface.recognition

import com.androidface.detection.FACE_FIELDS
import com.androidface.detection.FaceAppearance
import com.androidface.ipc.FrameHeader
import java.nio.ByteBuffer
import kotlin.math.abs

internal class FaceTracks {
    private data class Face(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width get() = right - left
        val height get() = bottom - top

        fun near(other: Face): Boolean =
            abs(left + right - other.left - other.right) < maxOf(width, other.width) * 1.35f &&
                abs(top + bottom - other.top - other.bottom) < maxOf(height, other.height) * 1.15f

        fun overlaps(other: Face): Boolean {
            val intersection = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0f) *
                (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0f)
            return intersection >= MIN_IOU * (width * height + other.width * other.height - intersection)
        }
    }

    private data class Slot(val face: Face, val id: Long, val appearance: FaceAppearance?, val anchor: FaceAppearance?)

    private var sequence = 0L
    private var lastFrame: FrameHeader? = null
    private var previous = emptyList<Slot>()

    fun clear() {
        previous = emptyList()
        lastFrame = null
    }

    fun update(frame: FrameHeader, faces: FloatArray, pixels: ByteBuffer): LongArray {
        val last = lastFrame
        if (last != null && (last.generation != frame.generation || last.cameraSessionId != frame.cameraSessionId ||
                last.rotation != frame.rotation || last.width != frame.width || last.height != frame.height ||
                last.cropLeft != frame.cropLeft || last.cropTop != frame.cropTop ||
                last.cropRight != frame.cropRight || last.cropBottom != frame.cropBottom ||
                frame.analyzerEntryNs - last.analyzerEntryNs !in 1..MAX_GAP_NS)) clear()
        if (faces.size / FACE_FIELDS > 32) {
            clear()
            return LongArray(0)
        }
        lastFrame = frame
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
            if (contested) {
                Slot(box, 0L, null, null)
            } else {
                val appearance = FaceAppearance.sample(frame, pixels, faces, index * FACE_FIELDS)
                val source = candidates.singleOrNull()?.let(previous::get)
                val continuing = source?.takeIf {
                    it.id != 0L && box.overlaps(it.face) && appearance != null && it.appearance != null &&
                        it.anchor != null && appearance.agreesWith(it.appearance, MIN_PREVIOUS_SIMILARITY) &&
                        appearance.agreesWith(it.anchor, MIN_ANCHOR_SIMILARITY)
                }
                Slot(box, continuing?.id ?: ++sequence, appearance, continuing?.anchor ?: appearance)
            }
        }
        return LongArray(previous.size) { previous[it].id }
    }

    private companion object {
        const val MAX_GAP_NS = 300_000_000L
        const val MIN_IOU = 0.55f
        // An anchor also catches drift across a chain of individually similar frames.
        const val MIN_PREVIOUS_SIMILARITY = 0.92f
        const val MIN_ANCHOR_SIMILARITY = 0.88f
    }
}
