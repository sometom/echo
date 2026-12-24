package com.example.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandParserTest {

  @Test
  fun `single word mode matches all six commands`() {
    var now = 1_000L
    val parser = CommandParser(clock = { now })

    VoiceCommand.entries.forEach { expected ->
      now += 1_000L
      val result = parser.parse("hey ${expected.spoken}", useEchoPrefix = false)
      assertEquals(ParseResult.Command(expected), result)
    }
  }

  @Test
  fun `single word mode rejects partial substrings`() {
    val parser = CommandParser(clock = { 1_000L })
    assertEquals(ParseResult.None, parser.parse("beginning paused surplus exiting", useEchoPrefix = false))
  }

  @Test
  fun `single word mode deduplicates within cooldown`() {
    var now = 1_000L
    val parser = CommandParser(commandCooldownMs = 550L, clock = { now })

    assertEquals(ParseResult.Command(VoiceCommand.MORE), parser.parse("plus", useEchoPrefix = false))
    now += 200L
    assertEquals(ParseResult.None, parser.parse("plus", useEchoPrefix = false))
    now += 400L
    assertEquals(ParseResult.Command(VoiceCommand.MORE), parser.parse("plus", useEchoPrefix = false))
  }

  @Test
  fun `echo prefix ignores bare commands`() {
    val parser = CommandParser(clock = { 1_000L })
    assertEquals(ParseResult.None, parser.parse("pause", useEchoPrefix = true))
    assertEquals(ParseResult.None, parser.parse("exit", useEchoPrefix = true))
  }

  @Test
  fun `echo prefix matches direct two word phrases`() {
    var now = 1_000L
    val parser = CommandParser(clock = { now })

    assertEquals(ParseResult.Command(VoiceCommand.STOP), parser.parse("echo pause", useEchoPrefix = true))
    now += 1_000L
    assertEquals(ParseResult.Command(VoiceCommand.KILL), parser.parse("please echo exit", useEchoPrefix = true))
    now += 1_000L
    assertEquals(ParseResult.Command(VoiceCommand.START), parser.parse("echo_begin", useEchoPrefix = true))
  }

  @Test
  fun `echo prefix accepts command inside 2_5s window and expires after`() {
    var now = 1_000L
    val parser = CommandParser(echoWindowMs = 2_500L, clock = { now })

    assertEquals(ParseResult.EchoHeard, parser.parse("echo", useEchoPrefix = true))
    now += 2_000L
    assertEquals(ParseResult.Command(VoiceCommand.MUTE), parser.parse("silence", useEchoPrefix = true))

    // Window closes after a command fires.
    now += 1_000L
    assertEquals(ParseResult.None, parser.parse("pause", useEchoPrefix = true))

    // Window also expires naturally after echoWindowMs.
    assertEquals(ParseResult.EchoHeard, parser.parse("echo", useEchoPrefix = true))
    now += 2_600L
    assertEquals(ParseResult.None, parser.parse("begin", useEchoPrefix = true))
  }
}
