package com.voltpulse.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

data class BatterySnapshot(
    val level: Int?,
    val status: String,
    val source: String,
    val voltageMv: Int?,
    val temperatureTenthsC: Int?,
    val technology: String?,
    val currentNowUa: Int?,
    val chargeCounterUah: Int?,
    val health: String,
    val screenInteractive: Boolean
) {
    val temperatureC: Double?
        get() = temperatureTenthsC?.let { it / 10.0 }

    val currentMa: Double?
        get() = currentNowUa?.let { it / 1000.0 }

    val powerW: Double?
        get() {
            val current = currentNowUa ?: return null
            val voltage = voltageMv ?: return null
            return kotlin.math.abs(current.toDouble() * voltage.toDouble()) / 1_000_000_000.0
        }

    companion object {
        fun read(context: Context): BatterySnapshot {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return BatterySnapshot(null, "Unavailable", "Unavailable", null, null, null, null, null, "Unavailable", false)

            val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val screenInteractive = runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
            }.getOrDefault(false)
            fun property(id: Int): Int? = runCatching {
                val value = manager.getIntProperty(id)
                value.takeUnless { it == Int.MIN_VALUE }
            }.getOrNull()

            val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val level = if (rawLevel >= 0 && scale > 0) (rawLevel * 100 / scale).coerceIn(0, 100) else null

            val status = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                BatteryManager.BATTERY_STATUS_FULL -> "Full"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
                else -> "Unknown"
            }
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val source = when {
                (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "AC adapter"
                (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB"
                (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "Wireless"
                (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> "Dock"
                else -> "Battery"
            }
            val health = when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Failure reported"
                BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
                else -> "Unavailable"
            }

            return BatterySnapshot(
                level = level,
                status = status,
                source = source,
                voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).takeIf { it > 0 },
                temperatureTenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE },
                technology = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() },
                currentNowUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
                chargeCounterUah = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
                health = health,
                screenInteractive = screenInteractive
            )
        }
    }
}
