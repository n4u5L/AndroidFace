package com.androidface.detection

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

internal data class RuntimeChoice(val backend: Backend, val threads: Int) {
    init {
        require(backend != Backend.AUTO && threads in 1..4)
    }
}

internal class ScrfdModel(
    private val environment: OrtEnvironment,
    model: ByteArray,
    val shape: InputShape,
    val choice: RuntimeChoice
) : AutoCloseable {
    private data class Head(val stride: Int, val scores: String, val boxes: String, val points: String)

    private val heads = listOf(Head(8, "443", "446", "449"), Head(16, "468", "471", "474"),
        Head(32, "493", "496", "499"))
    private val session = createSession(model)
    private val tensors = mutableListOf<OnnxTensor>()
    private val inputDimensions = longArrayOf(1, 3, shape.height.toLong(), shape.width.toLong())
    val pixels = buffer(3 * shape.height * shape.width)
    private val input: Map<String, OnnxTensor>
    private val output = linkedMapOf<String, OnnxTensor>()
    private val predictions = linkedMapOf<String, FloatBuffer>()

    init {
        try {
            val descriptor = session.inputInfo.getValue(INPUT_NAME).info as TensorInfo
            check(descriptor.type == OnnxJavaType.FLOAT && descriptor.shape.contentEquals(inputDimensions))
            input = mapOf(INPUT_NAME to tensor(pixels, inputDimensions))
            val metadata = session.outputInfo
            for (head in heads) {
                val rows = 2 * (shape.height / head.stride) * (shape.width / head.stride)
                for ((name, columns) in listOf(head.scores to 1, head.boxes to 4, head.points to 10)) {
                    val dimensions = longArrayOf(rows.toLong(), columns.toLong())
                    val info = metadata.getValue(name).info as TensorInfo
                    check(info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(dimensions)) {
                        "Unexpected output shape for ${name}: ${info.shape.contentToString()}"
                    }
                    val values = buffer(rows * columns)
                    predictions[name] = values
                    output[name] = tensor(values, dimensions)
                }
            }
            check(metadata.keys == output.keys)
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun createSession(model: ByteArray): OrtSession =
        OrtSession.SessionOptions().use { options ->
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            options.setInterOpNumThreads(1)
            options.setIntraOpNumThreads(if (choice.backend == Backend.CPU) choice.threads else 1)
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            options.addConfigEntry("session.inter_op.allow_spinning", "0")
            options.setSymbolicDimensionValue("height", shape.height.toLong())
            options.setSymbolicDimensionValue("width", shape.width.toLong())
            if (choice.backend == Backend.XNNPACK) {
                options.addXnnpack(mapOf("intra_op_num_threads" to choice.threads.toString()))
            }
            environment.createSession(model, options)
        }

    private fun tensor(values: FloatBuffer, dimensions: LongArray): OnnxTensor =
        OnnxTensor.createTensor(environment, values, dimensions).also(tensors::add)

    fun run() {
        session.run(input, output).use { /* Pinned outputs are owned by this session wrapper. */ }
    }

    fun agreesWith(reference: ScrfdModel): Boolean {
        for ((name, actual) in predictions) {
            val expected = reference.predictions.getValue(name)
            val tolerance = if (heads.any { it.scores == name }) 0.001f else 0.008f
            for (index in 0 until actual.capacity()) {
                val a = actual.get(index)
                val b = expected.get(index)
                if (!a.isFinite() || !b.isFinite() || abs(a - b) > tolerance + 0.001f * abs(b)) return false
            }
        }
        return true
    }

    fun decode(transform: ScrfdInput, threshold: Float, overlap: Float): FloatArray {
        val candidates = mutableListOf<ScrfdCandidate>()
        for ((headIndex, head) in heads.withIndex()) {
            val scores = predictions.getValue(head.scores)
            val boxes = predictions.getValue(head.boxes)
            val columns = shape.width / head.stride
            val stride = head.stride.toFloat()
            for (anchor in 0 until scores.capacity()) {
                val score = scores.get(anchor)
                if (!score.isFinite() || score < threshold) continue
                val grid = anchor / 2
                val x = (grid % columns) * stride
                val y = (grid / columns) * stride
                val boxOffset = anchor * 4
                val left = x - boxes.get(boxOffset) * stride
                val top = y - boxes.get(boxOffset + 1) * stride
                val right = x + boxes.get(boxOffset + 2) * stride
                val bottom = y + boxes.get(boxOffset + 3) * stride
                if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite() ||
                    left >= right || top >= bottom || left >= transform.width ||
                    right <= 0f || top >= transform.height || bottom <= 0f
                ) continue
                candidates.add(ScrfdCandidate(score, left, top, right, bottom, headIndex, anchor))
            }
        }
        val kept = suppressScrfdCandidates(candidates, overlap)
        val records = FloatArray(kept.size * FACE_FIELDS)
        val box = RectF()
        val landmarks = FloatArray(10)
        kept.forEachIndexed { index, face ->
            val head = heads[face.headIndex]
            val stride = head.stride.toFloat()
            val columns = shape.width / head.stride
            val grid = face.anchor / 2
            val centerX = (grid % columns) * stride
            val centerY = (grid / columns) * stride
            val points = predictions.getValue(head.points)
            val pointOffset = face.anchor * landmarks.size
            var visible = 0
            for (point in 0..4) {
                val xIndex = point * 2
                val yIndex = xIndex + 1
                val x = centerX + points.get(pointOffset + xIndex) * stride
                val y = centerY + points.get(pointOffset + yIndex) * stride
                landmarks[xIndex] = x
                landmarks[yIndex] = y
                if (x >= 0f && x < transform.width && y >= 0f && y < transform.height) {
                    visible = visible or (1 shl point)
                }
            }
            transform.mapLandmarks(landmarks)
            box.set(face.left, face.top, face.right, face.bottom)
            transform.mapBox(box)
            val offset = index * FACE_FIELDS
            records[offset] = box.left
            records[offset + 1] = box.top
            records[offset + 2] = box.right
            records[offset + 3] = box.bottom
            records[offset + 4] = face.score
            records[offset + 5] = visible.toFloat()
            landmarks.copyInto(records, offset + 6)
        }
        return records
    }

    override fun close() {
        tensors.forEach(OnnxTensor::close)
        session.close()
    }

    private companion object {
        const val INPUT_NAME = "input.1"
        fun buffer(elements: Int): FloatBuffer =
            ByteBuffer.allocateDirect(elements * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}

internal const val FACE_FIELDS = 16
