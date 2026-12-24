package com.example.voice

enum class VoiceCommand(val spoken: String) {
  START("begin"),
  STOP("pause"),
  MORE("plus"),
  LESS("minus"),
  MUTE("silence"),
  KILL("exit"),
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
