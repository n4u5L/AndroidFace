package com.androidface.detection

import android.content.Context
import android.os.Process

internal class LivenessRecovery(context: Context) {
    private val prefs = context.getSharedPreferences("liveness_recovery", Context.MODE_PRIVATE)

    fun recordWatchdogRestart(): Boolean = prefs.edit()
        .putInt(PID, Process.myPid())
        .putLong(STOPPED_AT, System.currentTimeMillis())
        .commit()

    fun stopped(pid: Int, started: Long): Boolean =
        pid > 0 && started > 0 && prefs.getInt(PID, 0) == pid && prefs.getLong(STOPPED_AT, 0) >= started

    fun retryDelayMs(): Long {
        val stoppedAt = prefs.getLong(STOPPED_AT, 0)
        val elapsed = System.currentTimeMillis() - stoppedAt
        return (RETRY_DELAY_MS - elapsed).coerceIn(0L, RETRY_DELAY_MS)
    }

    private companion object {
        const val PID = "watchdog_pid"
        const val STOPPED_AT = "watchdog_stopped_at"
        const val RETRY_DELAY_MS = 30_000L
    }
}
