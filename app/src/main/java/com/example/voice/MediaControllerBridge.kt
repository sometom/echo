package com.example.voice

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import kotlin.math.roundToInt

data class VolumeSnapshot(
  val percent: Int,
  val isMuted: Boolean,
)

/**
 * Dispatches voice commands to Android's active media session and STREAM_MUSIC volume.
 * Reads volume only when a command executes (zero polling).
 */
class MediaControllerBridge(context: Context) {
  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  fun execute(command: VoiceCommand): VolumeSnapshot {
    try {
      when (command) {
        VoiceCommand.START -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        VoiceCommand.STOP -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        VoiceCommand.MORE -> adjustVolumeByPercent(+VOLUME_STEP_FRACTION)
        VoiceCommand.LESS -> adjustVolumeByPercent(-VOLUME_STEP_FRACTION)
        VoiceCommand.MUTE -> audioManager.adjustStreamVolume(
          AudioManager.STREAM_MUSIC,
          AudioManager.ADJUST_TOGGLE_MUTE,
          AudioManager.FLAG_SHOW_UI,
        )
        VoiceCommand.KILL -> Unit
      }
    } catch (_: RuntimeException) {
      // Prevent OEM media-session or audio-focus exceptions from crashing the service.
    }
    return readVolumeSnapshot()
  }

  private fun adjustVolumeByPercent(signedFraction: Float) {
    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    if (signedFraction > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
      audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
    ) {
      audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
    }
    val target = computeTargetVolume(current, max, signedFraction)
    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
  }

  fun readVolumeSnapshot(): VolumeSnapshot {
    return try {
      val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
      val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
      val isMuted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        audioManager.isStreamMute(AudioManager.STREAM_MUSIC) || current == 0
      } else {
        current == 0
      }
      val percent = ((current.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
      VolumeSnapshot(percent = percent, isMuted = isMuted)
    } catch (_: RuntimeException) {
      VolumeSnapshot(percent = 0, isMuted = false)
    }
  }

  private fun dispatchMediaKey(keyCode: Int) {
    val downTime = SystemClock.uptimeMillis()
    val downEvent = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
    val upEvent = KeyEvent(downTime, downTime + 10L, KeyEvent.ACTION_UP, keyCode, 0)
    audioManager.dispatchMediaKeyEvent(downEvent)
    audioManager.dispatchMediaKeyEvent(upEvent)
  }

  companion object {
    const val VOLUME_STEP_FRACTION = 0.15f

    fun computeTargetVolume(current: Int, max: Int, signedFraction: Float): Int {
      val safeMax = max.coerceAtLeast(1)
      val step = (safeMax * kotlin.math.abs(signedFraction)).roundToInt().coerceAtLeast(1)
      val delta = if (signedFraction >= 0f) step else -step
      return (current + delta).coerceIn(0, safeMax)
    }
  }
}
