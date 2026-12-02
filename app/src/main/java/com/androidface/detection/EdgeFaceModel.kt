package com.androidface.detection

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import com.androidface.recognition.RecognitionProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class EdgeFaceModel(context: Context, profile: RecognitionProfile) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private val pixels = ByteBuffer.allocateDirect(3 * EDGE_SIZE * EDGE_SIZE * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val inputShape = longArrayOf(1, 3, EDGE_SIZE.toLong(), EDGE_SIZE.toLong())
    private val session = open(context, profile)

    private fun open(context: Context, profile: RecognitionProfile): OrtSession {
        val model = context.assets.open(RecognitionProfile.ONNX_ASSET).use { it.readBytes() }
        check(RecognitionProfile.digest(model) == profile.modelHash) { "Unexpected EdgeFace SHA-256" }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            options.setMemoryPatternOptimization(true)
            environment.createSession(model, options).also { opened ->
                try {
                    verify(opened.inputInfo.getValue("rgb").info as TensorInfo, inputShape)
                    verify(opened.outputInfo.getValue("embedding").info as TensorInfo, longArrayOf(1, EDGE_DIMENSIONS.toLong()))
                    check(opened.numInputs == 1L && opened.numOutputs == 1L)
                } catch (failure: Exception) {
                    opened.close()
                    throw failure
                }
            }
        }
    }

    private fun verify(info: TensorInfo, shape: LongArray) {
        check(info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(shape)) { "Unexpected EdgeFace tensor" }
    }

    fun embed(input: FloatArray): FloatArray {
        require(input.size == pixels.capacity())
        pixels.clear()
        pixels.put(input).flip()
        return OnnxTensor.createTensor(environment, pixels, inputShape).use { tensor ->
            session.run(mapOf("rgb" to tensor)).use { output ->
                val values = output[0] as OnnxTensor
                FloatArray(EDGE_DIMENSIONS).also { values.floatBuffer.get(it) }
            }
        }
    }

    override fun close() = session.close()
}
