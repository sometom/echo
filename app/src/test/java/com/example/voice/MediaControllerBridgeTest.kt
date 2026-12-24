package com.example.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaControllerBridgeTest {

  @Test
  fun `computeTargetVolume steps by nearest 15 percent`() {
    assertEquals(15, MediaControllerBridge.computeTargetVolume(0, 100, +0.15f))
    assertEquals(35, MediaControllerBridge.computeTargetVolume(50, 100, -0.15f))
    assertEquals(7, MediaControllerBridge.computeTargetVolume(5, 15, +0.15f))
    assertEquals(3, MediaControllerBridge.computeTargetVolume(5, 15, -0.15f))
    assertEquals(14, MediaControllerBridge.computeTargetVolume(10, 25, +0.15f))
    assertEquals(6, MediaControllerBridge.computeTargetVolume(10, 25, -0.15f))
  }

  @Test
  fun `computeTargetVolume clamps cleanly at zero and max`() {
    assertEquals(15, MediaControllerBridge.computeTargetVolume(14, 15, +0.15f))
    assertEquals(0, MediaControllerBridge.computeTargetVolume(1, 15, -0.15f))
  }
}
