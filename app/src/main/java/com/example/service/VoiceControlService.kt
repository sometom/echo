package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.voice.CommandParser
import com.example.voice.EngineError
import com.example.voice.MediaControllerBridge
import com.example.voice.OfflineVoiceEngine
import com.example.voice.OnDeviceSpeechEngine
import com.example.voice.ParseResult
import com.example.voice.SherpaKwsEngine
import com.example.voice.VoiceCommand
import com.example.voice.VoiceEngineListener
import com.example.voice.VoiceEngineType

/**
 * Headless foreground service owning the microphone listener and persistent notification.
 * Strictly offline (no INTERNET) and zero disk writes (all state kept purely in RAM).
 */
class VoiceControlService : Service(), VoiceEngineListener {

  private val mainHandler = Handler(Looper.getMainLooper())
  private val commandParser = CommandParser()
  private lateinit var mediaBridge: MediaControllerBridge
  private lateinit var notificationManager: NotificationManager

  // In-memory only: resets cleanly to Sherpa + Prefix OFF on every fresh launch (zero disk writes).
  private var activeEngineType: VoiceEngineType = VoiceEngineType.SHERPA
  private var useEchoPrefix: Boolean = false
  private var activeEngine: OfflineVoiceEngine? = null
  private var statusLine: String = ""
  private var isForegroundStarted: Boolean = false
  private var isShuttingDown: Boolean = false

  private val echoTimeoutRunnable = Runnable {
    if (isShuttingDown) return@Runnable
    if (statusLine == getString(R.string.notification_status_echo_waiting)) {
      statusLine = defaultHintText()
      refreshNotification()
    }
  }

