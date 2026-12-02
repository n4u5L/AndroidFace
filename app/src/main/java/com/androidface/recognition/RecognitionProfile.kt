package com.androidface.recognition

import android.content.Context
import android.content.pm.ApplicationInfo
import java.security.MessageDigest
import java.util.Properties

internal class RecognitionProfile private constructor(val modelHash: String, properties: Properties) {
    val evaluation = properties.getProperty("status") == "evaluation"
    val deferred = when (properties.getProperty("schedule")) {
        "deferred" -> true
        "serial" -> false
        else -> error("Invalid recognition schedule")
    }
    val cachedRgb = when (properties.getProperty("sourcePixels")) {
        "cached" -> true
        "direct" -> false
        else -> error("Invalid recognition pixel source")
    }
    val multiTemplate = when (properties.getProperty("templates")) {
        "multiple" -> true
        "center" -> false
        else -> error("Invalid template mode")
    }
    val capacity = properties.number("capacity", 1, ROSTER_LIMIT)
    val faceLimit = properties.number("facesPerFrame", 1, 8)
    val minFaceHeight = properties.number("minFaceHeight", 16, 512)
    val maxRms = properties.real("maxAlignmentRms", 0.1, 20.0)
    val minLight = properties.real("minLight", 0.0, 1.0)
    val maxLight = properties.real("maxLight", minLight, 1.0)
    val minSharpness = properties.real("minSharpness", 0.0, 1.0)
    val matchThreshold = properties.real("matchThreshold", -1.0, 1.0)
    val matchMargin = properties.real("matchMargin", 0.0, 2.0)
    val duplicateThreshold = properties.real("duplicateThreshold", -1.0, 1.0)
    val enrollmentConsistency = properties.real("enrollmentConsistency", -1.0, 1.0)
    val enrollmentSamples = properties.number("enrollmentSamples", 3, TEMPLATE_LIMIT)
    val confirmationFrames = properties.number("confirmationFrames", 2, 8)
    val intervalNs = properties.number("intervalMs", 60, 300) * 1_000_000L
    val confirmationWindowNs = properties.number("confirmationWindowMs", 120, 1500) * 1_000_000L
    val labelAgeNs = properties.number("labelAgeMs", 120, 1000) * 1_000_000L
    val space = "edgeface-xxs:$modelHash:i420-crop-warp32-v1:l2-v1"

    init {
        require(intervalNs < labelAgeNs && intervalNs * (confirmationFrames - 1) < confirmationWindowNs)
    }

    companion object {
        const val ONNX_ASSET = "edgeface_xxs.onnx"
        const val ROSTER_LIMIT = 128
        const val TEMPLATE_LIMIT = 8
        const val CONSENT_VERSION = 1

        fun installed(context: Context): RecognitionProfile? = runCatching {
            val properties = Properties().apply {
                context.assets.open("edgeface.properties").use(::load)
            }
            val evaluationAllowed = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            require(properties.getProperty("status") == "calibrated" ||
                (properties.getProperty("status") == "evaluation" && evaluationAllowed))
            if (!evaluationAllowed) require(properties.getProperty("evaluationReport")?.isNotBlank() == true)
            val hash = context.assets.open("edgeface_xxs.sha256").bufferedReader().use { it.readText().trim() }
            require(hash.matches(Regex("[0-9a-f]{64}")))
            context.assets.open(ONNX_ASSET).close()
            RecognitionProfile(hash, properties)
        }.getOrNull()

        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

private fun Properties.number(key: String, low: Int, high: Int) =
    getProperty(key).toInt().also { require(it in low..high) }

private fun Properties.real(key: String, low: Double, high: Double) =
    getProperty(key).toDouble().also { require(it in low..high) }
