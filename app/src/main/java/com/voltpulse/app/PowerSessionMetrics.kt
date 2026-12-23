package com.voltpulse.app

import kotlin.math.abs

data class SessionMeasurement(
    val durationMs: Long,
    val sampleCount: Int,
    val levelChangePercent: Int?,
    val ratePercentPerHour: Double?,
    val rateMahPerHour: Double?,
    val averageTemperatureC: Double?,
    val maximumTemperatureC: Double?
)

data class ScreenDrainMeasurement(
    val screenOnPercentPerHour: Double?,
    val screenOffPercentPerHour: Double?,
    val screenOnSamples: Int,
    val screenOffSamples: Int
)

object PowerSessionMetrics {
    fun measure(session: ChargeSession, samples: List<HistoryPoint>): SessionMeasurement {
        val expectedStatus = if (session.type == "Charging") "Charging" else "Discharging"
        val expectedSource = if (session.type == "Charging") null else "Battery"
        val valid = samples.asSequence()
            .filter { it.status == expectedStatus && (expectedSource == null || it.source == expectedSource) }
            .sortedBy { it.time }
            .toList()
        val first = valid.firstOrNull()
        val last = valid.lastOrNull()
        val elapsedHours = if (first != null && last != null) (last.time - first.time) / 3_600_000.0 else 0.0
        val change = if (first != null && last != null) last.level - first.level else null
        val enoughWindow = elapsedHours >= 5.0 / 60.0 &&
            valid.zipWithNext().none { (a, b) -> b.time - a.time > 10L * 60_000L }
        val expectedChangeDirection = if (session.type == "Charging") change != null && change >= 1 else change != null && change <= -1
        val rate = if (enoughWindow && expectedChangeDirection && change != null) change / elapsedHours else null
        val counterDelta = if (first?.chargeCounterUah != null && last?.chargeCounterUah != null)
            last.chargeCounterUah.toLong() - first.chargeCounterUah.toLong() else null
        val expectedDirection = if (session.type == "Charging") counterDelta != null && counterDelta > 0 else counterDelta != null && counterDelta < 0
        val mahRate = if (enoughWindow && expectedDirection && counterDelta != null)
            abs(counterDelta) / 1000.0 / elapsedHours else null
        val temperatures = valid.mapNotNull { it.temperatureC }
        return SessionMeasurement(
            durationMs = (session.end ?: System.currentTimeMillis()) - session.start,
            sampleCount = valid.size,
            levelChangePercent = change,
            ratePercentPerHour = rate,
            rateMahPerHour = mahRate,
            averageTemperatureC = temperatures.takeIf { it.isNotEmpty() }?.average(),
            maximumTemperatureC = temperatures.maxOrNull()
        )
    }

    fun screenDrain(samples: List<HistoryPoint>): ScreenDrainMeasurement {
        fun rate(screenOn: Boolean): Pair<Double?, Int> {
            val points = samples.filter {
                it.status == "Discharging" && it.source == "Battery" && it.screenOn == screenOn
            }.sortedBy { it.time }
            if (points.size < 2) return null to points.size
            val first = points.first()
            val last = points.last()
            val hours = (last.time - first.time) / 3_600_000.0
            val drop = first.level - last.level
            if (hours < 10.0 / 60.0 || drop < 1 ||
                points.zipWithNext().any { (a, b) -> b.time - a.time > 10L * 60_000L }) return null to points.size
            return (drop / hours) to points.size
        }
        val on = rate(true)
        val off = rate(false)
        return ScreenDrainMeasurement(on.first, off.first, on.second, off.second)
    }
}
