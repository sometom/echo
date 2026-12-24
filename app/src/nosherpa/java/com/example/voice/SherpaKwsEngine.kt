package com.example.voice

import android.content.Context

/**
 * Fallback compiled only when app/libs/sherpa-onnx.aar is not present (e.g., before CI bundling).
 * Never fakes recognition — transparently reports that the Sherpa Release APK is needed.
 */
class SherpaKwsEngine(
  @Suppress("UNUSED_PARAMETER") private val context: Context,
  private val listener: VoiceEngineListener,
) : OfflineVoiceEngine {

  override fun start(useEchoPrefix: Boolean) {
    listener.onError(EngineError.SherpaModelMissing)
  }

  override fun updatePrefixMode(useEchoPrefix: Boolean) = Unit

  override fun stop() = Unit
}