  override fun onCreate() {
    super.onCreate()
    mediaBridge = MediaControllerBridge(this)
    notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    statusLine = getString(R.string.notification_status_starting)
    ensureNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_KILL -> {
        shutdownCleanly()
        return START_NOT_STICKY
      }
      ACTION_TOGGLE_PREFIX -> {
        if (!hasMicPermission()) {
          handleMissingPermission()
          return START_NOT_STICKY
        }
        useEchoPrefix = !useEchoPrefix
        mainHandler.removeCallbacks(echoTimeoutRunnable)
        commandParser.reset()
        statusLine = defaultHintText()
        promoteForegroundIfNeeded()
        val engine = activeEngine
        if (engine != null) {
          engine.updatePrefixMode(useEchoPrefix)
        } else {
          startActiveEngine()
        }
        refreshNotification()
        return START_NOT_STICKY
      }
      ACTION_TOGGLE_ENGINE -> {
        if (!hasMicPermission()) {
          handleMissingPermission()
          return START_NOT_STICKY
        }
        activeEngineType = when (activeEngineType) {
          VoiceEngineType.SHERPA -> VoiceEngineType.ON_DEVICE
          VoiceEngineType.ON_DEVICE -> VoiceEngineType.SHERPA
        }
        mainHandler.removeCallbacks(echoTimeoutRunnable)
        commandParser.reset()
        statusLine = getString(R.string.notification_status_starting)
        promoteForegroundIfNeeded()
        stopActiveEngine()
        startActiveEngine()
        refreshNotification()
        return START_NOT_STICKY
      }
      else -> {
        if (!hasMicPermission()) {
          handleMissingPermission()
          return START_NOT_STICKY
        }
        promoteForegroundIfNeeded()
        if (activeEngine == null) {
          startActiveEngine()
        }
        refreshNotification()
        return START_NOT_STICKY
      }
    }
  }

  override fun onDestroy() {
    stopActiveEngine()
    mainHandler.removeCallbacksAndMessages(null)
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onListening() {
    mainHandler.post {
      if (isShuttingDown) return@post
      if (statusLine == getString(R.string.notification_status_starting)) {
        statusLine = defaultHintText()
        refreshNotification()
      }
    }
  }

  override fun onTranscript(text: String, isFinal: Boolean) {
    mainHandler.post {
      if (isShuttingDown) return@post
      handleParseResult(commandParser.parse(text, useEchoPrefix))
    }
  }

  override fun onKeyword(keyword: String) {
    mainHandler.post {
      if (isShuttingDown) return@post
      handleParseResult(commandParser.parse(keyword, useEchoPrefix))
    }
  }

  override fun onError(error: EngineError) {
    mainHandler.post {
      if (isShuttingDown) return@post
      statusLine = when (error) {
        EngineError.SherpaModelMissing -> getString(R.string.notification_status_sherpa_missing)
        EngineError.OnDeviceUnavailable -> getString(R.string.notification_status_on_device_unavailable)
        EngineError.LanguageUnavailable -> getString(R.string.notification_status_language_unavailable)
        EngineError.MicPermissionMissing -> getString(R.string.notification_status_mic_permission)
        is EngineError.AudioCaptureFailed -> error.detail
      }
      refreshNotification()
    }
  }

  private fun handleParseResult(result: ParseResult) {
    when (result) {
      ParseResult.None -> Unit
      ParseResult.EchoHeard -> {
        mainHandler.removeCallbacks(echoTimeoutRunnable)
        statusLine = getString(R.string.notification_status_echo_waiting)
        refreshNotification()
        mainHandler.postDelayed(echoTimeoutRunnable, CommandParser.DEFAULT_ECHO_WINDOW_MS)
      }
      is ParseResult.Command -> {
        mainHandler.removeCallbacks(echoTimeoutRunnable)
        executeCommand(result.command)
      }
    }
  }

  private fun executeCommand(command: VoiceCommand) {
    if (command == VoiceCommand.KILL) {
      shutdownCleanly()
      return
    }
    val volume = mediaBridge.execute(command)
    val spokenPhrase = if (useEchoPrefix) "echo ${command.spoken}" else command.spoken
    val outcomeLabel = when (command) {
      VoiceCommand.START -> "Play sent"
      VoiceCommand.STOP -> "Pause sent"
      VoiceCommand.MORE,
      VoiceCommand.LESS,
      VoiceCommand.MUTE -> if (volume.isMuted) "Muted" else "Vol ${volume.percent}%"
      VoiceCommand.KILL -> "Closing"
    }
    statusLine = "Last: \"$spokenPhrase\" · $outcomeLabel"
    refreshNotification()
  }

  private fun startActiveEngine() {
    val engine: OfflineVoiceEngine = when (activeEngineType) {
      VoiceEngineType.SHERPA -> SherpaKwsEngine(this, this)
      VoiceEngineType.ON_DEVICE -> OnDeviceSpeechEngine(this, this)
    }
    activeEngine = engine
    engine.start(useEchoPrefix)
  }

  private fun stopActiveEngine() {
    activeEngine?.stop()
    activeEngine = null
  }

  private fun promoteForegroundIfNeeded() {
    if (isForegroundStarted) return
    val notification = buildNotification()
    val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else {
      0
    }
    try {
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
      isForegroundStarted = true
    } catch (_: SecurityException) {
      shutdownCleanly()
    } catch (_: IllegalStateException) {
      shutdownCleanly()
    }
  }

  private fun handleMissingPermission() {
    statusLine = getString(R.string.notification_status_mic_permission)
    shutdownCleanly()
  }

  private fun shutdownCleanly() {
    if (isShuttingDown) return
    isShuttingDown = true
    mainHandler.removeCallbacks(echoTimeoutRunnable)
    stopActiveEngine()
    commandParser.reset()
    try {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    } catch (_: RuntimeException) {
    }
    isForegroundStarted = false
    notificationManager.cancel(NOTIFICATION_ID)
    stopSelf()
  }

  private fun refreshNotification() {
    if (isShuttingDown) return
    notificationManager.notify(NOTIFICATION_ID, buildNotification())
  }

  private fun buildNotification(): Notification {
    val baseTitle = when (activeEngineType) {
      VoiceEngineType.SHERPA -> getString(R.string.notification_title_sherpa)
      VoiceEngineType.ON_DEVICE -> getString(R.string.notification_title_on_device)
    }
    val title = if (useEchoPrefix) {
      baseTitle + getString(R.string.notification_title_echo_suffix)
    } else {
      baseTitle
    }

    val prefixActionLabel = if (useEchoPrefix) {
      getString(R.string.notification_action_prefix_on)
    } else {
      getString(R.string.notification_action_prefix_off)
    }

    val engineSwitchLabel = when (activeEngineType) {
      VoiceEngineType.SHERPA -> getString(R.string.notification_action_engine_on_device)
      VoiceEngineType.ON_DEVICE -> getString(R.string.notification_action_engine_sherpa)
    }

    // Exact 3 action buttons: 1) Kill (X), 2) Prefix ON/OFF, 3) Engine switch.
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_notification_mic)
      .setContentTitle(title)
      .setContentText(statusLine.ifBlank { defaultHintText() })
      .setStyle(NotificationCompat.BigTextStyle().bigText(statusLine.ifBlank { defaultHintText() }))
      .setOngoing(true)
      .setSilent(true)
      .setOnlyAlertOnce(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .addAction(0, getString(R.string.notification_action_kill), actionPendingIntent(ACTION_KILL, REQ_KILL))
      .addAction(0, prefixActionLabel, actionPendingIntent(ACTION_TOGGLE_PREFIX, REQ_PREFIX))
      .addAction(0, engineSwitchLabel, actionPendingIntent(ACTION_TOGGLE_ENGINE, REQ_ENGINE))
      .build()
  }

  private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
    val intent = Intent(this, VoiceControlService::class.java).apply {
      this.action = action
    }
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    return PendingIntent.getService(this, requestCode, intent, flags)
  }

  private fun defaultHintText(): String {
    return if (useEchoPrefix) {
      getString(R.string.notification_hints_echo)
    } else {
      getString(R.string.notification_hints_single)
    }
  }

  private fun hasMicPermission(): Boolean {
    return ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
  }

  private fun ensureNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        getString(R.string.notification_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.notification_channel_description)
        setShowBadge(false)
        setSound(null, null)
        enableVibration(false)
      }
      notificationManager.createNotificationChannel(channel)
    }
  }

  companion object {
    const val CHANNEL_ID = "echocontrol_voice_channel"
    const val NOTIFICATION_ID = 1001

    const val ACTION_START = "com.example.echocontrol.action.START"
    const val ACTION_KILL = "com.example.echocontrol.action.KILL"
    const val ACTION_TOGGLE_PREFIX = "com.example.echocontrol.action.TOGGLE_PREFIX"
    const val ACTION_TOGGLE_ENGINE = "com.example.echocontrol.action.TOGGLE_ENGINE"

    private const val REQ_KILL = 1
    private const val REQ_PREFIX = 2
    private const val REQ_ENGINE = 3
  }
}
