package com.example.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Default offline engine powered by sherpa-onnx KeywordSpotter.
 * Reads the 3.3M int8 GigaSpeech Zipformer KWS model directly from APK assets via AssetManager
 * (with noCompress for .onnx/.ort) — zero disk writes and zero copies to filesDir.
 *
 * All native AudioRecord and KeywordSpotter lifetimes are serialized with a shared Mutex so
 * prefix toggles or rapid engine switches can never overlap native decode/release calls.
 */
class SherpaKwsEngine(
  private val context: Context,
  private val listener: VoiceEngineListener,
) : OfflineVoiceEngine {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var workerJob: Job? = null
  private val sessionCounter = AtomicLong(0L)
  @Volatile private var stopped = false
  @Volatile private var currentPrefixMode = false

  override fun start(useEchoPrefix: Boolean) {
    stopped = false
    currentPrefixMode = useEchoPrefix
    val sessionId = sessionCounter.incrementAndGet()

    if (!hasBundledModel(useEchoPrefix)) {
      listener.onError(EngineError.SherpaModelMissing)
      return
    }

    val previous = workerJob
    workerJob = scope.launch {
      previous?.cancelAndJoin()
      if (stopped || sessionId != sessionCounter.get()) return@launch
      nativeLifecycleMutex.withLock {
        if (stopped || sessionId != sessionCounter.get()) return@withLock
        runCaptureLoop(useEchoPrefix, sessionId)
      }
    }
  }

  override fun updatePrefixMode(useEchoPrefix: Boolean) {
    if (currentPrefixMode == useEchoPrefix && workerJob?.isActive == true) return
    start(useEchoPrefix)
  }

  override fun stop() {
    stopped = true
    sessionCounter.incrementAndGet()
    workerJob?.cancel()
    workerJob = null
  }

  private fun hasBundledModel(useEchoPrefix: Boolean): Boolean {
    val entries = try {
      context.assets.list(MODEL_ASSET_DIR)?.toSet().orEmpty()
    } catch (_: IOException) {
      return false
    }
    val keywordsFile = if (useEchoPrefix) KEYWORDS_ECHO_FILE else KEYWORDS_SINGLE_FILE
    val required = listOf(ENCODER_FILE, DECODER_FILE, JOINER_FILE, TOKENS_FILE, keywordsFile)
    return required.all { it in entries }
  }

  @SuppressLint("MissingPermission")
  private suspend fun runCaptureLoop(useEchoPrefix: Boolean, sessionId: Long) {
    var spotter: KeywordSpotter? = null
    var stream: OnlineStream? = null
    var audioRecord: AudioRecord? = null

    try {
      val keywordsFile = if (useEchoPrefix) KEYWORDS_ECHO_FILE else KEYWORDS_SINGLE_FILE
      val config = KeywordSpotterConfig(
        featConfig = FeatureConfig(
          sampleRate = SAMPLE_RATE,
          featureDim = FEATURE_DIM,
        ),
        modelConfig = OnlineModelConfig(
          transducer = OnlineTransducerModelConfig(
            encoder = "$MODEL_ASSET_DIR/$ENCODER_FILE",
            decoder = "$MODEL_ASSET_DIR/$DECODER_FILE",
            joiner = "$MODEL_ASSET_DIR/$JOINER_FILE",
          ),
          tokens = "$MODEL_ASSET_DIR/$TOKENS_FILE",
          numThreads = 2,
          provider = "cpu",
          debug = false,
        ),
        keywordsFile = "$MODEL_ASSET_DIR/$keywordsFile",
        keywordsScore = KEYWORDS_SCORE,
        keywordsThreshold = KEYWORDS_THRESHOLD,
        maxActivePaths = 4,
      )

      // Reads directly out of APK assets via AAssetManager — zero disk writes.
      spotter = KeywordSpotter(assetManager = context.assets, config = config)
      stream = spotter.createStream()

      val minBufferBytes = AudioRecord.getMinBufferSize(
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
      if (minBufferBytes <= 0) {
        listener.onError(EngineError.AudioCaptureFailed("Unsupported audio format"))
        return
      }

      val bufferBytes = maxOf(minBufferBytes, CHUNK_SAMPLES * 2 * 4)
      audioRecord = AudioRecord(
        MediaRecorder.AudioSource.MIC,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufferBytes,
      )
      if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
        listener.onError(EngineError.AudioCaptureFailed("Microphone failed to initialize"))
        return
      }

      audioRecord.startRecording()
      listener.onListening()

      val pcmBuffer = ShortArray(CHUNK_SAMPLES)
      val floatBuffer = FloatArray(CHUNK_SAMPLES)
      val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_CHUNKS)
      var inSpeechWindow = false
      var hangoverFrames = 0

      while (currentCoroutineContext().isActive && !stopped && sessionId == sessionCounter.get()) {
        val read = audioRecord.read(pcmBuffer, 0, pcmBuffer.size)
        if (read <= 0) continue

        var sumSquares = 0.0
        for (i in 0 until read) {
          val sample = pcmBuffer[i] / 32768.0f
          floatBuffer[i] = sample
          sumSquares += sample * sample
        }
        val rms = sqrt(sumSquares / read)
        val chunk = floatBuffer.copyOf(read)

        // RMS silence gating with a 256ms pre-roll buffer so quiet consonant onsets
        // are never clipped before RMS crosses the threshold.
        if (rms >= SILENCE_RMS_THRESHOLD) {
          if (!inSpeechWindow) {
            inSpeechWindow = true
            for (buffered in preRoll) {
              stream.acceptWaveform(buffered, sampleRate = SAMPLE_RATE)
            }
            preRoll.clear()
          }
          hangoverFrames = HANGOVER_CHUNKS
        } else if (hangoverFrames > 0) {
          hangoverFrames -= 1
          if (hangoverFrames == 0) {
            inSpeechWindow = false
          }
        } else {
          if (preRoll.size >= PRE_ROLL_CHUNKS) {
            preRoll.removeFirst()
          }
          preRoll.addLast(chunk)
          continue
        }

        stream.acceptWaveform(chunk, sampleRate = SAMPLE_RATE)
        while (spotter.isReady(stream)) {
          if (!currentCoroutineContext().isActive || stopped) break
          spotter.decode(stream)
        }

        val result = spotter.getResult(stream)
        val keyword = result.keyword
        if (!keyword.isNullOrBlank()) {
          spotter.reset(stream)
          listener.onKeyword(keyword)
        }
      }
    } catch (_: SecurityException) {
      listener.onError(EngineError.MicPermissionMissing)
    } catch (e: Throwable) {
      if (!stopped && sessionId == sessionCounter.get()) {
        listener.onError(EngineError.AudioCaptureFailed(e.message ?: "Sherpa KWS error"))
      }
    } finally {
      try {
        audioRecord?.stop()
      } catch (_: RuntimeException) {
      }
      try {
        audioRecord?.release()
      } catch (_: RuntimeException) {
      }
      try {
        stream?.release()
      } catch (_: Throwable) {
      }
      try {
        spotter?.release()
      } catch (_: Throwable) {
      }
    }
  }

  companion object {
    const val MODEL_ASSET_DIR = "kws-model"
    const val ENCODER_FILE = "encoder.int8.onnx"
    const val DECODER_FILE = "decoder.int8.onnx"
    const val JOINER_FILE = "joiner.int8.onnx"
    const val TOKENS_FILE = "tokens.txt"
    const val KEYWORDS_SINGLE_FILE = "keywords_single.txt"
    const val KEYWORDS_ECHO_FILE = "keywords_echo.txt"

    private val nativeLifecycleMutex = Mutex()

    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    private const val CHUNK_SAMPLES = 512
    private const val PRE_ROLL_CHUNKS = 8
    private const val KEYWORDS_SCORE = 2.0f
    private const val KEYWORDS_THRESHOLD = 0.15f
    private const val SILENCE_RMS_THRESHOLD = 0.0025
    private const val HANGOVER_CHUNKS = 24
  }
}
