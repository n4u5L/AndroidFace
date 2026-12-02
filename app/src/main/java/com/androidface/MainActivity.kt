package com.androidface

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.androidface.ui.DetectionScreen

class MainActivity : ComponentActivity() {
    private lateinit var model: DetectionScreenModel
    private var cameraGranted by mutableStateOf(false)
    private var permissionSettings by mutableStateOf(false)
    private var hadRationaleAtRequest = false
    private val permissionPreferences by lazy { getSharedPreferences("camera_permission", MODE_PRIVATE) }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        val hadRationale = hadRationaleAtRequest
        hadRationaleAtRequest = false
        val granted = answers[Manifest.permission.CAMERA] ?: return@registerForActivityResult
        if (!granted && hadRationale && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            updatePermissionRoute(true)
        }
        refreshCameraPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        model = DetectionScreenModel(this, this)
        permissionSettings = permissionPreferences.getBoolean("settings_required", false)
        hadRationaleAtRequest = savedInstanceState?.getBoolean("had_rationale_at_request") ?: false
        cameraGranted = hasCameraPermission()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            DetectionScreen(model, cameraGranted, permissionSettings, ::requestCamera, ::openCameraSettings)
        }
    }

    override fun onResume() {
        super.onResume()
        model.setRecognitionForeground(true)
        refreshCameraPermission()
    }

    override fun onPause() {
        model.setRecognitionForeground(false)
        super.onPause()
    }

    override fun onStop() {
        model.stop()
        super.onStop()
    }

    override fun onDestroy() {
        model.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("had_rationale_at_request", hadRationaleAtRequest)
        super.onSaveInstanceState(outState)
    }

    private fun refreshCameraPermission() {
        cameraGranted = hasCameraPermission()
        if (cameraGranted || shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            updatePermissionRoute(false)
        }
        if (cameraGranted) model.start() else model.stop()
    }

    private fun updatePermissionRoute(required: Boolean) {
        if (permissionSettings == required) return
        permissionSettings = required
        permissionPreferences.edit().putBoolean("settings_required", required).apply()
    }

    private fun hasCameraPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    private fun requestCamera() {
        if (permissionSettings) {
            openCameraSettings()
        } else {
            hadRationaleAtRequest = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            permission.launch(arrayOf(Manifest.permission.CAMERA))
        }
    }

    private fun openCameraSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
