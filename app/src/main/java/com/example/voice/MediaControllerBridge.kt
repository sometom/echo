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
    when (command) {
      VoiceCommand.START -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
      VoiceCommand.STOP -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
      VoiceCommand.MORE -> audioManager.adjustStreamVolume(
        AudioManager.STREAM_MUSIC,
        AudioManager.ADJUST_RAISE,
        AudioManager.FLAG_SHOW_UI,
      )
      VoiceCommand.LESS -> audioManager.adjustStreamVolume(
        AudioManager.STREAM_MUSIC,
        AudioManager.ADJUST_LOWER,
        AudioManager.FLAG_SHOW_UI,
      )
      VoiceCommand.MUTE -> audioManager.adjustStreamVolume(
        AudioManager.STREAM_MUSIC,
        AudioManager.ADJUST_MUTE,
        AudioManager.FLAG_SHOW_UI,
      )
      VoiceCommand.KILL -> Unit
    }
    return readVolumeSnapshot()
  }

  fun readVolumeSnapshot(): VolumeSnapshot {
    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    val isMuted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      audioManager.isStreamMute(AudioManager.STREAM_MUSIC) || current == 0
    } else {
      current == 0
    }
    val percent = ((current.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    return VolumeSnapshot(percent = percent, isMuted = isMuted)
  }

  private fun dispatchMediaKey(keyCode: Int) {
    val downTime = SystemClock.uptimeMillis()
    val downEvent = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
    val upEvent = KeyEvent(downTime, downTime + 10L, KeyEvent.ACTION_UP, keyCode, 0)
    audioManager.dispatchMediaKeyEvent(downEvent)
    audioManager.dispatchMediaKeyEvent(upEvent)
  }
}
