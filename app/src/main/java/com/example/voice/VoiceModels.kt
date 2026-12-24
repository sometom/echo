package com.example.voice

enum class VoiceCommand(val spoken: String) {
  START("start"),
  STOP("stop"),
  MORE("more"),
  LESS("less"),
  MUTE("mute"),
  KILL("kill"),
}

enum class VoiceEngineType {
  SHERPA,
  ON_DEVICE,
}

sealed interface EngineError {
  data object SherpaModelMissing : EngineError
  data object OnDeviceUnavailable : EngineError
  data object LanguageUnavailable : EngineError
  data object MicPermissionMissing : EngineError
  data class AudioCaptureFailed(val detail: String) : EngineError
}

interface VoiceEngineListener {
  fun onListening()
  fun onTranscript(text: String, isFinal: Boolean)
  fun onKeyword(keyword: String)
  fun onError(error: EngineError)
}

interface OfflineVoiceEngine {
  fun start(useEchoPrefix: Boolean)
  fun updatePrefixMode(useEchoPrefix: Boolean)
  fun stop()
}
