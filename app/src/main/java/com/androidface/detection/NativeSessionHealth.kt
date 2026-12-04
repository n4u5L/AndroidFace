package com.androidface.detection

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi

internal class NativeSessionHealth(private val context: Context, runtime: String, previousEdgeFault: Boolean) {
    private val prefs = context.getSharedPreferences("native_runtime", Context.MODE_PRIVATE)
    private val prefix = "$runtime.exit-v2"
    private val activeKey = "$prefix.active"
    private val epochKey = "$prefix.epoch"
    private val pidKey = "$prefix.pid"
    private val startKey = "$prefix.start"
    private val watchdogKey = "$prefix.watchdog"
    private val rejectedPrefix = "$prefix.rejected."
    private var active = false

    init {
        val unfinished = prefs.getString(activeKey, null)
        if (unfinished != null) {
            val epoch = prefs.getInt(epochKey, 0)
            val pid = prefs.getInt(pidKey, 0)
            val started = prefs.getLong(startKey, 0L)
            val exit = if (Build.VERSION.SDK_INT >= 30 && pid > 0) {
                readPlatformExit(pid, started)
            } else {
                null
            }
            val watchdog = prefs.getBoolean(watchdogKey, false)
            val livenessRestart = LivenessRecovery(context).stopped(pid, started)
            val reject = watchdog || (!livenessRestart && !previousEdgeFault && exit?.nativeFault != false)
            val edit = prefs.edit().clearActive()
            if (reject) edit.putInt(rejectedPrefix + unfinished, epoch)
            edit.commit()
            val cause = when {
                watchdog -> "native-call watchdog"
                livenessRestart -> "MiniFASNetV2 watchdog"
                else -> exit?.description ?: "exit record unavailable"
            }
            Log.i(TAG, "Previous $unfinished session: $cause, profile suspended=$reject")
        }
    }

    fun permits(choice: RuntimeChoice, epoch: Int): Boolean =
        prefs.getInt(rejectedPrefix + profile(choice), Int.MIN_VALUE) != epoch

    fun openSession(choice: RuntimeChoice, epoch: Int) {
        if (choice == RuntimeChoice(Backend.CPU, 1)) return
        check(
            prefs.edit()
                .putString(activeKey, profile(choice))
                .putInt(epochKey, epoch)
                .putInt(pidKey, Process.myPid())
                .putLong(startKey, System.currentTimeMillis())
                .remove(watchdogKey)
                .commit()
        ) { "Could not save native runtime recovery state" }
        active = true
    }

    fun closeSession() {
        if (!active) return
        prefs.edit().clearActive().commit()
        active = false
    }

    fun recordWatchdog() {
        if (prefs.contains(activeKey)) prefs.edit().putBoolean(watchdogKey, true).commit()
    }

    @RequiresApi(30)
    private fun readPlatformExit(pid: Int, started: Long): ObservedExit? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val exit = runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, pid, 3)
        }.getOrNull()?.firstOrNull {
            it.processName == "${context.packageName}:ai" && it.timestamp >= started
        } ?: return null
        val nativeFault = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> true
            ApplicationExitInfo.REASON_SIGNALED -> exit.status.takeIf { it > 0 }?.let { it in nativeSignals }
            ApplicationExitInfo.REASON_UNKNOWN -> null
            else -> false
        }
        return ObservedExit(nativeFault, "Android reason=${exit.reason}, status=${exit.status}")
    }

    private fun SharedPreferences.Editor.clearActive() =
        remove(activeKey).remove(epochKey).remove(pidKey).remove(startKey).remove(watchdogKey)

    private fun profile(choice: RuntimeChoice): String =
        if (choice.backend == Backend.XNNPACK) "XNNPACK" else "CPU:${choice.threads}"

    private data class ObservedExit(val nativeFault: Boolean?, val description: String)

    private companion object {
        const val TAG = "AndroidFaceDetector"
        val nativeSignals = setOf(
            OsConstants.SIGABRT, OsConstants.SIGBUS, OsConstants.SIGFPE, OsConstants.SIGILL, OsConstants.SIGSEGV
        )
    }
}
