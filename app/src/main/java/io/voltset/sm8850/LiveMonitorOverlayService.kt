package io.voltset.sm8850

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import io.voltset.sm8850.core.PerCoreVoltage
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.RailVoltage
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight opt-in floating overlay displaying real-time PMIC closed-loop core voltages
 * (`vrm.apc0`, `vrm.apc1`, `vrm.gfx`) and QPT hardware power on top of games/benchmarks.
 */
class LiveMonitorOverlayService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var titleView: TextView? = null
    private var modeToggleView: TextView? = null
    private var cpu0Line: TextView? = null
    private var cpu1Line: TextView? = null
    private var coreRows: List<TextView> = emptyList()
    private var gpuPowerLine: TextView? = null
    private var perCoreMode: Boolean = true
    private var lastTelemetry: LiveTelemetryState = LiveTelemetryState()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureForeground()
        if (overlayView == null) {
            if (!attachOverlayView()) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        LiveTelemetryHub.acquire(applicationContext, TelemetryClient.OVERLAY)
        if (collectJob == null) {
            collectJob = serviceScope.launch {
                LiveTelemetryHub.state.collect { telemetry ->
                    render(telemetry)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        collectJob?.cancel()
        collectJob = null
        serviceScope.cancel()
        LiveTelemetryHub.release(TelemetryClient.OVERLAY)
        detachOverlayView()
        super.onDestroy()
    }

    private fun ensureForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VoltSet 实时核心电压悬浮窗",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "悬浮显示 PMIC 实测核心电压与硬件功耗"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LiveMonitorOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("VoltSet 实时核心电压监测中")
            .setContentText("点击返回 VoltSet，或点下方按钮关闭悬浮窗")
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "关闭悬浮窗", stopIntent).build())
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachOverlayView(): Boolean {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * density
            setColor(Color.argb(224, 15, 22, 33))
            setStroke(dp(1), Color.argb(120, 92, 138, 196))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "VoltSet · 8核电压"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.rgb(125, 211, 252))
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title

        val modeToggle = TextView(this).apply {
            text = "简略"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.rgb(186, 230, 253))
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(1), dp(6), dp(1))
            setOnClickListener {
                perCoreMode = !perCoreMode
                applyModeVisibility()
                render(lastTelemetry)
            }
        }
        modeToggleView = modeToggle

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.argb(210, 226, 232, 240))
            setPadding(dp(8), 0, dp(2), 0)
            setOnClickListener { stopSelf() }
        }

        header.addView(title)
        header.addView(modeToggle)
        header.addView(closeBtn)
        container.addView(header)

        fun makeMetricRow(initial: String, color: Int): TextView = TextView(this).apply {
            text = initial
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(color)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, 0)
        }

        val row0 = makeMetricRow("小核 -- mV", Color.rgb(110, 231, 183))
        val row1 = makeMetricRow("大核 -- mV", Color.rgb(147, 197, 253))
        val perCoreViews = listOf(
            makeMetricRow("C0 -- | C1 --", Color.rgb(110, 231, 183)),
            makeMetricRow("C2 -- | C3 --", Color.rgb(110, 231, 183)),
            makeMetricRow("C4 -- | C5 --", Color.rgb(110, 231, 183)),
            makeMetricRow("C6 -- | C7 --", Color.rgb(147, 197, 253)),
        )
        val row2 = makeMetricRow("GPU -- mV · 功耗 --", Color.rgb(203, 213, 225))
        cpu0Line = row0
        cpu1Line = row1
        coreRows = perCoreViews
        gpuPowerLine = row2
        container.addView(row0)
        container.addView(row1)
        perCoreViews.forEach { container.addView(it) }
        container.addView(row2)
        applyModeVisibility()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(92)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (abs(dx) > dp(3) || abs(dy) > dp(3)) dragging = true
                    if (dragging) {
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                else -> false
            }
        }

        return runCatching {
            wm.addView(container, params)
            overlayView = container
            layoutParams = params
            true
        }.getOrElse {
            false
        }
    }

    private fun detachOverlayView() {
        val view = overlayView ?: return
        overlayView = null
        layoutParams = null
        titleView = null
        modeToggleView = null
        cpu0Line = null
        cpu1Line = null
        coreRows = emptyList()
        gpuPowerLine = null
        runCatching { windowManager?.removeView(view) }
    }

    private fun applyModeVisibility() {
        titleView?.text = if (perCoreMode) "VoltSet · 8核电压" else "VoltSet · 实时电压"
        modeToggleView?.text = if (perCoreMode) "简略" else "8核"
        val compactVis = if (perCoreMode) View.GONE else View.VISIBLE
        val coreVis = if (perCoreMode) View.VISIBLE else View.GONE
        cpu0Line?.visibility = compactVis
        cpu1Line?.visibility = compactVis
        coreRows.forEach { it.visibility = coreVis }
        val view = overlayView
        val params = layoutParams
        if (view != null && params != null) {
            runCatching { windowManager?.updateViewLayout(view, params) }
        }
    }

    private fun render(telemetry: LiveTelemetryState) {
        lastTelemetry = telemetry
        val row0 = cpu0Line ?: return
        val row1 = cpu1Line ?: return
        val row2 = gpuPowerLine ?: return

        val err = telemetry.error
        if (!telemetry.running && err != null) {
            if (perCoreMode && coreRows.size >= 4) {
                coreRows[0].text = "采样中断"
                coreRows[1].text = err.take(28)
                coreRows[2].text = ""
                coreRows[3].text = ""
            } else {
                row0.text = "采样中断"
                row1.text = err.take(28)
            }
            row2.text = "点击右上角 ✕ 关闭"
            return
        }

        val v = telemetry.activeVoltages
        val scmiRows = LiveTelemetryHub.scmiRows
        if (perCoreMode && coreRows.size >= 4) {
            val perCore = QptPowerParser.buildPerCoreVoltages(
                voltages = v,
                coreStatuses = telemetry.activeCoreStatuses,
                cpu0FreqKhz = telemetry.activeCpu0FreqKhz,
                cpu1FreqKhz = telemetry.activeCpu1FreqKhz,
            )
            for (pairIdx in 0 until 4) {
                val left = perCore[pairIdx * 2]
                val right = perCore[pairIdx * 2 + 1]
                coreRows[pairIdx].text = "${formatCoreToken(left)} | ${formatCoreToken(right)}"
            }
        } else {
            row0.text = formatCpuRow("小核", 0, telemetry.activeCpu0FreqKhz, v?.apc0, scmiRows)
            row1.text = formatCpuRow("大核", 1, telemetry.activeCpu1FreqKhz, v?.apc1, scmiRows)
        }

        val gpuText = when (val g = v?.gfx) {
            null -> telemetry.activeGpuFreqHz.takeIf { it > 0L }?.let { "GPU ${it / 1_000_000L}M" } ?: "GPU --"
            else -> if (g.isActive) {
                val freq = telemetry.activeGpuFreqHz.takeIf { it > 0L }?.let { " ${it / 1_000_000L}M" }.orEmpty()
                "GPU ${g.validMv}mV$freq"
            } else {
                "GPU 休眠"
            }
        }
        val cpuMw = telemetry.instant?.cpuTotalMw?.let { " · ${it.roundToInt()}mW" }.orEmpty()
        val temp = telemetry.activeTempC?.let { String.format(Locale.US, " · %.0f°C", it) }.orEmpty()
        row2.text = "$gpuText$cpuMw$temp"
    }

    private fun formatCoreToken(core: PerCoreVoltage): String = when {
        core.activeMv != null -> {
            val load = core.loadPct?.let { " $it%" }.orEmpty()
            "C${core.coreId} ${core.activeMv}mV$load"
        }
        !core.online -> "C${core.coreId} 离线"
        else -> "C${core.coreId} 休眠"
    }

    private fun formatCpuRow(
        label: String,
        domain: Int,
        freqKhz: Int,
        rail: RailVoltage?,
        scmiRows: List<io.voltset.sm8850.core.VoltageDiffRow>,
    ): String {
        val freqStr = if (freqKhz > 0) String.format(Locale.US, "%.2fG", freqKhz / 1_000_000.0) else "休眠"
        if (rail == null) {
            return "$label  -- mV  $freqStr"
        }
        if (!rail.isActive) {
            return "$label  休眠断电 (${rail.setMv}mV)"
        }
        val scmiMv = QptPowerParser.matchScmiVoltageMv(scmiRows, domain, freqKhz)
        val deltaStr = scmiMv?.let {
            val d = rail.validMv - it
            if (d < 0) " (${d}mV)" else if (d > 0) " (+${d}mV)" else " (0)"
        }.orEmpty()
        return "$label  ${rail.validMv}mV  $freqStr$deltaStr"
    }

    companion object {
        private const val CHANNEL_ID = "voltset_live_monitor"
        private const val NOTIFICATION_ID = 8851
        private const val ACTION_STOP = "io.voltset.sm8850.action.STOP_OVERLAY"

        fun start(context: Context) {
            val intent = Intent(context, LiveMonitorOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LiveMonitorOverlayService::class.java))
        }
    }
}
