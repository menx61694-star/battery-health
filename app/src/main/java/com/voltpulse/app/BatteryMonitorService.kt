package com.voltpulse.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder

class BatteryMonitorService : Service() {
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private lateinit var store: HistoryStore
    private lateinit var prefs: SharedPreferences
    private var lastSource = "Battery"
    private var powerReceiverRegistered = false

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            ChargingAnimationDispatcher.handlePowerEvent(context, intent.action)
        }
    }

    private val sampler = object : Runnable {
        override fun run() {
            if (!prefs.getBoolean("background_monitoring", false)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            val snapshot = BatterySnapshot.read(this@BatteryMonitorService)
            val now = System.currentTimeMillis()
            runCatching {
                store.addSample(snapshot, now)
                val mode = when {
                    snapshot.status == "Charging" && snapshot.source != "Battery" -> "Charging"
                    snapshot.status == "Discharging" && snapshot.source == "Battery" -> "Discharging"
                    else -> null
                }
                store.syncSession(now, snapshot.level, mode)
            }
            lastSource = snapshot.source
            prefs.edit().putString("last_source", lastSource).apply()
            if (prefs.getBoolean("alerts_enabled", true)) checkAlerts(snapshot)
            updateNotification(snapshot)
            workerHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("VoltPulseMonitorWorker").apply { start() }
        workerHandler = Handler(workerThread.looper)
        store = HistoryStore(this)
        prefs = getSharedPreferences(ChargingAnimationPreferences.PREFS_NAME, MODE_PRIVATE)
        lastSource = prefs.getString("last_source", "Battery") ?: "Battery"
        createChannels()
        startForeground(NOTIFICATION_ID, buildNotification("Monitoring battery in background"))
        registerPowerReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Monitoring battery in background"))
        if (!prefs.getBoolean("background_monitoring", false)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        workerHandler.removeCallbacks(sampler)
        workerHandler.post(sampler)
        return START_STICKY
    }

    override fun onDestroy() {
        if (::workerHandler.isInitialized) workerHandler.removeCallbacks(sampler)
        if (powerReceiverRegistered) {
            runCatching { unregisterReceiver(powerReceiver) }
            powerReceiverRegistered = false
        }
        if (::workerThread.isInitialized) workerThread.quitSafely()
        if (::store.isInitialized) store.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerPowerReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        registerReceiver(powerReceiver, filter)
        powerReceiverRegistered = true
    }

    private fun createChannels() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "VoltPulse background monitoring", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "VoltPulse alerts", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun buildNotification(message: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("VoltPulse is monitoring")
            .setContentText(message)
            .setOngoing(true)
            .build()

    private fun updateNotification(snapshot: BatterySnapshot) {
        val level = snapshot.level?.let { "$it%" } ?: "Level unavailable"
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification("$level • ${snapshot.status}"))
    }

    private fun checkAlerts(snapshot: BatterySnapshot) {
        val canNotify = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canNotify) return

        val level = snapshot.level
        val charge = level != null && prefs.getBoolean("charge_alarm", true) &&
            snapshot.status == "Charging" && level >= prefs.getInt("charge_target", 80)
        val low = level != null && prefs.getBoolean("low_alarm", true) &&
            snapshot.status == "Discharging" && level <= prefs.getInt("low_target", 20)
        val heatTarget = prefs.getInt("heat_target", 45)
        val hot = prefs.getBoolean("heat_alarm", true) &&
            snapshot.temperatureC?.let { it >= heatTarget } == true

        if (level != null) {
            edgeAlert(1, charge, "Charge target reached", "Battery is at $level%.")
            edgeAlert(2, low, "Low battery", "Battery has dropped to $level%.")
        }
        edgeAlert(3, hot, "Battery temperature high", "Temperature crossed your configured threshold (${heatTarget}°C).")
    }

    private fun edgeAlert(id: Int, active: Boolean, title: String, message: String) {
        val key = "alert_active_$id"
        val wasActive = prefs.getBoolean(key, false)
        if (active && !wasActive) {
            val notification = Notification.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
                .setContentTitle(title)
                .setContentText(message)
                .setAutoCancel(true)
                .build()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(id, notification)
        }
        if (active != wasActive) prefs.edit().putBoolean(key, active).apply()
    }

    companion object {
        const val CHANNEL_ID = "volt_pulse_monitor"
        const val ALERT_CHANNEL_ID = "volt_pulse_alerts"
        const val NOTIFICATION_ID = 40
    }
}
