package com.example.voice

sealed interface ParseResult {
  data object None : ParseResult
  data object EchoHeard : ParseResult
  data class Command(val command: VoiceCommand) : ParseResult
}

/**
 * Pure whole-word command matcher supporting both 1-word commands and the optional "echo"
 * 2-word prefix (direct phrase "echo stop" or "echo" followed by a command within 2.5 seconds).
 * Includes per-command cooldown deduplication so partial + final transcripts never double-fire.
 */
class CommandParser(
  private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS,
  private val commandCooldownMs: Long = 550L,
  private val clock: () -> Long = { System.currentTimeMillis() },
) {
  private val commandWords = VoiceCommand.entries.associateBy { it.spoken }
  private val wordRegex = Regex("[a-z]+")

  private var echoExpiresAtMs: Long = 0L
  private var lastCommand: VoiceCommand? = null
  private var lastCommandAtMs: Long = 0L

  fun reset() {
    echoExpiresAtMs = 0L
    lastCommand = null
    lastCommandAtMs = 0L
  }

  fun parse(rawText: String, useEchoPrefix: Boolean): ParseResult {
    val tokens = wordRegex.findAll(rawText.lowercase()).map { it.value }.toList()
    if (tokens.isEmpty()) return ParseResult.None

    val now = clock()
    if (echoExpiresAtMs in 1..now) {
      echoExpiresAtMs = 0L
    }

    if (!useEchoPrefix) {
      val matched = tokens.asReversed().firstNotNullOfOrNull { commandWords[it] } ?: return ParseResult.None
      return acceptIfNotDuplicate(matched, now)
    }

    // 1. Check direct "echo <command>" pair anywhere in the utterance (newest first).
    for (i in tokens.lastIndex downTo 1) {
      if (tokens[i - 1] == PREFIX_WORD) {
        val cmd = commandWords[tokens[i]]
        if (cmd != null) {
          echoExpiresAtMs = 0L
          return acceptIfNotDuplicate(cmd, now)
        }
      }
    }

    // 2. If a prior "echo" opened the 2.5 s window, accept the newest command word now.
    if (now < echoExpiresAtMs) {
      val matched = tokens.asReversed().firstNotNullOfOrNull { commandWords[it] }
      if (matched != null) {
        echoExpiresAtMs = 0L
        return acceptIfNotDuplicate(matched, now)
      }
    }

    // 3. Open or refresh the prefix window if standalone "echo" was heard.
    if (tokens.last() == PREFIX_WORD || tokens.contains(PREFIX_WORD)) {
      echoExpiresAtMs = now + echoWindowMs
      return ParseResult.EchoHeard
    }

    return ParseResult.None
  }

  private fun acceptIfNotDuplicate(command: VoiceCommand, now: Long): ParseResult {
    if (command == lastCommand && (now - lastCommandAtMs) < commandCooldownMs) {
      return ParseResult.None
    }
    lastCommand = command
    lastCommandAtMs = now
    return ParseResult.Command(command)
  }

  companion object {
    const val PREFIX_WORD = "echo"
    const val DEFAULT_ECHO_WINDOW_MS = 2_500L
  }
}
