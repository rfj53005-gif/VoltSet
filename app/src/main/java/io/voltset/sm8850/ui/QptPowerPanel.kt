package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.R
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.CpuCoreStatus
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.PerCoreVoltage
import io.voltset.sm8850.core.QptInstantPower
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.RailVoltage
import io.voltset.sm8850.core.SavedSetPowerRecord
import io.voltset.sm8850.core.VoltageDiffRow
import io.voltset.sm8850.core.cpuRailVoltageLabel
import java.util.Locale
import kotlin.math.roundToInt

private enum class TelemetryChartMode(val label: String) {
    VOLTAGE("簇电压曲线"),
    POWER("硬件功耗曲线"),
}

@Composable
internal fun QptPowerCard(
    state: VoltSetUiState,
    rows: List<VoltageDiffRow>,
    isSm8850: Boolean,
    bootSetId: Int?,
    onToggleMonitor: () -> Unit,
    onToggleOverlay: () -> Unit,
    onResetSession: () -> Unit,
    onSaveRecord: () -> Unit,
    onDeleteRecord: (Int) -> Unit,
    onClearRecords: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val instant = state.qptInstant
    val session = state.qptSession
    val liveVoltages = state.liveVoltages
    val canStartMonitor = state.snapshot?.systemProbe?.qptRails?.isNotEmpty() == true || isSm8850
    val hasVoltageHistory = remember(state.qptHistory) {
        state.qptHistory.any { it.voltages?.apc0?.isActive == true || it.voltages?.apc1?.isActive == true }
    }
    var chartMode by rememberSaveable { mutableStateOf(TelemetryChartMode.VOLTAGE) }
    val effectiveChartMode = if (hasVoltageHistory) chartMode else TelemetryChartMode.POWER
    val records = remember(state.savedPowerRecords) {
        state.savedPowerRecords.values.sortedBy { it.setId }
    }
    val baseRecord = state.savedPowerRecords[1]

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (state.qptMonitoring) 1.5.dp else 1.dp,
            color = if (state.qptMonitoring) MaterialTheme.colorScheme.primary else semantic.subtleBorder,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .instrumentGlass(LocalInstrumentGlass.current.monitorHeader, RoundedCornerShape(11.dp))
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isSm8850) "簇电压与功耗" else "硬件功耗 (QPT)",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    when {
                        state.qptError != null && !state.qptMonitoring ->
                            InstrumentTag("采样中断", tone = InstrumentTone.WARNING, icon = R.drawable.ic_warning)
                        state.qptError != null ->
                            InstrumentTag("采样异常", tone = InstrumentTone.WARNING, icon = R.drawable.ic_warning)
                        state.qptMonitoring -> InstrumentTag("实时采样中", tone = InstrumentTone.ACCENT, icon = R.drawable.ic_bolt)
                        session != null || records.isNotEmpty() -> InstrumentTag("未监测 · 历史")
                        else -> InstrumentTag("未监测")
                    }
                }
                val subtitle = when {
                    session != null -> buildString {
                        append("本轮采样 ${session.sampleCount} 次 · ${session.elapsedSec.roundToInt()} s")
                        bootSetId?.let { append(" · 已核对 Set $it") }
                        state.liveTempC?.let { append(String.format(Locale.US, " · %.1f°C", it)) }
                        if (state.overlayMonitoring) append(" · 悬浮窗开启")
                    }
                    liveVoltages != null -> buildString {
                        append("PMIC 实测电压已就绪")
                        state.liveTempC?.let { append(String.format(Locale.US, " · %.1f°C", it)) }
                        append(" · 等待功耗双点采样…")
                    }
                    state.qptMonitoring -> "正在连接 PMIC / QPT 实时采样…"
                    isSm8850 -> "PMIC 只读闭环电压 + QPT 硬件功耗 · 仅监测时运行"
                    else -> "每秒读取硬件能量计数器 · 仅监测时运行"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.qptMonitoring) {
                    OutlinedButton(
                        onClick = onToggleMonitor,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("停止监测")
                    }
                } else {
                    Button(
                        onClick = onToggleMonitor,
                        enabled = canStartMonitor,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("开始监测")
                    }
                }
                if (canStartMonitor) {
                    if (state.overlayMonitoring) {
                        Button(
                            onClick = onToggleOverlay,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("关闭悬浮窗")
                        }
                    } else {
                        OutlinedButton(
                            onClick = onToggleOverlay,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("悬浮窗")
                        }
                    }
                }
            }

            state.qptError?.let { err ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(16.dp))
                        Text(err, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (state.qptMonitoring && (liveVoltages != null || isSm8850)) {
                LiveVoltageSection(
                    voltages = liveVoltages ?: LiveRailVoltages(),
                    coreStatuses = state.liveCoreStatuses,
                    cpu0FreqKhz = state.liveCpu0FreqKhz,
                    cpu1FreqKhz = state.liveCpu1FreqKhz,
                    gpuFreqHz = state.liveGpuFreqHz,
                    rows = rows,
                )
            }

            if (state.qptMonitoring) {
                if (liveVoltages != null || isSm8850) {
                    Text(
                        text = "硬件实时功耗 (QPT)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QptRailBox(
                        title = "中核 cpu-m",
                        powerMw = instant?.cpuMidMw,
                        freqText = state.liveCpu0FreqKhz.takeIf { it > 0 }?.let { "${it / 1000} MHz" },
                        modifier = Modifier.weight(1f),
                    )
                    QptRailBox(
                        title = "大核 cpu-l",
                        powerMw = instant?.cpuLargeMw,
                        freqText = state.liveCpu1FreqKhz.takeIf { it > 0 }?.let { "${it / 1000} MHz" },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QptRailBox(
                        title = "GPU",
                        powerMw = instant?.gpuMw,
                        freqText = state.liveGpuFreqHz.takeIf { it > 0L }?.let { "${it / 1_000_000L} MHz" },
                        modifier = Modifier.weight(1f),
                    )
                    QptRailBox(
                        title = "CPU 合计",
                        powerMw = instant?.cpuTotalMw,
                        freqText = instant?.nspMw?.takeIf { it >= 1.0 }?.let { "NSP ${it.roundToInt()} mW" }
                            ?: state.liveTempC?.let { String.format(Locale.US, "SoC %.1f°C", it) },
                        highlighted = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.qptHistory.size >= 2) {
                    if (hasVoltageHistory) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CurveModePill(
                                text = TelemetryChartMode.VOLTAGE.label,
                                selected = effectiveChartMode == TelemetryChartMode.VOLTAGE,
                                onClick = { chartMode = TelemetryChartMode.VOLTAGE },
                            )
                            CurveModePill(
                                text = TelemetryChartMode.POWER.label,
                                selected = effectiveChartMode == TelemetryChartMode.POWER,
                                onClick = { chartMode = TelemetryChartMode.POWER },
                            )
                        }
                    }
                    when (effectiveChartMode) {
                        TelemetryChartMode.VOLTAGE -> LiveVoltageSparkline(history = state.qptHistory)
                        TelemetryChartMode.POWER -> QptSparkline(history = state.qptHistory)
                    }
                }
            }

            if (session != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (state.qptMonitoring) "本轮统计 · 实时累计" else "上轮统计 · 已停止",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            "CPU 合计均值 ${formatMw(session.avgCpuTotalMw)}",
                            style = MaterialTheme.typography.titleMedium.merge(TabularStyle),
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "中核 ${formatMw(session.avgCpuMidMw)} · 大核 ${formatMw(session.avgCpuLargeMw)}" +
                                " · GPU ${formatMw(session.avgGpuMw)}",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "CPU 双轨有效：${session.completeCpuSamples}/${session.sampleCount} 个区间",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (session.avgApc0Mv != null || session.avgApc1Mv != null || session.avgGfxMv != null) {
                            val avgVoltParts = buildList {
                                session.avgApc0Mv?.let { add("小核 $it mV") }
                                session.avgApc1Mv?.let { add("大核 $it mV") }
                                session.avgGfxMv?.let { add("GPU $it mV") }
                            }.joinToString(" · ")
                            Text(
                                text = "活跃均压（PMIC 实测）：$avgVoltParts",
                                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                color = semantic.goodAccent,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        val canSavePower = state.currentPowerRecord(0L) != null
                        if (!canSavePower) {
                            Text(state.powerRecordHint, style = MaterialTheme.typography.bodySmall)
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(onClick = onResetSession) {
                                Text("重置统计")
                            }
                            OutlinedButton(
                                onClick = onSaveRecord,
                                enabled = canSavePower,
                            ) {
                                Text(bootSetId?.let { "记录为 Set $it 均功耗" } ?: "档位待确认")
                            }
                        }
                    }
                }
            }

            if (records.isNotEmpty()) {
                HorizontalDivider(color = semantic.subtleBorder.copy(alpha = 0.7f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "已保存 · 各档位均功耗对比",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f).semantics { heading() },
                    )
                    TextButton(onClick = onClearRecords) {
                        Text("清空")
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (record in records) {
                        SavedPowerRecordRow(
                            record = record,
                            baselineRecord = if (record.setId != 1) baseRecord else null,
                            onDelete = { onDeleteRecord(record.setId) },
                        )
                    }
                }
            }
        }
    }
}

