package com.example.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Strictly offline alternate engine powered by Android's createOnDeviceSpeechRecognizer() (API 31+).
 * Never falls back to cloud recognition. Runs on the main thread with adaptive exponential backoff.
 */
class OnDeviceSpeechEngine(
  private val context: Context,
  private val listener: VoiceEngineListener,
) : OfflineVoiceEngine {

  private val mainHandler = Handler(Looper.getMainLooper())
  private var recognizer: SpeechRecognizer? = null
  private var active = false
  private var errorStreak = 0

  private val restartRunnable = Runnable {
    if (active) {
      beginListeningSession()
    }
  }

  override fun start(useEchoPrefix: Boolean) {
    mainHandler.post {
      if (active) return@post
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
      ) {
        listener.onError(EngineError.OnDeviceUnavailable)
        return@post
      }

      active = true
      errorStreak = 0
      createRecognizerIfNeeded()
      beginListeningSession()
    }
  }

  override fun updatePrefixMode(useEchoPrefix: Boolean) {
    // Prefix gating is handled in CommandParser; no recognizer restart needed.
  }

  override fun stop() {
    mainHandler.post {
      active = false
      errorStreak = 0
      mainHandler.removeCallbacks(restartRunnable)
      destroyRecognizer()
    }
  }

  private fun createRecognizerIfNeeded() {
    if (recognizer != null) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val instance = try {
      SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    } catch (e: RuntimeException) {
      active = false
      listener.onError(EngineError.OnDeviceUnavailable)
      return
    }
    instance.setRecognitionListener(object : RecognitionListener {
      override fun onReadyForSpeech(params: Bundle?) {
        if (active) listener.onListening()
      }

      override fun onBeginningOfSpeech() = Unit

      override fun onRmsChanged(rmsdB: Float) = Unit

      override fun onBufferReceived(buffer: ByteArray?) = Unit

      override fun onEndOfSpeech() = Unit

      override fun onPartialResults(partialResults: Bundle?) {
        if (!active) return
        val top = partialResults
          ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
          ?.firstOrNull()
          .orEmpty()
        if (top.isNotBlank()) {
          listener.onTranscript(top, isFinal = false)
        }
      }

      override fun onResults(results: Bundle?) {
        if (!active) return
        errorStreak = 0
        val top = results
          ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
          ?.firstOrNull()
          .orEmpty()
        if (top.isNotBlank()) {
          listener.onTranscript(top, isFinal = true)
        }
        scheduleRestart(AFTER_RESULT_DELAY_MS)
      }

      override fun onError(error: Int) {
        if (!active) return
        when (error) {
          SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
            active = false
            destroyRecognizer()
            listener.onError(EngineError.MicPermissionMissing)
          }
          SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
          SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
            active = false
            destroyRecognizer()
            listener.onError(EngineError.LanguageUnavailable)
          }
          SpeechRecognizer.ERROR_NO_MATCH,
          SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
          SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
          SpeechRecognizer.ERROR_CLIENT -> {
            scheduleRestart(nextBackoffDelayMs())
          }
          else -> {
            scheduleRestart(nextBackoffDelayMs())
          }
        }
      }

      override fun onEvent(eventType: Int, params: Bundle?) = Unit
    })
    recognizer = instance
  }

  private fun beginListeningSession() {
    val instance = recognizer ?: run {
      createRecognizerIfNeeded()
      recognizer
    } ?: return

    val preferredLocale = Locale.getDefault().let { locale ->
      if (locale.language.equals("en", ignoreCase = true)) locale else Locale.US
    }

    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
      putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
      putExtra(RecognizerIntent.EXTRA_LANGUAGE, preferredLocale.toLanguageTag())
      putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
      putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
      putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
      putExtra(EXTRA_COMPLETE_SILENCE_MS, 550L)
      putExtra(EXTRA_POSSIBLY_COMPLETE_SILENCE_MS, 450L)
    }

    try {
      instance.cancel()
      instance.startListening(intent)
    } catch (e: SecurityException) {
      active = false
      destroyRecognizer()
      listener.onError(EngineError.MicPermissionMissing)
    } catch (e: RuntimeException) {
      scheduleRestart(nextBackoffDelayMs())
    }
  }

  private fun scheduleRestart(delayMs: Long) {
    if (!active) return
    mainHandler.removeCallbacks(restartRunnable)
    mainHandler.postDelayed(restartRunnable, delayMs)
  }

  private fun nextBackoffDelayMs(): Long {
    val index = errorStreak.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)
    errorStreak += 1
    return BACKOFF_STEPS_MS[index]
  }

  private fun destroyRecognizer() {
    recognizer?.let { instance ->
      try {
        instance.stopListening()
        instance.cancel()
        instance.destroy()
      } catch (_: RuntimeException) {
        // Ignore teardown races from vendor speech services.
      }
    }
    recognizer = null
  }

  companion object {
    private const val AFTER_RESULT_DELAY_MS = 120L
    private const val EXTRA_COMPLETE_SILENCE_MS =
      "android.speech.extras.SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MS"
    private const val EXTRA_POSSIBLY_COMPLETE_SILENCE_MS =
      "android.speech.extras.SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MS"
    private val BACKOFF_STEPS_MS = longArrayOf(400L, 1_000L, 2_200L)
  }
}
