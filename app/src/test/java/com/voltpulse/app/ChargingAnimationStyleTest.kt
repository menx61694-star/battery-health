package com.voltpulse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ChargingAnimationStyleTest {
    @Test fun exposesAllEightAnimationStyles() {
        assertEquals(8, ChargingAnimationStyle.values().size)
    }

    @Test fun everyStyleHasDisplayText() {
        ChargingAnimationStyle.values().forEach {
            assertNotNull(it.title.takeIf(String::isNotBlank))
            assertNotNull(it.description.takeIf(String::isNotBlank))
        }
    }

    @Test fun unknownPreferenceFallsBackToFuturisticRing() {
        assertEquals(ChargingAnimationStyle.FUTURISTIC_RING, ChargingAnimationStyle.fromName("unknown"))
    }

    @Test fun deduplicatesConnectEventsWithinTwoSeconds() {
        assertEquals(true, ChargingAnimationDispatcher.shouldDispatchConnect(10_000L, 0L))
        assertEquals(false, ChargingAnimationDispatcher.shouldDispatchConnect(11_500L, 10_000L))
        assertEquals(true, ChargingAnimationDispatcher.shouldDispatchConnect(12_000L, 10_000L))
    }
}