private enum class LiveVoltageViewMode(val label: String) {
    PER_CORE("逐核负载"),
    BY_CLUSTER("按簇汇总"),
}

@Composable
private fun LiveVoltageSection(
    voltages: LiveRailVoltages,
    coreStatuses: List<CpuCoreStatus>,
    cpu0FreqKhz: Int,
    cpu1FreqKhz: Int,
    gpuFreqHz: Long,
    rows: List<VoltageDiffRow>,
) {
    val semantic = LocalVoltSetColors.current
    var viewMode by rememberSaveable { mutableStateOf(LiveVoltageViewMode.PER_CORE) }
    val perCore = remember(voltages, coreStatuses, cpu0FreqKhz, cpu1FreqKhz) {
        QptPowerParser.buildPerCoreVoltages(voltages, coreStatuses, cpu0FreqKhz, cpu1FreqKhz)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "实时簇电压 · PMIC 实测（闭环）",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (opt in LiveVoltageViewMode.entries) {
                    CurveModePill(
                        text = opt.label,
                        selected = viewMode == opt,
                        onClick = { viewMode = opt },
                    )
                }
            }
        }

        when (viewMode) {
            LiveVoltageViewMode.PER_CORE -> {
                val perfCores = perCore.filter { it.domain == 0 }
                val primeCores = perCore.filter { it.domain == 1 }
                ClusterCoreVoltageGroup(
                    header = "性能核 CPU0–5 · APC0",
                    freqKhz = cpu0FreqKhz,
                    rail = voltages.apc0,
                    scmiPlannedMv = QptPowerParser.matchScmiVoltageMv(rows, 0, cpu0FreqKhz),
                    cores = perfCores,
                    accentColor = semantic.goodAccent,
                )
                ClusterCoreVoltageGroup(
                    header = "超大核 CPU6–7 · APC1",
                    freqKhz = cpu1FreqKhz,
                    rail = voltages.apc1,
                    scmiPlannedMv = QptPowerParser.matchScmiVoltageMv(rows, 1, cpu1FreqKhz),
                    cores = primeCores,
                    accentColor = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "SM8850 硬件为双簇共享供电（CPU0–5 共用 APC0，CPU6–7 共用 APC1），同簇在线核心电压一致。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            LiveVoltageViewMode.BY_CLUSTER -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LiveCoreVoltageBox(
                        title = "小核 CPU0–5 · APC0",
                        rail = voltages.apc0,
                        freqText = cpu0FreqKhz.takeIf { it > 0 }?.let { formatFreqMhz(it.toLong()) } ?: "频率未读到",
                        scmiPlannedMv = QptPowerParser.matchScmiVoltageMv(rows, 0, cpu0FreqKhz),
                        accentColor = semantic.goodAccent,
                        modifier = Modifier.weight(1f),
                    )
                    LiveCoreVoltageBox(
                        title = "大核 CPU6–7 · APC1",
                        rail = voltages.apc1,
                        freqText = cpu1FreqKhz.takeIf { it > 0 }?.let { formatFreqMhz(it.toLong()) } ?: "频率未读到",
                        scmiPlannedMv = QptPowerParser.matchScmiVoltageMv(rows, 1, cpu1FreqKhz),
                        accentColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        val secondaryChips = buildList {
            voltages.gfx?.let { g ->
                val freqSuffix = if (g.isActive && gpuFreqHz > 0L) " · ${gpuFreqHz / 1_000_000L}M" else ""
                val text = if (g.isActive) "GPU ${g.validMv} mV$freqSuffix" else "GPU 休眠 (设定 ${g.setMv})"
                add(text to g.isActive)
            }
            voltages.amx0?.let { r ->
                add((if (r.isActive) "AMX0 ${r.validMv} mV" else "AMX0 休眠") to r.isActive)
            }
            voltages.amx1?.let { r ->
                add((if (r.isActive) "AMX1 ${r.validMv} mV" else "AMX1 休眠") to r.isActive)
            }
            voltages.cx?.let { r ->
                add((if (r.isActive) "CX ${r.validMv} mV" else "CX 休眠") to r.isActive)
            }
            voltages.mx?.let { r ->
                add((if (r.isActive) "MX ${r.validMv} mV" else "MX 休眠") to r.isActive)
            }
        }
        if (secondaryChips.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for ((label, active) in secondaryChips) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClusterCoreVoltageGroup(
    header: String,
    freqKhz: Int,
    rail: RailVoltage?,
    scmiPlannedMv: Int?,
    cores: List<PerCoreVoltage>,
    accentColor: Color,
) {
    val semantic = LocalVoltSetColors.current
    val freqLabel = freqKhz.takeIf { it > 0 && rail?.isActive != false }
        ?.let { " · ${formatFreqMhz(it.toLong())}" }.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$header · ${cpuRailVoltageLabel(rail)}$freqLabel",
                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = if (rail?.isActive == true) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rail != null && rail.isActive && scmiPlannedMv != null) {
                val delta = rail.validMv - scmiPlannedMv
                val (pillBg, pillFg, pillText) = when {
                    delta < 0 -> Triple(semantic.goodContainer, semantic.onGoodContainer, "SCMI $scmiPlannedMv · 闭环 $delta mV")
                    delta > 0 -> Triple(semantic.warnContainer, semantic.onWarnContainer, "SCMI $scmiPlannedMv · +$delta mV")
                    else -> Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, "SCMI $scmiPlannedMv · 贴上限")
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(pillBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = pillText,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = pillFg,
                    )
                }
            } else if (rail != null && !rail.isActive) {
                Text(
                    text = "上次设定 ${rail.setMv} mV",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (pair in cores.chunked(2)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (core in pair) {
                        CoreVoltageCell(
                            core = core,
                            accentColor = accentColor,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun CoreVoltageCell(
    core: PerCoreVoltage,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalVoltSetColors.current
    val hasLoad = core.onlineReported && core.online && core.loadPct != null
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("CPU ${core.coreId}", style = MaterialTheme.typography.labelSmall.merge(TabularStyle))
                Text(core.loadLabel(), style = MaterialTheme.typography.labelSmall.merge(TabularStyle))
            }
            if (hasLoad) {
                val frac = (checkNotNull(core.loadPct) / 100f).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(999.dp))
                        .background(semantic.trackBackground),
                ) {
                    Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(accentColor))
                }
            }
        }
    }
}

@Composable
private fun LiveCoreVoltageBox(
    title: String,
    rail: RailVoltage?,
    freqText: String,
    scmiPlannedMv: Int?,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalVoltSetColors.current
    val isActive = rail?.isActive == true
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = if (isActive) BorderStroke(1.dp, accentColor.copy(alpha = 0.4f)) else null,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = cpuRailVoltageLabel(rail),
                style = MaterialTheme.typography.titleLarge.merge(TabularStyle),
                fontWeight = FontWeight.Bold,
                color = if (isActive) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (rail != null && !rail.isActive) {
                    "上次设定 ${rail.setMv} mV"
                } else {
                    freqText
                },
                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rail != null && rail.isActive && scmiPlannedMv != null) {
                val delta = rail.validMv - scmiPlannedMv
                val (pillBg, pillFg, pillText) = when {
                    delta < 0 -> Triple(semantic.goodContainer, semantic.onGoodContainer, "SCMI $scmiPlannedMv · 闭环 $delta mV")
                    delta > 0 -> Triple(semantic.warnContainer, semantic.onWarnContainer, "SCMI $scmiPlannedMv · +$delta mV")
                    else -> Triple(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.onSurfaceVariant, "SCMI $scmiPlannedMv · 贴上限")
                }
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(pillBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = pillText,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = pillFg,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveVoltageSparkline(history: List<QptInstantPower>) {
    val apc0Vals = history.map { it.voltages?.apc0?.activeMv?.toDouble() }
    val apc1Vals = history.map { it.voltages?.apc1?.activeMv?.toDouble() }
    val allActive = (apc0Vals + apc1Vals).filterNotNull()
    val rawMin = allActive.minOrNull() ?: 450.0
    val rawMax = allActive.maxOrNull() ?: 900.0
    val minMv = ((rawMin - 20.0).coerceAtLeast(400.0))
    val maxMv = maxOf(rawMax + 20.0, minMv + 60.0)
    val apc0Color = LocalVoltSetColors.current.goodAccent
    val apc1Color = MaterialTheme.colorScheme.primary
    val gridColor = LocalVoltSetColors.current.subtleBorder
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("小核 APC0", style = MaterialTheme.typography.labelSmall, color = apc0Color, fontWeight = FontWeight.SemiBold)
                Text("大核 APC1", style = MaterialTheme.typography.labelSmall, color = apc1Color, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = "实测 ${rawMin.roundToInt()}–${rawMax.roundToInt()} mV",
                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(78.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            drawLine(gridColor, Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 1.dp.toPx())
            fun plotNullable(values: List<Double?>, color: Color) {
                if (values.size < 2) return
                val step = size.width / (values.size - 1).coerceAtLeast(1)
                val path = Path()
                var penDown = false
                values.forEachIndexed { i, v ->
                    if (v == null) {
                        penDown = false
                    } else {
                        val x = i * step
                        val frac = ((v - minMv) / (maxMv - minMv)).toFloat().coerceIn(0f, 1f)
                        val y = size.height - frac * size.height
                        if (!penDown) {
                            path.moveTo(x, y)
                            penDown = true
                        } else {
                            path.lineTo(x, y)
                        }
                    }
                }
                drawPath(path, color = color, style = Stroke(width = 2.2.dp.toPx()))
            }
            plotNullable(apc1Vals, apc1Color)
            plotNullable(apc0Vals, apc0Color)
        }
    }
}

@Composable
private fun QptRailBox(
    title: String,
    powerMw: Double?,
    freqText: String?,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = powerMw?.let(::formatMw) ?: "未读到",
                style = MaterialTheme.typography.titleMedium.merge(TabularStyle),
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = freqText ?: "—",
                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun SavedPowerRecordRow(
    record: SavedSetPowerRecord,
    baselineRecord: SavedSetPowerRecord?,
    onDelete: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val deltaMw = baselineRecord?.let { record.avgCpuTotalMw - it.avgCpuTotalMw }
    val deltaPct = if (baselineRecord != null && baselineRecord.avgCpuTotalMw > 0 && deltaMw != null) {
        deltaMw * 100.0 / baselineRecord.avgCpuTotalMw.toDouble()
    } else {
        null
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Set ${record.setId} · CPU ${record.avgCpuTotalMw} mW (${record.elapsedSec}s)",
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    fontWeight = FontWeight.SemiBold,
                )
                val extraMeta = buildList {
                    if (record.avgCpu0Mhz > 0 || record.avgCpu1Mhz > 0) {
                        add("均频 ${record.avgCpu0Mhz}/${record.avgCpu1Mhz} MHz")
                    }
                    record.avgCpuTempC?.let { add(String.format(Locale.US, "%.1f°C", it)) }
                }.joinToString(" · ")
                Text(
                    text = "中核 ${record.avgCpuMidMw} · 大核 ${record.avgCpuLargeMw} · GPU ${record.avgGpuMw} mW" +
                        if (extraMeta.isNotEmpty()) "\n$extraMeta" else "",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (deltaMw != null && deltaPct != null) {
                val (bg, fg) = when {
                    deltaMw < 0 -> semantic.goodContainer to semantic.onGoodContainer
                    deltaMw > 0 -> semantic.warnContainer to semantic.onWarnContainer
                    else -> MaterialTheme.colorScheme.surface to MaterialTheme.colorScheme.onSurfaceVariant
                }
                val sign = if (deltaMw > 0) "+" else ""
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(bg)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = String.format(Locale.US, "%s%d mW (%s%.1f%%)", sign, deltaMw, sign, deltaPct),
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                    )
                }
            }
            TextButton(onClick = onDelete) {
                Text("删除")
            }
        }
    }
}

@Composable
private fun QptSparkline(history: List<QptInstantPower>) {
    val cpuValues = history.map { it.cpuTotalMw }
    val gpuValues = history.map { it.gpuMw }
    val peakMw = (cpuValues + gpuValues).filterNotNull().maxOrNull() ?: return
    val scaleMw = peakMw.coerceAtLeast(100.0)
    val cpuColor = MaterialTheme.colorScheme.primary
    val gpuColor = MaterialTheme.colorScheme.secondary
    val gridColor = LocalVoltSetColors.current.subtleBorder
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("CPU 功耗曲线", style = MaterialTheme.typography.labelSmall, color = cpuColor)
                Text("GPU", style = MaterialTheme.typography.labelSmall, color = gpuColor)
            }
            Text(
                text = "峰值 ${peakMw.roundToInt()} mW",
                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            drawLine(gridColor, Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 1.dp.toPx())
            fun plot(values: List<Double?>, color: Color) {
                if (values.size < 2) return
                val step = size.width / (values.size - 1).coerceAtLeast(1)
                val path = Path()
                values.forEachIndexed { i, v ->
                    if (v == null) return@forEachIndexed
                    val x = i * step
                    val y = size.height - (v / scaleMw).toFloat().coerceIn(0f, 1f) * size.height
                    if (i == 0 || values[i - 1] == null) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color = color, style = Stroke(width = 2.dp.toPx()))
            }
            plot(gpuValues, gpuColor.copy(alpha = 0.8f))
            plot(cpuValues, cpuColor)
        }
    }
}

private fun formatMw(value: Double?): String =
    value?.let { "${it.roundToInt()} mW" } ?: "-- mW"
