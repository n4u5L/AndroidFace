package com.androidface.detection

import android.content.Context
import android.os.Trace

data class InputShape(val height: Int, val width: Int) {
    val label get() = "${height}×${width}"

    companion object {
        val supported = listOf(
            InputShape(640, 640), InputShape(640, 480), InputShape(480, 640),
            InputShape(480, 384), InputShape(768, 576)
        )
    }
}

enum class Backend(val label: String) {
    AUTO("自动"), CPU("CPU"), XNNPACK("XNNPACK")
}

enum class CaptureAspect(val width: Int, val height: Int) {
    FOUR_THREE(4, 3), SIXTEEN_NINE(16, 9);

    val label get() = "$width:$height"
}

data class CaptureOutput(val aspect: CaptureAspect = CaptureAspect.FOUR_THREE, val width: Int = 960)

data class DetectionConfig(
    val shape: InputShape = InputShape.supported.first(),
    val capture: CaptureOutput = CaptureOutput(),
    val threads: Int = 0,
    val backend: Backend = Backend.AUTO,
    val score: Float = 0.50f,
    val nms: Float = 0.40f,
    val calibrationEpoch: Int = 0
)

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("detection_settings", Context.MODE_PRIVATE)

    fun read(): DetectionConfig {
        val shape = InputShape(prefs.getInt("height", 640), prefs.getInt("width", 640))
        return DetectionConfig(
            shape = shape.takeIf { it in InputShape.supported } ?: InputShape.supported.first(),
            capture = CaptureOutput(
                aspect = CaptureAspect.entries.firstOrNull { it.name == prefs.getString("capture_aspect", null) }
                    ?: CaptureAspect.FOUR_THREE,
                width = prefs.getInt("capture", 960).takeIf { it in listOf(640, 960, 1280) } ?: 960
            ),
            threads = prefs.getInt("threads", 0).coerceIn(0, 4),
            backend = Backend.entries.getOrElse(prefs.getInt("backend", 0)) { Backend.AUTO },
            score = prefs.getFloat("score", 0.50f).coerceIn(0.05f, 0.95f),
            nms = prefs.getFloat("nms", 0.40f).coerceIn(0.05f, 0.95f),
            calibrationEpoch = prefs.getInt("epoch", 0)
        )
    }

    fun write(config: DetectionConfig) {
        prefs.edit()
            .putInt("height", config.shape.height).putInt("width", config.shape.width)
            .putInt("capture", config.capture.width).putString("capture_aspect", config.capture.aspect.name)
            .putInt("threads", config.threads)
            .putInt("backend", config.backend.ordinal).putFloat("score", config.score)
            .putFloat("nms", config.nms).putInt("epoch", config.calibrationEpoch).apply()
    }
}

internal inline fun <T> traced(section: String, action: () -> T): T {
    Trace.beginSection(section)
    try {
        return action()
    } finally {
        Trace.endSection()
    }
}
