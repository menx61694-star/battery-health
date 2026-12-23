package com.voltpulse.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File
import kotlin.math.sqrt

data class HardwareBatteryMetrics(
    val designCapacityUah: Long?,
    val fullChargeCapacityUah: Long?,
    val cycleCount: Int?,
    val readableNodes: List<String>
)

data class CapacitySample(
    val time: Long,
    val level: Int,
    val chargeCounterUah: Int?,
    val status: String?,
    val source: String?
)

data class CapacityEstimate(
    val fullChargeCapacityUah: Long,
    val socSpanPercent: Int,
    val sampleCount: Int
)

data class CapacityEvaluation(
    val estimate: CapacityEstimate?,
    val reason: String?,
    val validSampleCount: Int,
    val distinctSocCount: Int,
    val socSpanPercent: Int,
    val durationMs: Long,
    val rSquared: Double? = null,
    val relativeRmse: Double? = null
)

object BatteryHealthDiagnostics {
    private val names = listOf("charge_full_design", "charge_full", "cycle_count")

    fun normalizeCapacityUah(raw: Long): Long? = when {
        raw in MIN_CAPACITY_UAH.toLong()..MAX_CAPACITY_UAH.toLong() -> raw
        raw in MIN_CAPACITY_MAH..MAX_CAPACITY_MAH -> raw * 1_000L
        else -> null
    }

