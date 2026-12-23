package com.voltpulse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryHealthDiagnosticsTest {
    private fun samples(): List<CapacitySample> =
        (70 downTo 30 step 5).mapIndexed { index, level ->
            CapacitySample(
                time = 1_000_000L + index * 10L * 60L * 1000L,
                level = level,
                chargeCounterUah = level * 40_000,
                status = "Discharging",
                source = "Battery"
            )
        }

    @Test fun estimatesCapacityFromConsistentDischargeSamples() {
        val result = BatteryHealthDiagnostics.estimateFullChargeCapacity(samples())
        assertEquals(4_000_000L, result?.fullChargeCapacityUah)
        assertEquals(40, result?.socSpanPercent)
        assertEquals(9, result?.sampleCount)
    }

    @Test fun rejectsInsufficientSocSpan() {
        val short = samples().map { it.copy(level = it.level.coerceAtMost(55)) }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(short))
    }

    @Test fun rejectsFewerThanEightDistinctSocSamples() {
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(samples().take(7)))
    }

    @Test fun rejectsMissingChargeCounter() {
        val invalid = samples().map { it.copy(chargeCounterUah = null) }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun rejectsChargingSamples() {
        val invalid = samples().map { it.copy(status = "Charging", source = "USB") }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun rejectsTooShortTestWindow() {
        val invalid = samples().map { it.copy(time = 1_000_000L + (it.time % 9) * 1000L) }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun rejectsSocRisingDuringDischarge() {
        val invalid = samples().mapIndexed { index, sample ->
            if (index == 4) sample.copy(level = sample.level + 8) else sample
        }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun rejectsNonMonotonicChargeCounter() {
        val invalid = samples().mapIndexed { index, sample ->
            if (index == 4) sample.copy(chargeCounterUah = 100_000) else sample
        }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun rejectsOutlierHeavyChargeCounterData() {
        val invalid = samples().mapIndexed { index, sample ->
            if (index == 4) sample.copy(chargeCounterUah = 7_000_000) else sample
        }
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(invalid))
    }

    @Test fun capacityEstimateUsesOnlySamplesInsideCompletedTestWindow() {
        val inside = samples().map { it.copy(time = it.time + 5_000_000L) }
        val outside = listOf(
            CapacitySample(1L, 10, 100_000, "Discharging", "Battery"),
            CapacitySample(20_000_000L, 95, 8_000_000, "Discharging", "Battery")
        )
        val result = BatteryHealthDiagnostics.estimateFullChargeCapacity(
            outside + inside,
            inside.first().time,
            inside.last().time
        )
        assertEquals(4_000_000L, result?.fullChargeCapacityUah)
        assertEquals(9, result?.sampleCount)
    }

    @Test fun rejectsInvalidCapacityTestWindow() {
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(samples(), 100L, 100L))
        assertNull(BatteryHealthDiagnostics.estimateFullChargeCapacity(samples(), 200L, 100L))
    }

    @Test fun healthPercentRequiresBothCapacities() {
        assertNull(BatteryHealthDiagnostics.healthPercent(null, 4_000_000L))
        assertNull(BatteryHealthDiagnostics.healthPercent(4_000_000L, null))
        assertEquals(90, BatteryHealthDiagnostics.healthPercent(4_000_000L, 3_600_000L))
    }

    @Test fun rejectsHealthRatioAboveDesignCapacity() {
        assertNull(BatteryHealthDiagnostics.healthPercent(4_000_000L, 4_100_000L))
        assertEquals(102, BatteryHealthDiagnostics.rawHealthRatioPercent(4_000_000L, 4_100_000L))
    }

    @Test fun normalizesMahAndUahKernelValuesAndRejectsImplausibleOnes() {
        assertEquals(5_000_000L, BatteryHealthDiagnostics.normalizeCapacityUah(5_000L))
        assertEquals(4_500_000L, BatteryHealthDiagnostics.normalizeCapacityUah(4_500_000L))
        assertNull(BatteryHealthDiagnostics.normalizeCapacityUah(0L))
        assertNull(BatteryHealthDiagnostics.normalizeCapacityUah(-500L))
        assertNull(BatteryHealthDiagnostics.normalizeCapacityUah(50_000L))
        assertNull(BatteryHealthDiagnostics.normalizeCapacityUah(100_000_000L))
    }

    @Test fun evaluateReportsClearReasonOnRejectionAndNullReasonOnSuccess() {
        val ok = BatteryHealthDiagnostics.evaluateFullChargeCapacity(samples())
        assertEquals(4_000_000L, ok.estimate?.fullChargeCapacityUah)
        assertNull(ok.reason)

        val tooFew = BatteryHealthDiagnostics.evaluateFullChargeCapacity(samples().take(3))
        assertNull(tooFew.estimate)
        assertEquals(true, tooFew.reason?.contains("at least 8"))

        val shortWindow = BatteryHealthDiagnostics.evaluateFullChargeCapacity(
            samples().mapIndexed { index, sample -> sample.copy(time = 1_000_000L + index * 60_000L) }
        )
        assertNull(shortWindow.estimate)
        assertEquals(true, shortWindow.reason?.contains("30 minutes"))
    }
}
