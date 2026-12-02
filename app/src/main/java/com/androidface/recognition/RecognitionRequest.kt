package com.androidface.recognition

internal data class RecognitionRequest(val mode: Int, val epoch: Long) {
    companion object {
        const val OFF = 0
        const val IDENTIFY = 1
        const val ENROLL = 2
    }
}

internal object RecognitionStatus {
    const val OK = 0
    const val UNAVAILABLE = 1
    const val THERMAL = 2
    const val ERROR = 3
}