    fun readHardwareMetrics(context: Context? = null): HardwareBatteryMetrics {
        val found = mutableMapOf<String, Long>()
        val readable = mutableListOf<String>()
        val dirs = linkedSetOf<File>()
        val powerSupplyRoot = File("/sys/class/power_supply")
        if (powerSupplyRoot.isDirectory) {
            powerSupplyRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { if (it.name.equals("battery", ignoreCase = true)) 0 else 1 }
                ?.forEach { dirs.add(it) }
        }
        val directBattery = File("/sys/class/power_supply/battery")
        if (directBattery.isDirectory) dirs.add(directBattery)

        dirs.forEach { dir ->
            names.forEach nameLoop@{ name ->
                if (found.containsKey(name)) return@nameLoop
                val node = File(dir, name)
                val raw = runCatching { node.readText().trim().toLong() }.getOrNull() ?: return@nameLoop
                val normalized = if (name == "cycle_count") {
                    raw.takeIf { it in 0L..Int.MAX_VALUE.toLong() }
                } else {
                    normalizeCapacityUah(raw)
                }
                if (normalized != null) {
                    found[name] = normalized
                    readable += node.absolutePath
                }
            }
        }
        val broadcastCycleCount = context?.let { ctx ->
            runCatching {
                ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)
                    ?.takeIf { it >= 0 }
            }.getOrNull()
        }
        return HardwareBatteryMetrics(
            designCapacityUah = found["charge_full_design"],
            fullChargeCapacityUah = found["charge_full"],
            cycleCount = found["cycle_count"]?.toInt() ?: broadcastCycleCount,
            readableNodes = readable
        )
    }

    /**
     * Conservative discharge-only estimate. Returns null when samples are sparse,
     * contradictory, or non-linear. Use [evaluateFullChargeCapacity] for progress
     * and the exact rejection reason.
     */
    fun estimateFullChargeCapacity(samples: List<CapacitySample>): CapacityEstimate? =
        evaluateFullChargeCapacity(samples).estimate

    fun estimateFullChargeCapacity(samples: List<CapacitySample>, startTime: Long, endTime: Long): CapacityEstimate? =
        evaluateFullChargeCapacity(samples, startTime, endTime).estimate

    fun evaluateFullChargeCapacity(samples: List<CapacitySample>, startTime: Long, endTime: Long): CapacityEvaluation {
        if (startTime <= 0L || endTime <= startTime) {
            return CapacityEvaluation(
                estimate = null,
                reason = "Invalid measurement time window.",
                validSampleCount = 0,
                distinctSocCount = 0,
                socSpanPercent = 0,
                durationMs = 0L
            )
        }
        return evaluateFullChargeCapacity(samples.filter { it.time in startTime..endTime })
    }

    fun evaluateFullChargeCapacity(samples: List<CapacitySample>): CapacityEvaluation {
        val valid = samples.asSequence()
            .filter { it.status == "Discharging" && it.source == "Battery" }
            .filter { it.time > 0L && it.level in 1..100 && (it.chargeCounterUah ?: 0) > 0 }
            .distinctBy { it.time }
            .sortedBy { it.time }
            .toList()

        val durationMs = if (valid.size >= 2) valid.last().time - valid.first().time else 0L
        val span = if (valid.isNotEmpty()) valid.maxOf { it.level } - valid.minOf { it.level } else 0
        val points = valid.groupBy { it.level }.map { (level, group) ->
            level to median(group.map { it.chargeCounterUah!!.toDouble() })
        }.sortedBy { it.first }

        fun reject(reason: String, rSquared: Double? = null, relativeRmse: Double? = null) =
            CapacityEvaluation(
                estimate = null,
                reason = reason,
                validSampleCount = valid.size,
                distinctSocCount = points.size,
                socSpanPercent = span,
                durationMs = durationMs,
                rSquared = rSquared,
                relativeRmse = relativeRmse
            )

        if (valid.isEmpty()) {
            return reject("No valid discharging samples with positive charge-counter data were recorded. Keep the phone unplugged and verify that this device exposes charge_counter.")
        }
        if (valid.size < MIN_SAMPLE_COUNT) {
            return reject("Need at least $MIN_SAMPLE_COUNT valid discharging samples (have ${valid.size}).")
        }
        if (durationMs < MIN_TEST_DURATION_MS) {
            val mins = durationMs / 60_000L
            return reject("Need at least ${MIN_TEST_DURATION_MS / 60_000L} minutes of discharging samples (have ${mins} min).")
        }
        // During a discharge test, SOC must not materially rise. A one-point
        // gauge fluctuation is tolerated; larger reversals invalidate the run.
        if (valid.zipWithNext().any { (a, b) -> b.level > a.level + 1 }) {
            return reject("Battery percentage rose during the discharge test. Avoid charging or fuel-gauge jumps during measurement.")
        }
        if (span < MIN_SOC_SPAN_PERCENT) {
            return reject("Need at least a $MIN_SOC_SPAN_PERCENT% discharge span (have $span%).")
        }
        if (points.size < MIN_SAMPLE_COUNT) {
            return reject("Need at least $MIN_SAMPLE_COUNT distinct battery % levels (have ${points.size}).")
        }
        // Remaining charge must increase with SOC. Reject gauge jumps/recalibration
        // instead of turning them into a misleading capacity estimate.
        if (points.zipWithNext().any { (a, b) -> b.second < a.second * 0.97 }) {
            return reject("Charge-counter readings moved inconsistently relative to battery %.")
        }

        val meanX = points.map { it.first.toDouble() }.average()
        val meanY = points.map { it.second }.average()
        var numerator = 0.0
        var denominator = 0.0
        points.forEach { (level, counter) ->
            val dx = level - meanX
            numerator += dx * (counter - meanY)
            denominator += dx * dx
        }
        if (denominator <= 0.0) return reject("Insufficient battery % spread to compute capacity.")
        val slope = numerator / denominator
        val capacity = slope * 100.0
        if (!capacity.isFinite() || capacity !in MIN_CAPACITY_UAH..MAX_CAPACITY_UAH) {
            return reject("Computed capacity fell outside a plausible phone battery range (100–30,000 mAh).")
        }

        val intercept = meanY - slope * meanX
        val totalSquares = points.sumOf { (_, y) -> (y - meanY) * (y - meanY) }
        val residualSquares = points.sumOf { (x, y) ->
            val residual = y - (slope * x + intercept)
            residual * residual
        }
        if (totalSquares <= 0.0) return reject("Charge-counter readings did not change with battery %.")
        val rSquared = 1.0 - residualSquares / totalSquares
        val rmse = sqrt(residualSquares / points.size)
        val relativeRmse = rmse / capacity
        // Require a tight, near-linear relationship. This rejects poor fuel-gauge
        // counters and outlier-heavy runs rather than presenting false precision.
        if (rSquared < MIN_R_SQUARED || relativeRmse > MAX_RELATIVE_RMSE) {
            return reject(
                "Charge-counter curve was too noisy (R²=${"%.3f".format(rSquared)}, error=${"%.1f".format(relativeRmse * 100)}%). Try a steadier discharge run.",
                rSquared = rSquared,
                relativeRmse = relativeRmse
            )
        }

        return CapacityEvaluation(
            estimate = CapacityEstimate(capacity.toLong(), span, points.size),
            reason = null,
            validSampleCount = valid.size,
            distinctSocCount = points.size,
            socSpanPercent = span,
            durationMs = durationMs,
            rSquared = rSquared,
            relativeRmse = relativeRmse
        )
    }

    fun rawHealthRatioPercent(designCapacityUah: Long?, fullChargeCapacityUah: Long?): Int? {
        if (designCapacityUah == null || fullChargeCapacityUah == null) return null
        if (designCapacityUah <= 0L || fullChargeCapacityUah <= 0L) return null
        val pct = (fullChargeCapacityUah.toDouble() / designCapacityUah) * 100.0
        return pct.takeIf { it.isFinite() && it >= 1.0 }?.toInt()
    }

    fun healthPercent(designCapacityUah: Long?, fullChargeCapacityUah: Long?): Int? {
        if (designCapacityUah == null || fullChargeCapacityUah == null) return null
        if (designCapacityUah <= 0L || fullChargeCapacityUah <= 0L) return null
        return ((fullChargeCapacityUah.toDouble() / designCapacityUah) * 100.0)
            .takeIf { it in 1.0..100.0 }?.toInt()
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0 else sorted[middle]
    }

    const val MIN_SAMPLE_COUNT = 8
    const val MIN_SOC_SPAN_PERCENT = 30
    const val MIN_TEST_DURATION_MS = 30L * 60L * 1000L
    private const val MIN_CAPACITY_MAH = 100L
    private const val MAX_CAPACITY_MAH = 30_000L
    private const val MIN_CAPACITY_UAH = 100_000.0
    private const val MAX_CAPACITY_UAH = 30_000_000.0
    private const val MIN_R_SQUARED = 0.98
    private const val MAX_RELATIVE_RMSE = 0.025
}
