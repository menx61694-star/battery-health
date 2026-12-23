package com.voltpulse.app

import android.Manifest
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.voltpulse.app.diagnostics.BatteryDiagnosticsRepository
import com.voltpulse.app.diagnostics.BatteryDiagnosticsSnapshot
import com.voltpulse.app.ui.BatteryUiState
import com.voltpulse.app.ui.BatteryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private val tabViews = linkedMapOf<String, TextView>()
    private lateinit var store: HistoryStore
    private lateinit var prefs: SharedPreferences
    private lateinit var diagnosticsRepository: BatteryDiagnosticsRepository
    private lateinit var viewModel: BatteryViewModel

    private var uiState = BatteryUiState()
    private var renderedTab: String? = null
    private var lastUseFahrenheit = false
    private var lastSource = "Battery"
    private var lastSampleAt = 0L

    // Live view updaters prevent calling removeAllViews() every 5 seconds.
    private var dashboardUpdater: ((BatterySnapshot, Boolean) -> Unit)? = null
    private var healthLiveUpdater: ((BatterySnapshot) -> Unit)? = null
    private var testsLiveUpdater: ((BatterySnapshot) -> Unit)? = null
    private var activeTabJobId = 0

    // Observation test state persisted in SharedPreferences so rotation/recreation keeps it.
    private var testMinutes = 5
    private var testStart = 0L
    private var testEnd = 0L
    private var testStartLevel: Int? = null
    private var testing = false

    private val ticker = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val snapshot = BatterySnapshot.read(this@MainActivity)
            val now = System.currentTimeMillis()
            if (!prefs.getBoolean("background_monitoring", false)) {
                val shouldWriteSample = now - lastSampleAt >= 30_000L
                if (shouldWriteSample) lastSampleAt = now
                lastSource = snapshot.source
                prefs.edit().putString("last_source", lastSource).apply()
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching {
                        if (shouldWriteSample) store.addSample(snapshot, now)
                        val mode = when {
                            snapshot.status == "Charging" && snapshot.source != "Battery" -> "Charging"
                            snapshot.status == "Discharging" && snapshot.source == "Battery" -> "Discharging"
                            else -> null
                        }
                        store.syncSession(now, snapshot.level, mode)
                    }
                }
                if (prefs.getBoolean("alerts_enabled", true)) checkAlerts(snapshot)
            }
            if (testing && now >= testEnd) {
                stopTest()
                if (uiState.selectedTab == "Tests") renderTab(uiState.selectedTab, snapshot, forceRebuild = true)
            }
            viewModel.updateSnapshot(snapshot)
            handler.postDelayed(this, 5000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HistoryStore(this)
        diagnosticsRepository = BatteryDiagnosticsRepository.createDefault(this)
        viewModel = ViewModelProvider(this)[BatteryViewModel::class.java]
        uiState = viewModel.uiState.value
        lastUseFahrenheit = uiState.useFahrenheit
        prefs = getSharedPreferences(ChargingAnimationPreferences.PREFS_NAME, MODE_PRIVATE)
        lastSource = prefs.getString("last_source", "Battery") ?: "Battery"
        loadObservationTestState()

        window.statusBarColor = 0xFF05070A.toInt()
        window.navigationBarColor = 0xFF05070A.toInt()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(BatteryMonitorService.ALERT_CHANNEL_ID, "VoltPulse alerts", NotificationManager.IMPORTANCE_DEFAULT)
        )
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 701)
        }
        buildUi()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state -> onStateChanged(state) }
            }
        }
        viewModel.updateSnapshot(BatterySnapshot.read(this))
    }

    override fun onResume() {
        super.onResume()
        if (::prefs.isInitialized) {
            if (prefs.getBoolean(ChargingAnimationPreferences.KEY_PERMISSION_PENDING, false)) {
                val granted = Settings.canDrawOverlays(this)
                prefs.edit()
                    .putBoolean(ChargingAnimationPreferences.KEY_PERMISSION_PENDING, false)
                    .putBoolean(ChargingAnimationPreferences.KEY_ENABLED, granted)
                    .putBoolean(ChargingAnimationPreferences.KEY_OVERLAY_ENABLED, granted)
                    .apply()
            }
            if (uiState.selectedTab == "Settings") {
                val current = BatterySnapshot.read(this)
                viewModel.updateSnapshot(current)
                renderTab("Settings", current, forceRebuild = true)
            }
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        clearLiveUpdaters()
        if (::store.isInitialized) store.close()
        super.onDestroy()
    }

    private fun loadObservationTestState() {
        testMinutes = prefs.getInt("obs_test_minutes", 5).let { if (it in listOf(5, 15, 30)) it else 5 }
        testStart = prefs.getLong("obs_test_start", 0L)
        testEnd = prefs.getLong("obs_test_end", 0L)
        val savedLevel = prefs.getInt("obs_test_start_level", -1)
        testStartLevel = savedLevel.takeIf { it in 0..100 }
        testing = prefs.getBoolean("obs_test_active", false) && testEnd > testStart
        if (testing && System.currentTimeMillis() >= testEnd) {
            stopTest()
        }
    }

    private fun saveObservationTestState() {
        prefs.edit()
            .putInt("obs_test_minutes", testMinutes)
            .putLong("obs_test_start", testStart)
            .putLong("obs_test_end", testEnd)
            .putInt("obs_test_start_level", testStartLevel ?: -1)
            .putBoolean("obs_test_active", testing)
            .apply()
    }

    private fun checkAlerts(s: BatterySnapshot) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val level = s.level
        val charge = level != null && prefs.getBoolean("charge_alarm", true) &&
            s.status == "Charging" && level >= prefs.getInt("charge_target", 80)
        val low = level != null && prefs.getBoolean("low_alarm", true) &&
            s.status == "Discharging" && level <= prefs.getInt("low_target", 20)
        val heatTarget = prefs.getInt("heat_target", 45)
        val hot = prefs.getBoolean("heat_alarm", true) &&
            s.temperatureC?.let { it >= heatTarget } == true
        if (level != null) {
            edgeAlert(1, charge, "Charge target reached", "Battery is at $level%.")
            edgeAlert(2, low, "Low battery", "Battery has dropped to $level%.")
        }
        edgeAlert(3, hot, "Battery temperature high", "Temperature crossed your configured threshold (${heatTarget}°C).")
    }

    private fun edgeAlert(id: Int, active: Boolean, title: String, message: String) {
        val key = "alert_active_$id"
        val wasActive = prefs.getBoolean(key, false)
        if (active && !wasActive) notifyAlert(id, title, message)
        if (active != wasActive) prefs.edit().putBoolean(key, active).apply()
    }

    private fun notifyAlert(id: Int, title: String, message: String) {
        val n = Notification.Builder(this, BatteryMonitorService.ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF05070A.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(15), dp(18), dp(12))
            setBackgroundColor(0xFF0B0E14.toInt())
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(txt("VoltPulse", 22f, 0xFFFFFFFF.toInt(), true))
        brand.addView(txt("PRO BATTERY DIAGNOSTICS", 9f, 0xFF94A3B8.toInt()))
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(txt("● LIVE", 11f, 0xFF34D399.toInt()))
        root.addView(header)

        val tabs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        tabViews.clear()
        BatteryUiState.tabs.forEach { name ->
            val item = TextView(this).apply {
                text = name
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener { viewModel.selectTab(name) }
            }
            tabViews[name] = item
            row.addView(item)
        }
        tabs.addView(row)
        root.addView(tabs)
        updateTabSelection()

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setPadding(dp(14), dp(8), dp(14), dp(24))
        }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun updateTabSelection() {
        tabViews.forEach { (name, item) ->
            val selected = name == uiState.selectedTab
            item.setTextColor(if (selected) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
            item.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                if (selected) {
                    setColor(0xFF123329.toInt())
                    setStroke(dp(1), 0xFF10B981.toInt())
                } else {
                    setColor(0x00000000)
                    setStroke(dp(1), 0x00000000)
                }
            }
            item.alpha = if (selected) 1f else 0.82f
        }
    }

    private fun clearLiveUpdaters() {
        dashboardUpdater = null
        healthLiveUpdater = null
        testsLiveUpdater = null
    }

    private fun onStateChanged(state: BatteryUiState) {
        val tabChanged = state.selectedTab != renderedTab
        val unitChanged = state.useFahrenheit != lastUseFahrenheit
        uiState = state
        lastUseFahrenheit = state.useFahrenheit
        if (!::content.isInitialized) return
        updateTabSelection()
        val snapshot = state.snapshot ?: return

        if (tabChanged || content.childCount == 0) {
            renderTab(state.selectedTab, snapshot, forceRebuild = true)
            return
        }

        when (state.selectedTab) {
            "Dashboard" -> dashboardUpdater?.invoke(snapshot, state.useFahrenheit)
            "Health" -> healthLiveUpdater?.invoke(snapshot)
            "Tests" -> testsLiveUpdater?.invoke(snapshot)
            // Keep History & Settings stable on 5s ticks so scroll & animations are never reset.
            else -> if (unitChanged) renderTab(state.selectedTab, snapshot, forceRebuild = true)
        }
    }

    private fun render(snapshot: BatterySnapshot, forceRebuild: Boolean = false) {
        viewModel.updateSnapshot(snapshot)
        if (forceRebuild && ::content.isInitialized) {
            renderTab(uiState.selectedTab, snapshot, forceRebuild = true)
        }
    }

    private fun renderTab(tab: String, snapshot: BatterySnapshot, forceRebuild: Boolean) {
        if (!forceRebuild && tab == renderedTab && content.childCount > 0) return
        activeTabJobId++
        renderedTab = tab
        clearLiveUpdaters()
        content.removeAllViews()
        when (tab) {
            "Dashboard" -> dashboard(snapshot)
            "Health" -> health(snapshot, activeTabJobId)
            "History" -> history(activeTabJobId)
            "Tests" -> tests(snapshot, activeTabJobId)
            "Settings" -> settings(snapshot)
        }
    }

    private fun dashboard(s: BatterySnapshot) {
        val hero = card().apply { gravity = Gravity.CENTER }
        val gauge = Gauge(this)
        val levelLabel = txt("", 21f, 0xFFFFFFFF.toInt(), true)
        val statusLabel = txt("", 13f, 0xFF34D399.toInt())
        val sourceLabel = txt("", 11f, 0xFF94A3B8.toInt())
        hero.addView(gauge, LinearLayout.LayoutParams(dp(176), dp(176)))
        hero.addView(levelLabel)
        hero.addView(statusLabel)
        hero.addView(sourceLabel)
        content.addView(hero, margin())

        val grid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val a = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) }
        }
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) }
        }
        val currentCard = metricRef("Current", "", "Battery current sensor")
        val tempCard = metricRef("Temperature", "", "Tap to toggle °C / °F").apply {
            box.setOnClickListener { viewModel.toggleTemperatureUnit() }
        }
        val voltageCard = metricRef("Voltage", "", "Battery voltage")
        val powerCard = metricRef("Power", "", "Calculated current × voltage")
        a.addView(currentCard.box, margin())
        a.addView(tempCard.box, margin())
        b.addView(voltageCard.box, margin())
        b.addView(powerCard.box, margin())
        grid.addView(a)
        grid.addView(b)
        content.addView(grid)

        val techCard = metricRef("Technology", "", "Device-reported chemistry")
        val faultCard = metricRef("Android-reported fault flag", "", "System status only; not a battery-health test or rating")
        val counterCard = metricRef("Charge counter", "", "Not full-charge capacity")
        val trendPrimaryCard = metricRef("", "", "")
        val trendSecondaryCard = metricRef("", "", "")
        content.addView(techCard.box, margin())
        content.addView(faultCard.box, margin())
        content.addView(counterCard.box, margin())
        content.addView(trendPrimaryCard.box, margin())
        content.addView(trendSecondaryCard.box, margin())

        fun applySnapshot(snap: BatterySnapshot, useF: Boolean) {
            gauge.value = snap.level
            levelLabel.text = snap.level?.let { "$it% battery" } ?: "Battery level unavailable"
            statusLabel.text = snap.status
            sourceLabel.text = "${snap.source} • live device reading"
            currentCard.valueView.text = snap.currentMa?.let { "%.0f mA".format(it) } ?: "Unavailable"
            tempCard.valueView.text = snap.temperatureC?.let { v ->
                val t = if (useF) v * 9 / 5 + 32 else v
                "%.1f °%s".format(t, if (useF) "F" else "C")
            } ?: "Unavailable"
            voltageCard.valueView.text = snap.voltageMv?.let { "%.3f V".format(it / 1000.0) } ?: "Unavailable"
            powerCard.valueView.text = snap.powerW?.let { "%.2f W".format(it) } ?: "Unavailable"
            techCard.valueView.text = snap.technology ?: "Unavailable"
            faultCard.valueView.text = if (snap.health == "Good") "No fault reported" else snap.health
            counterCard.valueView.text = snap.chargeCounterUah?.let { "%.0f mAh".format(it / 1000.0) } ?: "Unavailable"

            val trendHolderId = activeTabJobId
            lifecycleScope.launch(Dispatchers.IO) {
                val trend = runCatching { recentRate(snap) }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (activeTabJobId != trendHolderId || renderedTab != "Dashboard") return@withContext
                    when (snap.status) {
                        "Charging" -> {
                            val target = prefs.getInt("charge_target", 80)
                            val reached = snap.level != null && snap.level >= target
                            val eta = when {
                                reached -> "Reached"
                                trend != null && trend > 0.05 && snap.level != null ->
                                    formatDuration(((target - snap.level) / trend * 3_600_000.0).toLong())
                                trend != null -> "Insufficient data"
                                else -> "Collecting data"
                            }
                            trendPrimaryCard.set("Estimated time to $target%", eta, "Trend-based estimate; requires at least 5 minutes of stable charging")
                            trendSecondaryCard.set(
                                "Charging speed",
                                trend?.takeIf { it > 0.0 }?.let { "%.1f%% per hour".format(it) } ?: "Insufficient data",
                                "Based on recent battery-level change; not charger wattage"
                            )
                            trendSecondaryCard.box.visibility = View.VISIBLE
                        }
                        "Discharging" -> {
                            val remaining = trend?.let { rate ->
                                if (rate < -0.05 && snap.level != null) formatDuration((snap.level / -rate * 3_600_000.0).toLong())
                                else "Insufficient data"
                            } ?: "Collecting data"
                            trendPrimaryCard.set(
                                "Drain rate",
                                trend?.takeIf { it < 0.0 }?.let { "%.1f%% per hour".format(-it) } ?: "Insufficient data",
                                "Based on recent battery-level change"
                            )
                            trendSecondaryCard.set("Estimated time remaining", remaining, "Trend-based estimate; varies with usage and signal")
                            trendSecondaryCard.box.visibility = View.VISIBLE
                        }
                        else -> {
                            trendPrimaryCard.set("Charge / drain estimate", "Unavailable", "Connect or disconnect power to begin a trend")
                            trendSecondaryCard.box.visibility = View.GONE
                        }
                    }
                }
            }
        }

        dashboardUpdater = ::applySnapshot
        applySnapshot(s, uiState.useFahrenheit)
    }

    private fun recentRate(snapshot: BatterySnapshot): Double? {
        val expectedSource = if (snapshot.status == "Charging") snapshot.source else "Battery"
        val points = store.samples(1).filter { it.source == expectedSource && it.status == snapshot.status && it.level >= 0 }
        if (points.size < 2) return null
        val newest = points.last()
        val cutoff = newest.time - 45L * 60_000L
        val recent = points.filter { it.time >= cutoff }
        if (recent.size < 2) return null
        val first = recent.first()
        val hours = (newest.time - first.time) / 3_600_000.0
        if (hours < 5.0 / 60.0) return null
        val delta = (newest.level - first.level).toDouble()
        if (kotlin.math.abs(delta) < 1.0) return null
        return delta / hours
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "Reached"
        val minutes = (ms / 60_000L).coerceAtMost(9999L)
        val hours = minutes / 60L
        val remainder = minutes % 60L
        return if (hours > 0) "${hours}h ${remainder}m" else "${remainder}m"
    }

    private fun health(s: BatterySnapshot, jobId: Int) {
        content.addView(title("Battery health diagnostics"))

        val hero = card()
        hero.addView(txt("BATTERY STATE OF HEALTH", 10f, 0xFF94A3B8.toInt(), true))
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val heroInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val healthValueView = txt("Loading…", 30f, 0xFFFFFFFF.toInt(), true)
        val healthSubView = txt("Reading device diagnostics", 12f, 0xFFCBD5E1.toInt())
        val healthBasisView = txt("", 10f, 0xFF94A3B8.toInt())
        val healthGauge = Gauge(this)
        heroInfo.addView(healthValueView)
        heroInfo.addView(healthSubView)
        heroInfo.addView(healthBasisView)
        heroRow.addView(heroInfo, LinearLayout.LayoutParams(0, -2, 1f))
        heroRow.addView(healthGauge, LinearLayout.LayoutParams(dp(112), dp(112)))
        hero.addView(heroRow)
        hero.addView(txt(
            "This is a capacity-based estimate, not a laboratory certification or Android fault rating.",
            10f, 0xFF94A3B8.toInt()
        ))
        content.addView(hero, margin())

        content.addView(title("Capacity overview"))
        val capacityRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val ratedCard = metricRef("Rated capacity", "Loading…", "")
        val fullCard = metricRef("Full-charge capacity", "Loading…", "")
        capacityRow.addView(ratedCard.box, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(5) })
        capacityRow.addView(fullCard.box, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(5) })
        content.addView(capacityRow, margin())

        content.addView(title("Hardware diagnostics"))
        val hardwareRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cycleCard = metricRef("Cycle count", "Loading…", "")
        val flagCard = metricRef("System health flag", if (s.health == "Good") "No fault reported" else s.health, "Android status only; not State of Health")
        hardwareRow.addView(cycleCard.box, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(5) })
        hardwareRow.addView(flagCard.box, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(5) })
        content.addView(hardwareRow, margin())

        val supportCard = card()
        supportCard.addView(txt("SENSOR & READING SOURCES", 10f, 0xFF94A3B8.toInt(), true))
        val sourcesText = txt("Checking available hardware interfaces…", 11f, 0xFFE2E8F0.toInt())
        val sensorsText = txt("", 10f, 0xFF94A3B8.toInt())
        supportCard.addView(sourcesText)
        supportCard.addView(sensorsText)
        content.addView(supportCard, margin())

        // Keep EditText outside the live updater so typing is never wiped every 5 seconds.
        val liveMeasurementCard = manualCapacityMeasurementPanel(s)

        fun refreshHealthData(currentSnapshot: BatterySnapshot) {
            lifecycleScope.launch(Dispatchers.IO) {
                val diagnostics = diagnosticsRepository.read()
                val testStart = prefs.getLong("capacity_test_start", 0L)
                val testEnd = prefs.getLong("capacity_test_end", 0L)
                val active = prefs.getBoolean("capacity_test_active", false)
                val samples = when {
                    active && testStart > 0L -> store.samplesSince(testStart)
                    testStart > 0L && testEnd > testStart -> store.capacitySamplesBetween(testStart, testEnd)
                    else -> emptyList()
                }
                val evaluation = when {
                    active && testStart > 0L -> BatteryHealthDiagnostics.evaluateFullChargeCapacity(samples)
                    testStart > 0L && testEnd > testStart -> BatteryHealthDiagnostics.evaluateFullChargeCapacity(samples, testStart, testEnd)
                    else -> null
                }

                withContext(Dispatchers.Main) {
                    if (activeTabJobId != jobId || renderedTab != "Health") return@withContext
                    updateHealthUi(
                        diagnostics, currentSnapshot, evaluation, active, testStart, testEnd,
                        healthValueView, healthSubView, healthBasisView, healthGauge,
                        ratedCard, fullCard, cycleCard, flagCard,
                        sourcesText, sensorsText, liveMeasurementCard
                    )
                }
            }
        }

        healthLiveUpdater = { snap -> refreshHealthData(snap) }
        refreshHealthData(s)
    }

    private fun updateHealthUi(
        diagnostics: BatteryDiagnosticsSnapshot,
        s: BatterySnapshot,
        evaluation: CapacityEvaluation?,
        active: Boolean,
        testStart: Long,
        testEnd: Long,
        healthValueView: TextView,
        healthSubView: TextView,
        healthBasisView: TextView,
        healthGauge: Gauge,
        ratedCard: MetricRef,
        fullCard: MetricRef,
        cycleCard: MetricRef,
        flagCard: MetricRef,
        sourcesText: TextView,
        sensorsText: TextView,
        liveMeasurementCard: MetricRef
    ) {
        val bmsDesignCapacity = diagnostics.designCapacityUah.value
        val bmsFullChargeCapacity = diagnostics.fullChargeCapacityUah.value
        val hardwareCycleCount = diagnostics.cycleCount.value
        val estimate = if (!active) evaluation?.estimate else null
        val fullCapacity = bmsFullChargeCapacity ?: estimate?.fullChargeCapacityUah
        val manualDesignCapacity = prefs.getLong("manual_design_capacity_mah", 0L)
            .takeIf { it in 100L..30000L }?.times(1000L)
        val designCapacity = bmsDesignCapacity ?: manualDesignCapacity
        val healthPercent = BatteryHealthDiagnostics.healthPercent(designCapacity, fullCapacity)
        val rawRatio = BatteryHealthDiagnostics.rawHealthRatioPercent(designCapacity, fullCapacity)

        healthGauge.value = healthPercent ?: if (rawRatio != null && rawRatio > 100) 100 else null
        healthValueView.text = when {
            healthPercent != null -> "$healthPercent%"
            rawRatio != null && rawRatio > 100 -> ">100%"
            else -> "Not measured"
        }
        healthSubView.text = when {
            healthPercent != null -> "Capacity ratio"
            rawRatio != null && rawRatio > 100 -> "Above rated capacity ($rawRatio% of design)"
            else -> "Waiting for reliable capacity data"
        }
        healthBasisView.text = when {
            rawRatio != null && rawRatio > 100 -> "Check your entered rated capacity or complete another discharge run"
            bmsFullChargeCapacity != null -> "Based on direct device capacity readings"
            estimate != null -> "Based on a discharge-test estimate"
            else -> "A reliable capacity reading is not available yet"
        }

        val designSource = when {
            bmsDesignCapacity != null -> "Device reported"
            manualDesignCapacity != null -> "Manually entered rated capacity"
            else -> "Enter rated capacity from official specifications"
        }
        val fullSource = when {
            bmsFullChargeCapacity != null -> "Direct device reading • ${diagnostics.fullChargeCapacityUah.source}"
            diagnostics.fullChargeCapacityUah.status.name == "PERMISSION_REQUIRED" -> "OEM diagnostic permission required"
            estimate != null -> "VoltPulse estimate • ${estimate.socSpanPercent}% SOC span, ${estimate.sampleCount} levels"
            else -> "Not available • complete a supported measurement"
        }

        ratedCard.set("Rated capacity", designCapacity?.let { "%.0f mAh".format(it / 1000.0) } ?: "Not set", designSource)
        fullCard.set("Full-charge capacity", fullCapacity?.let { "%.0f mAh".format(it / 1000.0) } ?: "Unavailable", fullSource)
        cycleCard.set(
            "Cycle count",
            hardwareCycleCount?.toString() ?: "Unavailable",
            diagnostics.cycleCount.source?.name?.replace('_', ' ') ?: diagnostics.cycleCount.status.name.replace('_', ' ')
        )
        flagCard.valueView.text = if (s.health == "Good") "No fault reported" else s.health

        sourcesText.text = "Design capacity: ${diagnostics.designCapacityUah.status.name.replace('_', ' ')} • " +
            "Full-charge capacity: ${diagnostics.fullChargeCapacityUah.status.name.replace('_', ' ')} • " +
            "Cycle count: ${diagnostics.cycleCount.status.name.replace('_', ' ')}"

        val chargeCounterStatus = s.chargeCounterUah?.takeIf { it > 0 }?.let { "OK (${it / 1000} mAh)" } ?: "Not exposed"
        val currentStatus = s.currentMa?.let { "OK (%.0f mA)".format(it) } ?: "Not exposed"
        val voltageStatus = s.voltageMv?.let { "OK ($it mV)" } ?: "Not exposed"
        val tempStatus = s.temperatureC?.let { "OK (%.1f °C)".format(it) } ?: "Not exposed"
        val bgStatus = if (prefs.getBoolean("background_monitoring", false)) "ON" else "OFF"
        sensorsText.text = "Charge counter: $chargeCounterStatus • Current: $currentStatus\n" +
            "Voltage: $voltageStatus • Temperature: $tempStatus • Background monitoring: $bgStatus"

        if (active && testStart > 0L) {
            val elapsedMin = ((System.currentTimeMillis() - testStart) / 60_000L).coerceAtLeast(0L)
            val progress = evaluation?.let {
                "Samples: ${it.validSampleCount}/${BatteryHealthDiagnostics.MIN_SAMPLE_COUNT} • " +
                    "Levels: ${it.distinctSocCount}/${BatteryHealthDiagnostics.MIN_SAMPLE_COUNT} • " +
                    "Span: ${it.socSpanPercent}%/${BatteryHealthDiagnostics.MIN_SOC_SPAN_PERCENT}% • " +
                    "Elapsed: ${elapsedMin}m/${BatteryHealthDiagnostics.MIN_TEST_DURATION_MS / 60_000L}m"
            } ?: "Elapsed: ${elapsedMin}m"
            val hint = evaluation?.reason?.let { "$progress\nNext: $it" }
                ?: "$progress\nCriteria met — you can tap Finish & calculate!"
            liveMeasurementCard.set("Manual measurement", "RUNNING • $elapsedMin min", hint)
        } else if (testStart > 0L && testEnd > testStart) {
            if (evaluation?.estimate != null) {
                val est = evaluation.estimate
                liveMeasurementCard.set(
                    "Last manual measurement",
                    "Completed • %.0f mAh".format(est.fullChargeCapacityUah / 1000.0),
                    "Calculated from ${est.sampleCount} distinct battery % levels across a ${est.socSpanPercent}% span."
                )
            } else {
                liveMeasurementCard.set(
                    "Last manual measurement",
                    "Insufficient data",
                    evaluation?.reason ?: "Needs 8+ distinct battery % levels, 30%+ discharge, and 30+ minutes."
                )
            }
        } else {
            val deviceNote = if (s.chargeCounterUah == null || s.chargeCounterUah <= 0) {
                "Warning: this phone is not currently exposing a positive charge-counter reading."
            } else {
                "Requires unplugged discharging and readable charge-counter data."
            }
            liveMeasurementCard.set("Last manual measurement", "Not started", deviceNote)
        }
    }

    private fun manualCapacityMeasurementPanel(s: BatterySnapshot): MetricRef {
        content.addView(title("Manual battery health measurement"))
        content.addView(txt("Step 1: Enter the battery's rated/design capacity in mAh (from its official specification). This is not the measured capacity.", 11f, 0xFF94A3B8.toInt()))
        val capacityInput = EditText(this).apply {
            hint = "Rated capacity in mAh"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(prefs.getLong("manual_design_capacity_mah", 0L).takeIf { it > 0L }?.toString() ?: "")
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF64748B.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(0xFF141923.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xFF273244.toInt())
            }
        }
        content.addView(capacityInput, margin())
        content.addView(action("Save rated capacity") {
            val value = capacityInput.text.toString().trim().toLongOrNull()
            if (value == null || value !in 100L..30000L) {
                Toast.makeText(this, "Enter a valid rated capacity (100–30000 mAh).", Toast.LENGTH_LONG).show()
            } else {
                prefs.edit().putLong("manual_design_capacity_mah", value).apply()
                Toast.makeText(this, "Rated capacity saved.", Toast.LENGTH_SHORT).show()
                healthLiveUpdater?.invoke(BatterySnapshot.read(this))
            }
        }, margin())

        content.addView(txt("Step 2: Start the discharge measurement while unplugged. Keep Background monitoring ON if the screen will be locked so samples keep recording.", 11f, 0xFF94A3B8.toInt()))
        val liveMeasurementCard = metricRef("Last manual measurement", "Loading…", "")
        content.addView(liveMeasurementCard.box, margin())

        val active = prefs.getBoolean("capacity_test_active", false)
        val start = prefs.getLong("capacity_test_start", 0L)
        if (active) {
            if (!prefs.getBoolean("background_monitoring", false)) {
                content.addView(txt("Tip: Background monitoring is OFF. Samples stop recording when you lock or leave VoltPulse.", 10f, 0xFFF59E0B.toInt()))
            }
            content.addView(action("Finish & calculate battery health") {
                val snapshot = BatterySnapshot.read(this)
                val now = System.currentTimeMillis()
                lifecycleScope.launch(Dispatchers.IO) {
                    store.addSample(snapshot, now)
                    prefs.edit().putBoolean("capacity_test_active", false).putLong("capacity_test_end", now).apply()
                    val eval = BatteryHealthDiagnostics.evaluateFullChargeCapacity(store.capacitySamplesBetween(start, now), start, now)
                    withContext(Dispatchers.Main) {
                        val msg = if (eval.estimate != null) {
                            "Estimated full-charge capacity: %.0f mAh (%d levels).".format(eval.estimate.fullChargeCapacityUah / 1000.0, eval.estimate.sampleCount)
                        } else {
                            eval.reason ?: "Measurement saved, but data is insufficient."
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        renderTab("Health", snapshot, forceRebuild = true)
                    }
                }
            }, margin())
            content.addView(action("Cancel measurement") {
                prefs.edit().putBoolean("capacity_test_active", false).putLong("capacity_test_start", 0L).putLong("capacity_test_end", 0L).apply()
                renderTab("Health", BatterySnapshot.read(this), forceRebuild = true)
            }, margin())
        } else {
            content.addView(action("Start manual measurement") {
                val now = BatterySnapshot.read(this)
                when {
                    now.status != "Discharging" || now.source != "Battery" ->
                        Toast.makeText(this, "Unplug the charger and wait for Discharging status.", Toast.LENGTH_LONG).show()
                    now.level == null || now.chargeCounterUah == null || now.chargeCounterUah <= 0 ->
                        Toast.makeText(this, "This phone is not exposing a usable charge-counter reading; discharge estimation cannot run on this device.", Toast.LENGTH_LONG).show()
                    else -> {
                        val time = System.currentTimeMillis()
                        lifecycleScope.launch(Dispatchers.IO) {
                            store.addSample(now, time)
                            prefs.edit()
                                .putLong("capacity_test_start", time)
                                .putLong("capacity_test_end", 0L)
                                .putBoolean("capacity_test_active", true)
                                .apply()
                            withContext(Dispatchers.Main) {
                                val bgWarn = if (!prefs.getBoolean("background_monitoring", false)) " Enable Background monitoring to sample while locked." else ""
                                Toast.makeText(this@MainActivity, "Measurement started. Collect 8+ distinct battery % levels over 30%+ discharge and 30+ minutes.$bgWarn", Toast.LENGTH_LONG).show()
                                renderTab("Health", now, forceRebuild = true)
                            }
                        }
                    }
                }
            }, margin())
        }

        content.addView(metric("Measurement acceptance criteria", "8+ distinct battery % levels • 30%+ discharge • 30+ minutes", "Requires real charge-counter readings and a consistent discharge trend. Exact failure reasons are shown above when checks fail."), margin())
        content.addView(txt("Health % is calculated only when both rated/design capacity and measured full-charge capacity are available. The estimate is not a laboratory measurement.", 10f, 0xFF94A3B8.toInt()))
        return liveMeasurementCard
    }

    private fun history(jobId: Int) {
        content.addView(title("Battery history"))

        val backupCard = card()
        backupCard.addView(title("Backup & restore"))
        backupCard.addView(txt(
            "Move your battery history between installs. Import adds records and skips exact duplicates; it never erases existing history.",
            11f, 0xFF94A3B8.toInt()
        ))
        val backupActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backupActions.addView(Button(this).apply {
            text = "Import CSV"
            isAllCaps = false
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                setColor(0xFF0D9488.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener { importCsv() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        backupActions.addView(Button(this).apply {
            text = "Export CSV"
            isAllCaps = false
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                setColor(0xFF334155.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener { exportCsv() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        backupCard.addView(backupActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        content.addView(backupCard, margin())

        val loadingNote = txt("Loading battery history…", 12f, 0xFF94A3B8.toInt())
        content.addView(loadingNote, margin())

        lifecycleScope.launch(Dispatchers.IO) {
            val points = store.samples(24)
            val screen = PowerSessionMetrics.screenDrain(points)
            val sessions = store.sessions().take(20)
            val sessionSamples = store.samplesForSessions(sessions)
            val measurements = sessions.zip(sessionSamples).map { (session, pts) ->
                session to PowerSessionMetrics.measure(session, pts)
            }
            withContext(Dispatchers.Main) {
                if (activeTabJobId != jobId || renderedTab != "History") return@withContext
                content.removeView(loadingNote)

                content.addView(title("Last 24 hours"))
                content.addView(card().apply {
                    addView(HistoryChart(this@MainActivity).apply { this.points = points }, LinearLayout.LayoutParams(-1, dp(220)))
                }, margin())
                content.addView(metric("Recorded samples", points.size.toString(), "Collected while app is open or background monitoring is enabled"), margin())
                val temperatures = points.mapNotNull { it.temperatureC }
                val voltages = points.mapNotNull { it.voltageMv }
                content.addView(metric(
                    "Temperature range",
                    if (temperatures.isEmpty()) "Unavailable" else "${"%.1f".format(temperatures.minOrNull())}–${"%.1f".format(temperatures.maxOrNull())} °C",
                    "Recorded battery sensor readings"
                ), margin())
                content.addView(metric(
                    "Voltage range",
                    if (voltages.isEmpty()) "Unavailable" else "${"%.3f".format(voltages.minOrNull()!! / 1000.0)}–${"%.3f".format(voltages.maxOrNull()!! / 1000.0)} V",
                    "Recorded battery voltage"
                ), margin())

                content.addView(title("Screen-on / screen-off discharge"))
                content.addView(metric(
                    "Screen-on drain",
                    screen.screenOnPercentPerHour?.let { "%.1f%% per hour".format(it) } ?: "Insufficient data",
                    "${screen.screenOnSamples} valid discharging samples; requires 10+ minutes and measurable drain"
                ), margin())
                content.addView(metric(
                    "Screen-off drain",
                    screen.screenOffPercentPerHour?.let { "%.1f%% per hour".format(it) } ?: "Insufficient data",
                    "${screen.screenOffSamples} valid discharging samples; requires 10+ minutes and measurable drain"
                ), margin())

                content.addView(title("Charging & discharging sessions"))
                if (measurements.isEmpty()) {
                    content.addView(txt("No complete power sessions recorded yet. Keep VoltPulse open or enable background monitoring.", 12f, 0xFF94A3B8.toInt()))
                }
                measurements.forEach { (session, m) ->
                    val duration = formatDuration(m.durationMs)
                    val endLabel = session.end?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "In progress"
                    val levelText = session.endLevel?.let { "${session.startLevel}% → ${it}%" } ?: "${session.startLevel}% → ongoing"
                    val rateLabel = if (session.type == "Charging") "Average charge rate" else "Average discharge rate"
                    val rate = m.ratePercentPerHour?.let { "%.1f%%/hour".format(kotlin.math.abs(it)) } ?: "Insufficient data"
                    val mah = m.rateMahPerHour?.let { " • %.0f mAh/hour".format(it) } ?: ""
                    val temp = m.averageTemperatureC?.let { " • avg %.1f °C".format(it) } ?: ""
                    content.addView(metric("${session.type} • $duration", levelText, "$endLabel • $rateLabel: $rate$mah$temp • ${m.sampleCount} samples"), margin())
                }
                content.addView(txt("Rates use recorded device readings, not charger labels. Gaps, small level changes or missing charge-counter data are reported as insufficient.", 10f, 0xFF64748B.toInt()))
                content.addView(txt("Up to 30 days of local samples are retained.", 10f, 0xFF64748B.toInt()))
            }
        }
    }

    private fun tests(s: BatterySnapshot, jobId: Int) {
        content.addView(title("Battery observation test"))
        content.addView(txt("Measures real battery level and temperature. No artificial CPU/GPU stress is run.", 12f, 0xFF94A3B8.toInt()))
        val choices = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply {
                setColor(0xFF0B0E14.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0xFF273244.toInt())
            }
        }
        listOf(5, 15, 30).forEach { m ->
            val selected = testMinutes == m
            val option = TextView(this).apply {
                text = "$m min"
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(12), dp(8), dp(12))
                setTextColor(if (selected) 0xFF34D399.toInt() else 0xFFCBD5E1.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (selected) 0xFF123329.toInt() else 0x00000000)
                    if (selected) setStroke(dp(1), 0xFF10B981.toInt())
                }
                alpha = if (testing) 0.45f else 1f
                isEnabled = !testing
                setOnClickListener {
                    testMinutes = m
                    saveObservationTestState()
                    renderTab("Tests", s, forceRebuild = true)
                }
            }
            choices.addView(option, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        }
        content.addView(choices, margin())
        content.addView(metric("Duration", "$testMinutes minutes", "Screen-on observation"), margin())

        var obsTimerCard: MetricRef? = null
        if (testing) {
            obsTimerCard = metricRef("Observation running", "", "Started ${DateFormat.getTimeInstance().format(Date(testStart))}")
            content.addView(obsTimerCard.box, margin())
            content.addView(action("Stop observation test") {
                stopTest()
                renderTab("Tests", BatterySnapshot.read(this), forceRebuild = true)
            }, margin())
        } else {
            content.addView(action("Start observation test") {
                val now = BatterySnapshot.read(this)
                testStart = System.currentTimeMillis()
                testEnd = testStart + testMinutes * 60_000L
                testStartLevel = now.level
                testing = true
                saveObservationTestState()
                renderTab("Tests", now, forceRebuild = true)
            }, margin())
        }
        val currentBatteryCard = metricRef("Current battery", s.level?.let { "$it%" } ?: "Unavailable", "Actual device reading")
        content.addView(currentBatteryCard.box, margin())
        if (!testing && testStart > 0L) {
            val end = s.level
            val drain = if (testStartLevel != null && end != null) "${testStartLevel!! - end} percentage points" else "Unavailable"
            content.addView(metric("Last observation result", drain, "Observation complete or stopped"), margin())
        }

        content.addView(title("Full-charge capacity measurement"))
        val capacityStart = prefs.getLong("capacity_test_start", 0L)
        val capacityActive = prefs.getBoolean("capacity_test_active", false)
        val capacityCard = metricRef("Capacity test", "Loading…", "")
        content.addView(capacityCard.box, margin())

        if (capacityActive) {
            content.addView(action("Finish & evaluate capacity test") {
                val endSnapshot = BatterySnapshot.read(this)
                val endTime = System.currentTimeMillis()
                lifecycleScope.launch(Dispatchers.IO) {
                    store.addSample(endSnapshot, endTime)
                    prefs.edit().putBoolean("capacity_test_active", false).putLong("capacity_test_end", endTime).apply()
                    val eval = BatteryHealthDiagnostics.evaluateFullChargeCapacity(store.capacitySamplesBetween(capacityStart, endTime), capacityStart, endTime)
                    withContext(Dispatchers.Main) {
                        val msg = if (eval.estimate != null) {
                            "Capacity estimate ready: %.0f mAh".format(eval.estimate.fullChargeCapacityUah / 1000.0)
                        } else {
                            eval.reason ?: "Insufficient data."
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        renderTab("Tests", endSnapshot, forceRebuild = true)
                    }
                }
            }, margin())
        } else {
            content.addView(action("Start / restart capacity measurement") {
                val startSnapshot = BatterySnapshot.read(this)
                when {
                    startSnapshot.status != "Discharging" || startSnapshot.source != "Battery" ->
                        Toast.makeText(this, "Unplug the charger and wait until the battery is discharging before starting.", Toast.LENGTH_LONG).show()
                    startSnapshot.chargeCounterUah == null || startSnapshot.chargeCounterUah <= 0 ->
                        Toast.makeText(this, "This device is not exposing a usable charge-counter reading. Discharge estimation cannot run here.", Toast.LENGTH_LONG).show()
                    else -> {
                        val startTime = System.currentTimeMillis()
                        lifecycleScope.launch(Dispatchers.IO) {
                            store.addSample(startSnapshot, startTime)
                            prefs.edit()
                                .putLong("capacity_test_start", startTime)
                                .putLong("capacity_test_end", 0L)
                                .putBoolean("capacity_test_active", true)
                                .apply()
                            withContext(Dispatchers.Main) {
                                Toast.makeText(this@MainActivity, "Capacity test started. Keep unplugged and collect 8+ distinct % levels over 30%+ discharge and 30+ minutes.", Toast.LENGTH_LONG).show()
                                renderTab("Tests", startSnapshot, forceRebuild = true)
                            }
                        }
                    }
                }
            }, margin())
        }

        val bmsCard = metricRef("Device BMS full-charge capacity", "Loading…", "Direct hardware value, if Android permits access")
        content.addView(bmsCard.box, margin())
        content.addView(txt("For reliable sampling, keep Background monitoring enabled if the phone will be locked. Otherwise keep VoltPulse open. Do not deliberately overheat or fully drain the battery.", 10f, 0xFF94A3B8.toInt()))

        fun updateTests(snap: BatterySnapshot) {
            currentBatteryCard.valueView.text = snap.level?.let { "$it%" } ?: "Unavailable"
            if (testing && obsTimerCard != null) {
                val sec = ((testEnd - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                obsTimerCard.valueView.text = "${sec / 60}m ${sec % 60}s remaining"
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val diagnostics = diagnosticsRepository.read()
                val savedStart = prefs.getLong("capacity_test_start", 0L)
                val savedEnd = prefs.getLong("capacity_test_end", 0L)
                val isActive = prefs.getBoolean("capacity_test_active", false)
                val eval = when {
                    isActive && savedStart > 0L -> BatteryHealthDiagnostics.evaluateFullChargeCapacity(store.samplesSince(savedStart))
                    savedStart > 0L && savedEnd > savedStart -> BatteryHealthDiagnostics.evaluateFullChargeCapacity(store.capacitySamplesBetween(savedStart, savedEnd), savedStart, savedEnd)
                    else -> null
                }
                withContext(Dispatchers.Main) {
                    if (activeTabJobId != jobId || renderedTab != "Tests") return@withContext
                    bmsCard.set(
                        "Device BMS full-charge capacity",
                        diagnostics.fullChargeCapacityUah.value?.let { "%.0f mAh".format(it / 1000.0) } ?: "Unavailable",
                        diagnostics.fullChargeCapacityUah.source?.name?.replace('_', ' ') ?: diagnostics.fullChargeCapacityUah.status.name.replace('_', ' ')
                    )
                    when {
                        isActive && savedStart > 0L -> {
                            val elapsed = ((System.currentTimeMillis() - savedStart) / 60_000L).coerceAtLeast(0L)
                            capacityCard.set(
                                "Capacity test",
                                "Running • $elapsed min",
                                eval?.reason ?: "All criteria met — ready to finish & evaluate."
                            )
                        }
                        savedStart > 0L && savedEnd > savedStart -> {
                            val est = eval?.estimate
                            capacityCard.set(
                                "Estimated full-charge capacity",
                                est?.let { "%.0f mAh".format(it.fullChargeCapacityUah / 1000.0) } ?: "Insufficient reliable data",
                                if (est != null) "Estimate from ${est.sampleCount} distinct levels across ${est.socSpanPercent}% range"
                                else eval?.reason ?: "Needs 8+ distinct battery % levels, 30%+ discharge, and 30+ minutes."
                            )
                        }
                        else -> capacityCard.set(
                            "Capacity test requirements",
                            "30%+ discharge • 8+ distinct levels • 30+ min",
                            "Charge-counter readings must be available while unplugged and discharging"
                        )
                    }
                }
            }
        }

        testsLiveUpdater = ::updateTests
        updateTests(s)
    }

    private fun stopTest() {
        testing = false
        saveObservationTestState()
        prefs.edit()
            .putLong("last_test_start", testStart)
            .putInt("last_test_start_level", testStartLevel ?: -1)
            .putLong("last_test_end", System.currentTimeMillis())
            .apply()
    }

    private fun settings(snapshot: BatterySnapshot) {
        content.addView(title("Alerts & preferences"))
        toggle("Enable notifications", "alerts_enabled", true)
        backgroundMonitoringToggle()
        toggle("Charge target alert", "charge_alarm", true)
        toggle("Low battery alert", "low_alarm", true)
        toggle("Overheating alert", "heat_alarm", true)
        threshold("Charge alert at", "charge_target", 80, 50, 100, "%")
        threshold("Low battery alert at", "low_target", 20, 5, 40, "%")
        threshold("Temperature alert at", "heat_target", 45, 38, 60, "°C")
        chargingAnimationSettings(snapshot)
        content.addView(txt("Background monitoring uses an ongoing notification and samples every 30 seconds. Android or the device manufacturer may still restrict background execution.", 10f, 0xFF94A3B8.toInt()))
        content.addView(title("About"))
        content.addView(metric("Version", BuildConfig.VERSION_NAME, "Native Kotlin • Android 8.0+"), margin())
        content.addView(metric("Privacy", "Local storage only", "No account or cloud upload"), margin())
    }

    private fun chargingAnimationSettings(snapshot: BatterySnapshot) {
        content.addView(title("Charging experience"))
        content.addView(txt("Choose the look that appears in your charging display. Your selection is saved on this phone.", 12f, 0xFF94A3B8.toInt()))
        val styles = ChargingAnimationStyle.entries
        val selected = ChargingAnimationStyle.fromName(prefs.getString(ChargingAnimationPreferences.KEY_STYLE, null))
        val batteryLevel = snapshot.level ?: 50

        val selectedCard = card().apply {
            background = GradientDrawable().apply {
                setColor(0xFF101D25.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0xFF10B981.toInt())
            }
        }
        selectedCard.addView(txt("LIVE PREVIEW", 10f, 0xFF34D399.toInt(), true))
        val preview = ChargingAnimationView(this, selected).apply { level = batteryLevel }
        selectedCard.addView(preview, LinearLayout.LayoutParams(-1, dp(184)))
        selectedCard.addView(txt(selected.title, 18f, 0xFFFFFFFF.toInt(), true))
        selectedCard.addView(txt(selected.description, 11f, 0xFF94A3B8.toInt()))
        selectedCard.addView(action("Open full-screen preview") {
            startActivity(Intent(this, ChargingAnimationActivity::class.java).putExtra("preview_mode", true))
        }, margin())
        selectedCard.addView(action("Test charging overlay") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant Display over other apps permission first.", Toast.LENGTH_LONG).show()
                launchExternalActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                    "Could not open overlay permission settings."
                )
            } else {
                try {
                    val intent = Intent(this, ChargingOverlayService::class.java)
                        .setAction(ChargingOverlayService.ACTION_PREVIEW)
                    startForegroundService(intent)
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not launch overlay: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        })
        content.addView(selectedCard, margin())

        // Setup & reliability diagnostics card.
        val overlayGranted = Settings.canDrawOverlays(this)
        val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        val ignoringBatteryOpt = runCatching { powerManager.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        val statusCard = card()
        statusCard.addView(txt("OVERLAY & RELIABILITY CHECK", 10f, 0xFF94A3B8.toInt(), true))
        statusCard.addView(txt(
            "Display over other apps: ${if (overlayGranted) "Granted" else "Not granted"}\n" +
                "Notifications: ${if (notificationsGranted) "Granted" else "Not granted"}\n" +
                "Battery optimization: ${if (ignoringBatteryOpt) "Unrestricted" else "Optimized (OEM may delay charging overlay)"}",
            11f, 0xFFE2E8F0.toInt()
        ))
        if (!ignoringBatteryOpt) {
            statusCard.addView(action("Open battery optimization settings") {
                launchExternalActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    "Could not open battery optimization settings."
                )
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        content.addView(statusCard, margin())

        content.addView(title("Animation styles"))
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        styles.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { style ->
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(if (style == selected) 0xFF123329.toInt() else 0xFF141923.toInt())
                        setStroke(dp(if (style == selected) 2 else 1), if (style == selected) 0xFF10B981.toInt() else 0xFF273244.toInt())
                    }
                    isClickable = true
                    isFocusable = true
                }
                // Static thumbnails save CPU/GPU/battery inside Settings; only the hero preview animates.
                val thumb = ChargingAnimationView(this, style).apply {
                    animate = false
                    level = batteryLevel
                }
                tile.addView(thumb, LinearLayout.LayoutParams(-1, dp(104)))
                tile.addView(txt(style.title, 13f, 0xFFFFFFFF.toInt(), true))
                tile.addView(txt(style.description, 10f, 0xFF94A3B8.toInt()))
                tile.setOnClickListener {
                    prefs.edit().putString(ChargingAnimationPreferences.KEY_STYLE, style.name).apply()
                    renderTab("Settings", BatterySnapshot.read(this), forceRebuild = true)
                }
                row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (row.childCount == 0) rightMargin = dp(6) else leftMargin = dp(6)
                    bottomMargin = dp(10)
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            rows.addView(row)
        }
        content.addView(rows)

        content.addView(title("When charger is connected"))
        val chargingRow = card().apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chargingRow.addView(txt("Enable VoltPulse charging animation", 14f, 0xFFFFFFFF.toInt()), LinearLayout.LayoutParams(0, -2, 1f))
        var suppressSwitchCallback = false
        chargingRow.addView(Switch(this@MainActivity).apply {
            isChecked = ChargingAnimationPreferences.isEnabled(prefs)
            setOnCheckedChangeListener { _, enabled ->
                if (suppressSwitchCallback) return@setOnCheckedChangeListener
                if (enabled && !Settings.canDrawOverlays(this@MainActivity)) {
                    prefs.edit().putBoolean(ChargingAnimationPreferences.KEY_PERMISSION_PENDING, true).apply()
                    suppressSwitchCallback = true
                    isChecked = false
                    suppressSwitchCallback = false
                    launchExternalActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                        "Could not open overlay permission settings."
                    )
                } else {
                    prefs.edit()
                        .putBoolean(ChargingAnimationPreferences.KEY_ENABLED, enabled)
                        .putBoolean(ChargingAnimationPreferences.KEY_OVERLAY_ENABLED, enabled)
                        .apply()
                }
            }
        })
        content.addView(chargingRow, margin())
        content.addView(txt("Turn this on to enable the lock-screen and overlay charging animation. Android will ask for Display over other apps permission. After allowing it, return to VoltPulse; the switch will turn on automatically.", 10f, 0xFF94A3B8.toInt()))
    }

    private fun backgroundMonitoringToggle() {
        val row = card().apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(txt("Background monitoring", 14f, 0xFFFFFFFF.toInt()), LinearLayout.LayoutParams(0, -2, 1f))
        var suppress = false
        row.addView(Switch(this).apply {
            isChecked = prefs.getBoolean("background_monitoring", false)
            setOnCheckedChangeListener { _, enabled ->
                if (suppress) return@setOnCheckedChangeListener
                prefs.edit().putBoolean("background_monitoring", enabled).apply()
                val service = Intent(this@MainActivity, BatteryMonitorService::class.java)
                if (enabled) {
                    try {
                        startForegroundService(service)
                        Toast.makeText(this@MainActivity, "Background monitoring enabled", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        prefs.edit().putBoolean("background_monitoring", false).apply()
                        suppress = true
                        isChecked = false
                        suppress = false
                        Toast.makeText(this@MainActivity, "Could not start monitoring: ${e.message ?: "service error"}", Toast.LENGTH_LONG).show()
                    }
                } else {
                    stopService(service)
                    Toast.makeText(this@MainActivity, "Background monitoring stopped", Toast.LENGTH_SHORT).show()
                }
            }
        })
        content.addView(row, margin())
    }

    private fun toggle(label: String, key: String, default: Boolean) {
        val row = card().apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(txt(label, 14f, 0xFFFFFFFF.toInt()), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Switch(this).apply {
            isChecked = prefs.getBoolean(key, default)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(key, v).apply() }
        })
        content.addView(row, margin())
    }

    private fun threshold(label: String, key: String, default: Int, min: Int, max: Int, suffix: String) {
        val box = card()
        val value = txt("$label: ${prefs.getInt(key, default)}$suffix", 13f, 0xFFFFFFFF.toInt(), true)
        box.addView(value)
        box.addView(SeekBar(this).apply {
            this.max = max - min
            progress = (prefs.getInt(key, default) - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = min + p
                    value.text = "$label: $v$suffix"
                    if (fromUser) prefs.edit().putInt(key, v).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        content.addView(box, margin())
    }

    private fun launchExternalActivity(intent: Intent, errorMessage: String) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, errorMessage, Toast.LENGTH_LONG).show()
        }
    }

    private fun exportCsv() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "VoltPulse-history.csv")
        }
        try {
            startActivityForResult(i, 702)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No file manager available to save CSV.", Toast.LENGTH_LONG).show()
        }
    }

    private fun importCsv() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(i, 703)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No file manager available to open CSV.", Toast.LENGTH_LONG).show()
        }
    }

    private fun readCsv(uri: Uri): String {
        val bytes = contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= 20 * 1024 * 1024) { "CSV file is larger than the 20 MB import limit." }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: error("Could not open the selected CSV file.")
        return String(bytes, Charsets.UTF_8)
    }

    @Deprecated("Legacy result API supports minSdk 26")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == 702) {
            lifecycleScope.launch(Dispatchers.IO) {
                val outcome = runCatching {
                    val csv = store.exportCsv()
                    val output = contentResolver.openOutputStream(uri) ?: error("Could not create the selected file.")
                    output.bufferedWriter().use { it.write(csv) }
                }
                withContext(Dispatchers.Main) {
                    val msg = if (outcome.isSuccess) "CSV export saved" else "Export failed: ${outcome.exceptionOrNull()?.message}"
                    Toast.makeText(this@MainActivity, msg, if (outcome.isSuccess) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                }
            }
        } else if (requestCode == 703) {
            lifecycleScope.launch(Dispatchers.IO) {
                val outcome = runCatching {
                    val csv = readCsv(uri)
                    csv to HistoryCsvCodec.parse(csv)
                }
                withContext(Dispatchers.Main) {
                    outcome.onSuccess { (csv, preview) ->
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Import VoltPulse history?")
                            .setMessage("Found ${preview.samples.size} battery samples and ${preview.sessions.size} power sessions.\n\nImport will add these records. Exact duplicates will be skipped. Existing history will not be deleted.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Import") { _, _ ->
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val importOutcome = runCatching { store.importCsv(csv) }
                                    withContext(Dispatchers.Main) {
                                        importOutcome.onSuccess { result ->
                                            Toast.makeText(
                                                this@MainActivity,
                                                "Imported ${result.importedSamples} samples and ${result.importedSessions} sessions; skipped ${result.skippedDuplicates} duplicates.",
                                                Toast.LENGTH_LONG
                                            ).show()
                                            if (uiState.selectedTab == "History") {
                                                renderTab("History", BatterySnapshot.read(this@MainActivity), forceRebuild = true)
                                            }
                                        }.onFailure { e ->
                                            Toast.makeText(this@MainActivity, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }.show()
                    }.onFailure { e ->
                        Toast.makeText(this@MainActivity, "Import rejected: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private data class MetricRef(
        val box: LinearLayout,
        val nameView: TextView,
        val valueView: TextView,
        val hintView: TextView
    ) {
        fun set(name: String, value: String, hint: String) {
            nameView.text = name
            valueView.text = value
            hintView.text = hint
        }
    }

    private fun metricRef(name: String, value: String, hint: String): MetricRef {
        val box = card().apply { setPadding(dp(13), dp(11), dp(13), dp(11)) }
        val nameView = txt(name, 11f, 0xFF94A3B8.toInt())
        val valueView = txt(value, 18f, 0xFFFFFFFF.toInt(), true)
        val hintView = txt(hint, 9f, 0xFF64748B.toInt())
        box.addView(nameView)
        box.addView(valueView)
        box.addView(hintView)
        return MetricRef(box, nameView, valueView, hintView)
    }

    private fun metric(name: String, value: String, hint: String): LinearLayout =
        metricRef(name, value, hint).box

    private fun title(s: String) = txt(s, 18f, 0xFFFFFFFF.toInt(), true).apply { setPadding(dp(2), dp(12), dp(2), dp(12)) }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = GradientDrawable().apply {
            setColor(0xFF141923.toInt())
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), 0xFF273244.toInt())
        }
    }
    private fun txt(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(3), 0, dp(3))
    }
    private fun action(s: String, run: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(0xFFF8FAFC.toInt())
        minHeight = dp(54)
        minimumHeight = dp(54)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        val secondary = s.contains("cancel", ignoreCase = true)
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            if (secondary) {
                setColor(0xFF1B2431.toInt())
                setStroke(dp(1), 0xFF334155.toInt())
            } else {
                setColor(0xFF0D9F75.toInt())
                setStroke(dp(1), 0xFF34D399.toInt())
            }
        }
        elevation = dp(2).toFloat()
        setOnClickListener { run() }
    }
    private fun margin() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

private class Gauge(context: android.content.Context) : View(context) {
    var value: Int? = null
        set(v) {
            field = v?.coerceIn(0, 100)
            invalidate()
        }
    private val density = context.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF263244.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val progress = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF10B981.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = 8f * density
        val size = width.coerceAtMost(height).toFloat()
        val left = (width - size) / 2f + p
        val top = (height - size) / 2f + p
        rect.set(left, top, left + size - 2f * p, top + size - 2f * p)
        canvas.drawArc(rect, -90f, 360f, false, track)
        value?.let { canvas.drawArc(rect, -90f, 360f * it / 100f, false, progress) }
        text.textSize = (size * 0.22f).coerceAtLeast(14f * density)
        canvas.drawText(value?.let { "$it%" } ?: "--", width / 2f, height / 2f + text.textSize * 0.35f, text)
    }
}
