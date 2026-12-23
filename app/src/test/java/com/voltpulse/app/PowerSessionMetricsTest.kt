package com.voltpulse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowerSessionMetricsTest {
    private fun points(type: String, startLevel: Int, counterStart: Int, screenOn: Boolean = true): List<HistoryPoint> {
        val charging = type == "Charging"
        return (0..6).map { index ->
            val direction = if (charging) index else -index
            HistoryPoint(
                time = 1_000_000L + index * 5L * 60_000L,
                level = startLevel + direction * 2,
                temperatureC = 30.0 + index * 0.2,
                voltageMv = 3900 + index,
                status = if (charging) "Charging" else "Discharging",
                source = if (charging) "AC adapter" else "Battery",
                chargeCounterUah = counterStart + if (charging) index * 33_333 else -index * 33_333,
                currentMa = if (charging) 700.0 else -400.0,
                screenOn = screenOn
            )
        }
    }

    @Test fun calculatesChargingRateAndCounterThroughput() {
        val session = ChargeSession(1_000_000L, 2_800_000L, 40, 52, "Charging")
        val result = PowerSessionMetrics.measure(session, points("Charging", 40, 2_000_000))
        assertEquals(24.0, result.ratePercentPerHour!!, 0.2)
        assertEquals(400.0, result.rateMahPerHour!!, 2.0)
        assertEquals(7, result.sampleCount)
    }

    @Test fun calculatesDischargingRateAndCounterThroughput() {
        val session = ChargeSession(1_000_000L, 2_800_000L, 80, 68, "Discharging")
        val result = PowerSessionMetrics.measure(session, points("Discharging", 80, 3_000_000))
        assertEquals(-24.0, result.ratePercentPerHour!!, 0.2)
        assertEquals(400.0, result.rateMahPerHour!!, 2.0)
    }

    @Test fun doesNotInventRateFromShortObservation() {
        val short = points("Discharging", 80, 3_000_000).mapIndexed { index, point ->
            point.copy(time = 1_000_000L + index * 30_000L)
        }
        val result = PowerSessionMetrics.measure(ChargeSession(1_000_000L, 1_180_000L, 80, 68, "Discharging"), short)
        assertNull(result.ratePercentPerHour)
        assertNull(result.rateMahPerHour)
    }

    @Test fun computesScreenOnAndScreenOffDrainSeparately() {
        val on = points("Discharging", 80, 3_000_000, true)
        val off = points("Discharging", 70, 2_500_000, false).map { it.copy(time = it.time + 2_000_000L) }
        val result = PowerSessionMetrics.screenDrain(on + off)
        assertEquals(24.0, result.screenOnPercentPerHour!!, 0.2)
        assertEquals(24.0, result.screenOffPercentPerHour!!, 0.2)
    }

    @Test fun rejectsOppositeSignLevelChangeDuringSession() {
        val risingDuringDischarge = (0..6).map { index ->
            HistoryPoint(
                time = 1_000_000L + index * 5L * 60_000L,
                level = 50 + index,
                temperatureC = 30.0,
                voltageMv = 3900,
                status = "Discharging",
                source = "Battery",
                chargeCounterUah = 2_000_000 - index * 10_000,
                currentMa = -300.0,
                screenOn = true
            )
        }
        val result = PowerSessionMetrics.measure(ChargeSession(1_000_000L, 2_800_000L, 50, 56, "Discharging"), risingDuringDischarge)
        assertNull(result.ratePercentPerHour)
    }
}
