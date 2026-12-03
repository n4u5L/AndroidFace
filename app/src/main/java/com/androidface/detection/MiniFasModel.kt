package com.androidface.detection

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.exp

internal class MiniFasModel(context: Context) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val pixels = ByteBuffer.allocateDirect(3 * LIVENESS_PIXELS * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val shape = longArrayOf(1, 3, LIVENESS_SIZE.toLong(), LIVENESS_SIZE.toLong())
    private val options = OrtSession.SessionOptions()
    private val session: OrtSession

    init {
        try {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(digest == ONNX_SHA256) { "Unexpected MiniFASNetV2 SHA-256: $digest" }
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            session = environment.createSession(bytes, options).also { opened ->
                try {
                    check(opened.inputNames == setOf("bgr") && opened.outputNames == setOf("logits"))
                    verify(opened.inputInfo.getValue("bgr").info as TensorInfo, shape)
                    verify(opened.outputInfo.getValue("logits").info as TensorInfo, longArrayOf(1, 3))
                } catch (failure: Throwable) {
                    opened.close()
                    throw failure
                }
            }
            Log.i("AndroidFaceLiveness", "Loaded $ASSET SHA-256 $digest, ORT CPU ${environment.version}")
        } catch (failure: Throwable) {
            options.close()
            throw failure
        }
    }

    private fun verify(info: TensorInfo, expected: LongArray) {
        check(info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(expected)) {
            "Unexpected MiniFASNetV2 tensor contract"
        }
    }

    fun attackRisk(input: FloatArray): Float {
        pixels.clear()
        pixels.put(input).flip()
        try {
            OnnxTensor.createTensor(environment, pixels, shape).use { tensor ->
                session.run(mapOf("bgr" to tensor)).use { output ->
                    val logits = (output[0] as OnnxTensor).floatBuffer
                    return attackRisk(logits.get(), logits.get(), logits.get())
                }
            }
        } finally {
            pixels.clear()
            while (pixels.hasRemaining()) pixels.put(0f)
        }
    }

    override fun close() {
        try {
            session.close()
        } finally {
            options.close()
        }
    }

    private companion object {
        const val ASSET = "2.7_80x80_MiniFASNetV2.onnx"
        const val ONNX_SHA256 = "9596990d8420d1add590c63f79c3e01daf454864dad2b1e3059935c9ea4c7346"
    }
}

internal fun attackRisk(first: Float, live: Float, last: Float): Float {
    if (!first.isFinite() || !live.isFinite() || !last.isFinite()) return Float.NaN
    val peak = maxOf(first, live, last).toDouble()
    val expLive = exp(live - peak)
    val sum = exp(first - peak) + expLive + exp(last - peak)
    return (1.0 - expLive / sum).toFloat()
}
