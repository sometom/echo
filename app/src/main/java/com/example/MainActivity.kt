package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.example.service.VoiceControlService

/**
 * Headless launcher trampoline with zero companion UI.
 * Requests RECORD_AUDIO (and POST_NOTIFICATIONS on API 33+) on first run, immediately starts
 * VoiceControlService with sherpa-onnx as default, and removes itself from Recents.
 */
class MainActivity : ComponentActivity() {

  private val permissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { results ->
    val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
    if (micGranted) {
      startVoiceServiceAndExit()
    } else {
      Toast.makeText(this, R.string.toast_mic_required, Toast.LENGTH_LONG).show()
      finishAndRemoveTask()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val missing = buildList {
      if (!hasMicPermission()) {
        add(Manifest.permission.RECORD_AUDIO)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(
          this@MainActivity,
          Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED
      ) {
        add(Manifest.permission.POST_NOTIFICATIONS)
      }
    }

    if (missing.isEmpty()) {
      startVoiceServiceAndExit()
    } else {
      permissionLauncher.launch(missing.toTypedArray())
    }
  }

  private fun hasMicPermission(): Boolean {
    return ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
  }

  private fun startVoiceServiceAndExit() {
    val serviceIntent = Intent(this, VoiceControlService::class.java).apply {
      action = VoiceControlService.ACTION_START
    }
    try {
      ContextCompat.startForegroundService(this, serviceIntent)
    } catch (_: RuntimeException) {
      Toast.makeText(this, R.string.toast_service_failed, Toast.LENGTH_LONG).show()
    }
    finishAndRemoveTask()
  }
}
