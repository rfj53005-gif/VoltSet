package io.voltset.sm8850.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.voltset.sm8850.CpuStressMode
import io.voltset.sm8850.R
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.BaselineSource
import io.voltset.sm8850.core.ClusterHardwareLimits
import io.voltset.sm8850.core.ClusterVoltageStats
import io.voltset.sm8850.core.CprhDriftAssessment
import io.voltset.sm8850.core.CpuCoreStatus
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.PerCoreVoltage
import io.voltset.sm8850.core.cpuRailVoltageLabel
import io.voltset.sm8850.core.QptInstantPower
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.RailVoltage
import io.voltset.sm8850.core.SavedSetPowerRecord
import io.voltset.sm8850.core.ScmiDataSource
import io.voltset.sm8850.core.ScmiPlanParser
import io.voltset.sm8850.core.VoltageDiffRow
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun VoltageScreen(
    state: VoltSetUiState,
    snapshot: DeviceSnapshot,
    onSelectClusterFilter: (Int?) -> Unit,
    onCaptureBaseline: () -> Unit,
    onToggleQptMonitor: () -> Unit,
    onToggleOverlayMonitor: () -> Unit,
    onResetQptSession: () -> Unit,
    onSavePowerRecord: () -> Unit,
    onDeletePowerRecord: (Int) -> Unit,
    onClearPowerRecords: () -> Unit,
    onStartCpuStress: (CpuStressMode, Int) -> Unit,
    onStopCpuStress: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = snapshot.voltageDiffRows
    val filteredRows = remember(rows, state.selectedClusterFilter) {
        when (state.selectedClusterFilter) {
            null -> rows
            else -> rows.filter { it.domain == state.selectedClusterFilter }
        }
    }
    val pdp0Stats = remember(rows) { ScmiPlanParser.summarizeByCluster(rows, 0) }
    val pdp1Stats = remember(rows) { ScmiPlanParser.summarizeByCluster(rows, 1) }
    val maxMv = remember(rows) {
        maxOf(
            rows.maxOfOrNull { maxOf(it.currentMv, it.baselineMv ?: 0) } ?: 1100,
            1,
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        if (snapshot.isSm8850) {
            item(key = "quality") {
                QualityCard(snapshot, onShowMessage, Modifier.padding(bottom = 12.dp))
            }
        }
        item(key = "scmi_summary") {
            ScmiSummaryCard(
                snapshot = snapshot,
                pdp0 = pdp0Stats,
                pdp1 = pdp1Stats,
                controlsEnabled = state.controlsEnabled,
                onCaptureBaseline = onCaptureBaseline,
            )
        }

        if (snapshot.systemProbe.qptRails.isNotEmpty() || snapshot.isSm8850 || state.savedPowerRecords.isNotEmpty()) {
            item(key = "qpt_power") {
                Box(Modifier.padding(top = 12.dp)) {
                    QptPowerCard(
                        state = state,
                        rows = rows,
                        isSm8850 = snapshot.isSm8850,
                        bootSetId = state.powerRecordSetIndex,
                        onToggleMonitor = onToggleQptMonitor,
                        onToggleOverlay = onToggleOverlayMonitor,
                        onResetSession = onResetQptSession,
                        onSaveRecord = onSavePowerRecord,
                        onDeleteRecord = onDeletePowerRecord,
                        onClearRecords = onClearPowerRecords,
                    )
                }
            }
        }

        item(key = "cpu_stress") {
            Box(Modifier.padding(top = 12.dp)) {
                CpuStressCard(
                    state = state,
                    hasQpt = snapshot.systemProbe.qptRails.isNotEmpty(),
                    onStart = onStartCpuStress,
                    onStop = onStopCpuStress,
                )
            }
        }

        if (snapshot.scmiError != null) {
            item(key = "scmi_error") {
                Box(Modifier.padding(top = 12.dp)) {
                    ScmiErrorCard(error = snapshot.scmiError, kernel = snapshot.kernelRelease)
                }
            }
        } else {
            if (rows.isNotEmpty()) {
                item(key = "voltage_curve") {
                    Box(Modifier.padding(top = 12.dp)) {
                        CpuVoltageCurveCard(
                            rows = rows,
                            limits0 = snapshot.pdpHardwareLimits?.clus0,
                            limits1 = snapshot.pdpHardwareLimits?.clus1,
                            selectedClusterFilter = state.selectedClusterFilter,
                            liveVoltages = state.liveVoltages,
                            liveCpu0FreqKhz = state.liveCpu0FreqKhz,
                            liveCpu1FreqKhz = state.liveCpu1FreqKhz,
                        )
                    }
                }
            }

            if (state.cprRails != null || state.cprRailsError != null) {
                item(key = "system_power_rails") {
                    Box(Modifier.padding(top = 12.dp)) {
                        SystemPowerRailsCard(
                            overview = state.cprRails,
                            error = state.cprRailsError,
                            liveVoltages = state.liveVoltages,
                        )
                    }
                }
            }

            item(key = "filters") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FilterChip(
                        selected = state.selectedClusterFilter == null,
                        onClick = { onSelectClusterFilter(null) },
                        label = { Text("全部 (${rows.size})") },
                    )
                    FilterChip(
                        selected = state.selectedClusterFilter == 0,
                        onClick = { onSelectClusterFilter(0) },
                        label = { Text("小核 PDP0 (${pdp0Stats.totalBins})") },
                    )
                    FilterChip(
                        selected = state.selectedClusterFilter == 1,
                        onClick = { onSelectClusterFilter(1) },
                        label = { Text("大核 PDP1 (${pdp1Stats.totalBins})") },
                    )
                }
            }

            if (filteredRows.isNotEmpty()) {
                item(key = "table_header") { VoltageTableHeader() }
                itemsIndexed(filteredRows, key = { _, row -> "${row.domain}/${row.freqKhz}" }) { index, row ->
                    val newCluster = state.selectedClusterFilter == null &&
                        (index == 0 || filteredRows[index - 1].domain != row.domain)
                    VoltageTableEntry(row, maxMv, newCluster, index == filteredRows.lastIndex)
                }
            }
        }
    }
}

@Composable
private fun QualityCard(
    snapshot: DeviceSnapshot,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val report = snapshot.qualityReport
    val sourceLabel = when (snapshot.scmiSource) {
        ScmiDataSource.ENERGY_MODEL -> "debugfs/energy_model 零模块"
        ScmiDataSource.KERNEL_MODULE -> "qcom-scmi-ro.ko"
        ScmiDataSource.NONE -> "SCMI"
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "体质电压表",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (report != null) {
                    TextButton(onClick = {
                        val text = buildString {
                            appendLine("VoltSet 体质电压表 · ${snapshot.deviceModel}")
                            appendLine("SCMI 计划电压 · 综合参考分 ${report.score}")
                            appendLine("读表来源：$sourceLabel")
                            snapshot.bootCpussIndex?.let {
                                val src = when {
                                    snapshot.bootSet.firmwareIndex != null -> "固件锁定"
                                    snapshot.bootSet.inferredFromScmi -> "SCMI 实测确认"
                                    else -> "推定"
                                }
                                appendLine("开机档位 Set $it（$src）")
                            }
                            for (cluster in report.clusters) {
                                appendLine()
                                appendLine("PDP${cluster.domain} · ${cluster.score} 分 · C=${cluster.coefficient}")
                                for (point in report.points.filter { it.domain == cluster.domain }) {
                                    appendLine("${formatFreqMhz(point.freqKhz)}  ${point.voltageMv} mV  ${point.powerUw} µW")
                                }
                            }
                        }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("VoltSet 体质电压表", text))
                        onShowMessage("已复制体质电压表")
                    }) {
                        Text("复制结果")
                    }
                }
            }
            if (report == null) {
                Text(
                    if (snapshot.scmiError != null) "读取 SCMI 计划电压后可查看体质参考分。"
                    else "两次读表和电压换算需通过校验才显示分数，可刷新重试。",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column {
                        Text("综合参考分", style = MaterialTheme.typography.labelMedium)
                        Text(
                            report.score.toString(),
                            style = MaterialTheme.typography.headlineMedium.merge(TabularStyle),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    for (cluster in report.clusters) {
                        Column {
                            Text("PDP${cluster.domain} · C=${cluster.coefficient}", style = MaterialTheme.typography.labelMedium)
                            Text(
                                cluster.score.toString(),
                                style = MaterialTheme.typography.headlineMedium.merge(TabularStyle),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                Text(
                    "两次读取一致 · ${report.points.size} 个频点 · $sourceLabel。分数随计划电压变化，仅供参考。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ScmiSummaryCard(
    snapshot: DeviceSnapshot,
    pdp0: ClusterVoltageStats,
    pdp1: ClusterVoltageStats,
    controlsEnabled: Boolean,
    onCaptureBaseline: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val (sourceText, bg, fg) = when (snapshot.baselineSource) {
        BaselineSource.VOLTSET -> Triple("VoltSet 原厂基线", semantic.goodContainer, semantic.onGoodContainer)
        BaselineSource.SUNTUNER -> Triple("已复用 SunTuner 原厂基线", semantic.goodContainer, semantic.onGoodContainer)
        BaselineSource.NONE -> Triple("暂无原厂基线", semantic.warnContainer, semantic.onWarnContainer)
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "SCMI 计划电压对比",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    val sourceSuffix = when (snapshot.scmiSource) {
                        ScmiDataSource.ENERGY_MODEL -> " · energy_model 零模块"
                        ScmiDataSource.KERNEL_MODULE -> " · 内核模块"
                        ScmiDataSource.NONE -> ""
                    }
                    Text(
                        text = when {
                            snapshot.bootSet.firmwareIndex != null -> "固件锁定 Set ${snapshot.bootSet.firmwareIndex}$sourceSuffix"
                            snapshot.bootSet.inferredFromScmi && snapshot.bootCpussIndex != null ->
                                "本次开机 Set ${snapshot.bootCpussIndex}（SCMI 实测确认）$sourceSuffix"
                            snapshot.bootCpussIndex != null -> "本次开机推定 Set ${snapshot.bootCpussIndex}$sourceSuffix"
                            else -> "本次开机档待确认$sourceSuffix"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(bg)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = sourceText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ClusterStatsBox(
                    title = "小核 PDP0 (CPU0–5)",
                    stats = pdp0,
                    modifier = Modifier.weight(1f),
                )
                ClusterStatsBox(
                    title = "大核 PDP1 (CPU6–7)",
                    stats = pdp1,
                    modifier = Modifier.weight(1f),
                )
            }

            val cprhDrift = remember(snapshot.bootCpussIndex, snapshot.voltageDiffRows) {
                CprhDriftAssessment.assess(snapshot.bootCpussIndex, snapshot.voltageDiffRows)
            }
            if (cprhDrift.isLikelyCprhDrift) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Set 1 检测到 ${cprhDrift.affectedBins} 个频点出现 ${formatRange(cprhDrift.minDeltaMv, cprhDrift.maxDeltaMv)} 偏移：" +
                            "这是每次冷启 PDP0 CPRH 老化传感器重测并在 4 mV 步进取整引起的正常校准波动，可点击下方按钮以本次冷启刷新原厂基线。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            if (snapshot.canSaveStockBaseline) {
                OutlinedButton(
                    onClick = onCaptureBaseline,
                    enabled = controlsEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (snapshot.baselineSource == BaselineSource.VOLTSET) {
                            "刷新 Set 1 原厂基线（以本次冷启为准）"
                        } else {
                            "在 Set 1 采集并保存为 VoltSet 原厂基线"
                        },
                    )
                }
            } else if (snapshot.baselineSource == BaselineSource.NONE) {
                Text(
                    text = "提示：切换回 Set 1 并重启后刷新，应用会自动保存原厂 SCMI 基线用于对比实际降压幅度。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ClusterStatsBox(
    title: String,
    stats: ClusterVoltageStats,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalVoltSetColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val rangeStr = if (stats.minDeltaMv != null && stats.maxDeltaMv != null) {
                formatRange(stats.minDeltaMv, stats.maxDeltaMv)
            } else {
                "共 ${stats.totalBins} 档"
            }
            Text(
                text = rangeStr,
                style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                fontWeight = FontWeight.SemiBold,
                color = if ((stats.minDeltaMv ?: 0) < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (stats.loweredBins > 0 || stats.unchangedBins > 0 || stats.raisedBins > 0) {
                    "降压 ${stats.loweredBins}/${stats.totalBins} 档"
                } else {
                    "等待基线对比"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ScmiErrorCard(
    error: String,
    kernel: String,
) {
    val semantic = LocalVoltSetColors.current
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = semantic.warnContainer),
        border = BorderStroke(1.dp, semantic.warnBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = semantic.onWarnContainer,
                modifier = Modifier.size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "未能读取 SCMI 电压表",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = semantic.onWarnContainer,
                )
                Text(
                    text = "$error\n内核：$kernel",
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.onWarnContainer,
                )
            }
        }
    }
}

@Composable
private fun VoltageTableHeader() {
    Surface(
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("频率", Modifier.weight(1.25f), style = MaterialTheme.typography.labelMedium)
            Text("原厂", Modifier.weight(0.8f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
            Text("当前", Modifier.weight(0.85f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
            Text("基线差值", Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun VoltageTableEntry(row: VoltageDiffRow, maxMv: Int, newCluster: Boolean, last: Boolean) {
    Surface(
        shape = RoundedCornerShape(bottomStart = if (last) 14.dp else 0.dp, bottomEnd = if (last) 14.dp else 0.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            if (newCluster) {
                Text(
                    text = if (row.domain == 0) "PDP0 · CPU0–5" else "PDP1 · CPU6–7",
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                HorizontalDivider(color = LocalVoltSetColors.current.subtleBorder, modifier = Modifier.padding(horizontal = 14.dp))
            }
            VoltageRowItem(row = row, maxMv = maxMv)
        }
    }
}

@Composable
private fun VoltageRowItem(
    row: VoltageDiffRow,
    maxMv: Int,
) {
    val semantic = LocalVoltSetColors.current
    val delta = row.deltaMv
    val (pillBg, pillFg, deltaText) = when {
        delta == null -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            row.expectedCdbCxMv?.let { "目标 ${formatSignedMv(it)}" } ?: "--",
        )
        delta < 0 -> Triple(semantic.goodContainer, semantic.onGoodContainer, "${delta} mV")
        delta > 0 -> Triple(semantic.warnContainer, semantic.onWarnContainer, "+$delta mV")
        else -> Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, "0 mV")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatFreqMhz(row.freqKhz),
                style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1.25f),
            )
            Text(
                text = row.baselineMv?.let { "$it" } ?: "--",
                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.8f),
            )
            Text(
                text = "${row.currentMv} mV",
                style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.85f),
            )
            Box(
                modifier = Modifier.weight(1.0f),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(pillBg)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = deltaText,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = pillFg,
                    )
                }
            }
        }

        val currentFraction = (row.currentMv.toFloat() / maxMv.toFloat()).coerceIn(0.05f, 1f)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(semantic.trackBackground),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(currentFraction)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        when {
                            delta != null && delta < 0 -> semantic.goodAccent
                            delta != null && delta > 0 -> semantic.warnBorder
                            else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        },
                    ),
            )
        }
    }
}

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

private enum class CpuCurveMode(val label: String) {
    VF("频压曲线"),
    DELTA("降压差值"),
    LIMITS("硬件限位"),
}

private data class CpuFittedSeries(
    val rawBase: List<Pair<Int, Float>>,
    val rawCur: List<Pair<Int, Float>>,
    val rawDelta: List<Pair<Int, Float>>,
    val fitBase: List<Pair<Int, Float>>,
    val fitCur: List<Pair<Int, Float>>,
    val fitDelta: List<Pair<Int, Float>>,
    val fitFloor: List<Pair<Int, Float>>,
    val fitCeil: List<Pair<Int, Float>>,
)

@Composable
private fun CpuVoltageCurveCard(
    rows: List<VoltageDiffRow>,
    limits0: ClusterHardwareLimits?,
    limits1: ClusterHardwareLimits?,
    selectedClusterFilter: Int?,
    liveVoltages: LiveRailVoltages? = null,
    liveCpu0FreqKhz: Int = 0,
    liveCpu1FreqKhz: Int = 0,
) {
    val semantic = LocalVoltSetColors.current
    var localCluster by rememberSaveable { mutableIntStateOf(0) }
    val activeCluster = selectedClusterFilter ?: localCluster
    val clusterRows = remember(rows, activeCluster) {
        rows.filter { it.domain == activeCluster }.sortedBy { it.freqKhz }
    }
    if (clusterRows.size < 2) return
    val limits = if (activeCluster == 0) limits0 else limits1
    val liveRail = if (activeCluster == 0) liveVoltages?.apc0 else liveVoltages?.apc1
    val liveFreqKhz = if (activeCluster == 0) liveCpu0FreqKhz else liveCpu1FreqKhz
    val liveActiveMv = liveRail?.activeMv
    val liveRowIndex = remember(clusterRows, liveFreqKhz) {
        if (liveFreqKhz <= 0) {
            null
        } else {
            val target = liveFreqKhz.toLong()
            var bestIdx = -1
            var bestDiff = Long.MAX_VALUE
            clusterRows.forEachIndexed { idx, row ->
                val d = kotlin.math.abs(row.freqKhz - target)
                if (d < bestDiff) {
                    bestDiff = d
                    bestIdx = idx
                }
            }
            bestIdx.takeIf { it >= 0 && bestDiff <= 15_000L }
        }
    }
    val liveMarkerColor = Color(0xFF0EA5E9)

    val hasBaseline = remember(clusterRows) { clusterRows.count { it.baselineMv != null } >= 2 }
    val hasDelta = remember(clusterRows) { clusterRows.count { it.deltaMv != null } >= 2 }
    val hasLimits = remember(clusterRows, limits) {
        clusterRows.count { limits?.limitsByFreqKhz?.containsKey(it.freqKhz) == true } >= 2
    }

    var mode by rememberSaveable { mutableStateOf(CpuCurveMode.VF) }
    val effectiveMode = when (mode) {
        CpuCurveMode.DELTA -> if (hasDelta) CpuCurveMode.DELTA else CpuCurveMode.VF
        CpuCurveMode.LIMITS -> if (hasLimits) CpuCurveMode.LIMITS else CpuCurveMode.VF
        CpuCurveMode.VF -> CpuCurveMode.VF
    }

    var selectedIndex by remember(activeCluster, clusterRows.size) { mutableIntStateOf(clusterRows.lastIndex) }
    val safeIndex = selectedIndex.coerceIn(0, clusterRows.lastIndex)
    val selected = clusterRows[safeIndex]
    val selectedLimit = limits?.limitsByFreqKhz?.get(selected.freqKhz)

    val series = remember(clusterRows, limits) {
        val rawBase = mutableListOf<Pair<Int, Float>>()
        val rawCur = mutableListOf<Pair<Int, Float>>()
        val rawDelta = mutableListOf<Pair<Int, Float>>()
        val rawFloor = mutableListOf<Pair<Int, Float>>()
        val rawCeil = mutableListOf<Pair<Int, Float>>()

        clusterRows.forEachIndexed { i, r ->
            rawCur += i to r.currentMv.toFloat()
            r.baselineMv?.let { rawBase += i to it.toFloat() }
            r.deltaMv?.let { rawDelta += i to it.toFloat() }
            limits?.limitsByFreqKhz?.get(r.freqKhz)?.let { lim ->
                rawFloor += i to lim.cxFloorMv.toFloat()
                rawCeil += i to lim.cxCeilMv.toFloat()
            }
        }

        val fitBase = fitSmoothSeries(rawBase)
        var fitCur = fitSmoothSeries(rawCur)
        val fitDelta = fitSmoothSeries(rawDelta)
        val fitFloor = fitSmoothSeries(rawFloor)
        val fitCeil = fitSmoothSeries(rawCeil)

        // Prevent fitted curve from crossing baseline when raw data never crosses
        val rawBaseMap = rawBase.toMap()
        val rawCurMap = rawCur.toMap()
        val fitBaseMap = fitBase.toMap()
        val shared = clusterRows.indices.filter { it in rawBaseMap && it in rawCurMap && it in fitBaseMap }
        if (shared.isNotEmpty()) {
            val allLe = shared.all { rawCurMap.getValue(it) <= rawBaseMap.getValue(it) }
            val allGe = shared.all { rawCurMap.getValue(it) >= rawBaseMap.getValue(it) }
            if (allLe) {
                fitCur = fitCur.map { (idx, v) ->
                    val bv = fitBaseMap[idx]
                    idx to if (bv != null) minOf(v, bv) else v
                }
            } else if (allGe) {
                fitCur = fitCur.map { (idx, v) ->
                    val bv = fitBaseMap[idx]
                    idx to if (bv != null) maxOf(v, bv) else v
                }
            }
        }

        CpuFittedSeries(
            rawBase = rawBase,
            rawCur = rawCur,
            rawDelta = rawDelta,
            fitBase = fitBase,
            fitCur = fitCur,
            fitDelta = fitDelta,
            fitFloor = fitFloor,
            fitCeil = fitCeil,
        )
    }

    val surfaceColor = MaterialTheme.colorScheme.surface
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val baselineColor = Color(0xFFD97706) // warm amber for stock baseline
    val activeColor = semantic.goodAccent // vibrant emerald for undervolted curve
    val warnAccent = semantic.warnBorder
    val limitColor = MaterialTheme.colorScheme.primary

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header + cluster switcher
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${if (activeCluster == 0) "小核 PDP0" else "大核 PDP1"} 频压曲线（${clusterRows.size} 档）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (selectedClusterFilter == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CurveModePill(
                            text = "PDP0",
                            selected = localCluster == 0,
                            onClick = { localCluster = 0 },
                        )
                        CurveModePill(
                            text = "PDP1",
                            selected = localCluster == 1,
                            onClick = { localCluster = 1 },
                        )
                    }
                }
            }

            // View mode switcher (频压曲线 / 降压差值 / 硬件限位) + legend
            if (hasDelta || hasLimits) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CurveModePill(
                        text = CpuCurveMode.VF.label,
                        selected = effectiveMode == CpuCurveMode.VF,
                        onClick = { mode = CpuCurveMode.VF },
                    )
                    if (hasDelta) {
                        CurveModePill(
                            text = CpuCurveMode.DELTA.label,
                            selected = effectiveMode == CpuCurveMode.DELTA,
                            onClick = { mode = CpuCurveMode.DELTA },
                        )
                    }
                    if (hasLimits) {
                        CurveModePill(
                            text = CpuCurveMode.LIMITS.label,
                            selected = effectiveMode == CpuCurveMode.LIMITS,
                            onClick = { mode = CpuCurveMode.LIMITS },
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when (effectiveMode) {
                    CpuCurveMode.VF -> {
                        if (hasBaseline) CurveLegendItem(color = baselineColor, label = "原厂基线")
                        CurveLegendItem(color = activeColor, label = "当前计划")
                        if (liveActiveMv != null && liveRowIndex != null) {
                            CurveLegendItem(color = liveMarkerColor, label = "PMIC 实测 ($liveActiveMv mV)")
                        }
                    }
                    CpuCurveMode.DELTA -> {
                        CurveLegendItem(color = baselineColor, label = "基线 0 mV", dashed = true)
                        CurveLegendItem(color = activeColor, label = "降压幅度 (ΔmV)")
                    }
                    CpuCurveMode.LIMITS -> {
                        CurveLegendItem(color = limitColor.copy(alpha = 0.28f), label = "硬件限位 [floor, ceil]", band = true)
                        if (hasBaseline) CurveLegendItem(color = baselineColor, label = "原厂基线")
                        CurveLegendItem(color = activeColor, label = "当前计划")
                        if (liveActiveMv != null && liveRowIndex != null) {
                            CurveLegendItem(color = liveMarkerColor, label = "PMIC 实测 ($liveActiveMv mV)")
                        }
                    }
                }
            }

            // Interactive readout strip for selected CPU frequency
            val delta = selected.deltaMv
            val (badgeBg, badgeFg, badgeText) = when {
                delta != null && delta < 0 -> Triple(semantic.goodContainer, semantic.onGoodContainer, "$delta mV")
                delta != null && delta > 0 -> Triple(semantic.warnContainer, semantic.onWarnContainer, "+$delta mV")
                delta == 0 -> Triple(surfaceColor, onSurfaceVariant, "0 mV")
                selected.expectedCdbCxMv != null -> Triple(
                    surfaceColor,
                    onSurfaceVariant,
                    "目标 ${formatSignedMv(selected.expectedCdbCxMv)}",
                )
                else -> Triple(surfaceColor, onSurfaceVariant, null)
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = surfaceContainer,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = formatFreqMhz(selected.freqKhz),
                                style = MaterialTheme.typography.labelLarge.merge(TabularStyle),
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                            badgeText?.let {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(badgeBg)
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                        fontWeight = FontWeight.SemiBold,
                                        color = badgeFg,
                                    )
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            CurveStepButton(
                                label = "▼",
                                enabled = safeIndex > 0,
                                onClick = { selectedIndex = (safeIndex - 1).coerceAtLeast(0) },
                            )
                            CurveStepButton(
                                label = "▲",
                                enabled = safeIndex < clusterRows.lastIndex,
                                onClick = { selectedIndex = (safeIndex + 1).coerceAtMost(clusterRows.lastIndex) },
                            )
                        }
                    }
                    val detailLine = buildString {
                        if (selected.baselineMv != null) {
                            append("原厂基线 ${selected.baselineMv} mV → 当前 ${selected.currentMv} mV")
                        } else {
                            append("当前计划电压 ${selected.currentMv} mV")
                        }
                        selected.expectedCdbCxMv?.let {
                            append(" · 表定 ${formatSignedMv(it)}")
                        }
                    }
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        color = onSurfaceVariant,
                    )
                    selectedLimit?.let { lim ->
                        val headroom = selected.currentMv - lim.cxFloorMv
                        val headroomText = if (headroom <= 0) "已触硬件底线" else "距底线 +$headroom mV"
                        val acdSuffix = if (lim.olvAcdMarginMv > 0) " · ACD ${lim.olvAcdMarginMv} mV" else ""
                        Text(
                            text = "硬件限位 ${lim.cxFloorMv}–${lim.cxCeilMv} mV · $headroomText$acdSuffix",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            color = onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
            }

            // Interactive Canvas: Y-axis = Every CPU frequency (MHz), X-axis = Voltage (mV) or Delta (ΔmV)
            val density = LocalDensity.current
            val yFontSp = when {
                clusterRows.size >= 32 -> 8.2f
                clusterRows.size >= 22 -> 9.0f
                else -> 10.5f
            }
            val rowPitchDp = when {
                clusterRows.size >= 32 -> 13
                clusterRows.size >= 22 -> 14
                else -> 16
            }
            val yLabelPaintNormal = remember(onSurfaceVariant, density, yFontSp) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurfaceVariant.toArgb()
                    textSize = with(density) { yFontSp.sp.toPx() }
                    textAlign = AndroidPaint.Align.RIGHT
                    typeface = Typeface.MONOSPACE
                }
            }
            val yLabelPaintActive = remember(onSurface, density, yFontSp) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurface.toArgb()
                    textSize = with(density) { (yFontSp + 0.6f).sp.toPx() }
                    textAlign = AndroidPaint.Align.RIGHT
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                }
            }
            val xLabelPaint = remember(onSurfaceVariant, density) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurfaceVariant.toArgb()
                    textSize = with(density) { 10f.sp.toPx() }
                    textAlign = AndroidPaint.Align.CENTER
                    typeface = Typeface.MONOSPACE
                }
            }

            val padLeftPx = with(density) { 44.dp.toPx() }
            val padRightPx = with(density) { 14.dp.toPx() }
            val padTopPx = with(density) { 12.dp.toPx() }
            val padBottomPx = with(density) { 26.dp.toPx() }
            val chartHeightDp = (clusterRows.size * rowPitchDp + 40).coerceIn(250, 480).dp

            fun pickNearestRow(touchY: Float, totalHeight: Float) {
                val ch = (totalHeight - padTopPx - padBottomPx).coerceAtLeast(1f)
                val raw = ((padTopPx + ch - touchY) / ch) * (clusterRows.size - 1)
                selectedIndex = raw.roundToInt().coerceIn(0, clusterRows.lastIndex)
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeightDp)
                    .pointerInput(clusterRows.size, padTopPx, padBottomPx) {
                        detectTapGestures { offset ->
                            pickNearestRow(offset.y, size.height.toFloat())
                        }
                    },
            ) {
                val cw = (size.width - padLeftPx - padRightPx).coerceAtLeast(1f)
                val ch = (size.height - padTopPx - padBottomPx).coerceAtLeast(1f)
                fun yOf(i: Int): Float = padTopPx + ch - (i.toFloat() / (clusterRows.size - 1)) * ch

                val allX = buildList {
                    when (effectiveMode) {
                        CpuCurveMode.VF -> {
                            series.rawCur.forEach { add(it.second) }
                            series.rawBase.forEach { add(it.second) }
                            series.fitCur.forEach { add(it.second) }
                            series.fitBase.forEach { add(it.second) }
                            if (liveActiveMv != null && liveRowIndex != null) add(liveActiveMv.toFloat())
                        }
                        CpuCurveMode.DELTA -> {
                            add(0f)
                            series.rawDelta.forEach { add(it.second) }
                            series.fitDelta.forEach { add(it.second) }
                        }
                        CpuCurveMode.LIMITS -> {
                            series.rawCur.forEach { add(it.second) }
                            series.rawBase.forEach { add(it.second) }
                            series.fitFloor.forEach { add(it.second) }
                            series.fitCeil.forEach { add(it.second) }
                            if (liveActiveMv != null && liveRowIndex != null) add(liveActiveMv.toFloat())
                        }
                    }
                }
                val rawMinX = allX.minOrNull() ?: 0f
                val rawMaxX = allX.maxOrNull() ?: 1f
                val minSpan = if (effectiveMode == CpuCurveMode.DELTA) 8f else 20f
                val spanX = (rawMaxX - rawMinX).coerceAtLeast(minSpan)
                val minX = if (effectiveMode == CpuCurveMode.DELTA && rawMaxX == rawMinX) {
                    rawMinX - 4f
                } else {
                    rawMinX - spanX * 0.06f
                }
                val maxX = if (effectiveMode == CpuCurveMode.DELTA && rawMaxX == rawMinX) {
                    rawMaxX + 4f
                } else {
                    rawMaxX + spanX * 0.06f
                }
                fun xOf(v: Float): Float = padLeftPx + ((v - minX) / (maxX - minX)) * cw

                val axisY = padTopPx + ch
                val dashedGrid = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))

                // Vertical dashed gridlines + X-axis voltage / delta labels
                val tickCount = if (effectiveMode == CpuCurveMode.DELTA) 4 else 5
                val tickLo = if (effectiveMode == CpuCurveMode.DELTA && rawMaxX == rawMinX) -4f else rawMinX
                val tickHi = if (effectiveMode == CpuCurveMode.DELTA && rawMaxX == rawMinX) 4f else rawMaxX
                val xTicks = (0..tickCount).map { step ->
                    val v = tickLo + (tickHi - tickLo) * step / tickCount.toFloat()
                    val rounded = v.roundToInt()
                    val lbl = if (effectiveMode == CpuCurveMode.DELTA && rounded > 0) "+$rounded" else rounded.toString()
                    v to lbl
                }.distinctBy { it.second }

                for ((xv, label) in xTicks) {
                    val x = xOf(xv)
                    drawLine(
                        color = gridColor.copy(alpha = 0.55f),
                        start = Offset(x, padTopPx),
                        end = Offset(x, axisY),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashedGrid,
                    )
                    drawLine(
                        color = onSurfaceVariant.copy(alpha = 0.55f),
                        start = Offset(x, axisY),
                        end = Offset(x, axisY + 3.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                    drawContext.canvas.nativeCanvas.drawText(
                        label,
                        x,
                        axisY + 15.dp.toPx(),
                        xLabelPaint,
                    )
                }

                // Axes baselines
                drawLine(
                    color = gridColor,
                    start = Offset(padLeftPx, padTopPx),
                    end = Offset(padLeftPx, axisY),
                    strokeWidth = 1.dp.toPx(),
                )
                drawLine(
                    color = gridColor,
                    start = Offset(padLeftPx, axisY),
                    end = Offset(size.width - padRightPx, axisY),
                    strokeWidth = 1.dp.toPx(),
                )

                // Every single CPU frequency row: subtle horizontal guide + crisp upright MHz label
                clusterRows.forEachIndexed { i, row ->
                    val y = yOf(i)
                    drawLine(
                        color = gridColor.copy(alpha = 0.24f),
                        start = Offset(padLeftPx, y),
                        end = Offset(size.width - padRightPx, y),
                        strokeWidth = 0.8.dp.toPx(),
                    )
                    drawLine(
                        color = onSurfaceVariant.copy(alpha = 0.50f),
                        start = Offset(padLeftPx - 3.dp.toPx(), y),
                        end = Offset(padLeftPx, y),
                        strokeWidth = 0.9.dp.toPx(),
                    )
                    val paint = if (i == safeIndex) yLabelPaintActive else yLabelPaintNormal
                    val mhzLabel = (row.freqKhz / 1000.0).roundToInt().toString()
                    drawContext.canvas.nativeCanvas.drawText(
                        mhzLabel,
                        padLeftPx - 6.dp.toPx(),
                        y + paint.textSize * 0.35f,
                        paint,
                    )
                }

                // Draw mode-specific bands & smooth fitted curves
                when (effectiveMode) {
                    CpuCurveMode.VF, CpuCurveMode.LIMITS -> {
                        if (effectiveMode == CpuCurveMode.LIMITS &&
                            series.fitFloor.size >= 2 &&
                            series.fitCeil.size == series.fitFloor.size
                        ) {
                            val floorPts = series.fitFloor.map { (i, v) -> Offset(xOf(v), yOf(i)) }
                            val ceilPts = series.fitCeil.map { (i, v) -> Offset(xOf(v), yOf(i)) }
                            drawSmoothBandBetween(ceilPts, floorPts, limitColor.copy(alpha = 0.11f))
                            val limitDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                            drawSmoothCurvePath(floorPts, limitColor.copy(alpha = 0.45f), 1.2f, limitDash)
                            drawSmoothCurvePath(ceilPts, limitColor.copy(alpha = 0.45f), 1.2f, limitDash)
                        }

                        val baseFitPts = series.fitBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                        val curFitPts = series.fitCur.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                        val baseRealPts = series.rawBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                        val curRealPts = series.rawCur.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }

                        val baseByIdx = baseFitPts.toMap()
                        val curByIdx = curFitPts.toMap()
                        val shared = clusterRows.indices.filter { it in baseByIdx && it in curByIdx }
                        if (shared.size >= 2) {
                            drawSmoothBandBetween(
                                firstCurve = shared.map { baseByIdx.getValue(it) },
                                secondCurve = shared.map { curByIdx.getValue(it) },
                                color = activeColor.copy(alpha = 0.15f),
                            )
                        }

                        // Active horizontal crosshair
                        val guideY = yOf(safeIndex)
                        drawLine(
                            color = onSurfaceVariant.copy(alpha = 0.65f),
                            start = Offset(padLeftPx, guideY),
                            end = Offset(size.width - padRightPx, guideY),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                        )

                        drawSmoothCurvePath(baseFitPts.map { it.second }, baselineColor, 2.0f)
                        drawSmoothCurvePath(curFitPts.map { it.second }, activeColor, 2.4f)

                        for ((idx, pt) in baseRealPts) {
                            if (idx == safeIndex) continue
                            val r = 1.8.dp.toPx()
                            drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.7.dp.toPx(), center = pt)
                            drawCircle(color = baselineColor.copy(alpha = 0.58f), radius = r, center = pt)
                        }
                        for ((idx, pt) in curRealPts) {
                            if (idx == safeIndex) continue
                            val r = 1.9.dp.toPx()
                            drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.7.dp.toPx(), center = pt)
                            drawCircle(color = activeColor.copy(alpha = 0.64f), radius = r, center = pt)
                        }
                        baseRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                            val r = 4.0.dp.toPx()
                            drawCircle(color = surfaceColor, radius = r + 1.3.dp.toPx(), center = pt)
                            drawCircle(color = baselineColor, radius = r, center = pt)
                        }
                        curRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                            val r = 4.6.dp.toPx()
                            drawCircle(color = surfaceColor, radius = r + 1.3.dp.toPx(), center = pt)
                            drawCircle(color = activeColor, radius = r, center = pt)
                        }
                        if (liveActiveMv != null && liveRowIndex != null) {
                            val livePt = Offset(xOf(liveActiveMv.toFloat()), yOf(liveRowIndex))
                            curRealPts.firstOrNull { it.first == liveRowIndex }?.second?.let { planPt ->
                                drawLine(
                                    color = liveMarkerColor.copy(alpha = 0.7f),
                                    start = livePt,
                                    end = planPt,
                                    strokeWidth = 1.6.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())),
                                )
                            }
                            val outerR = 7.5.dp.toPx()
                            val innerR = 4.2.dp.toPx()
                            drawCircle(color = liveMarkerColor.copy(alpha = 0.24f), radius = outerR, center = livePt)
                            drawCircle(color = surfaceColor, radius = innerR + 1.4.dp.toPx(), center = livePt)
                            drawCircle(color = liveMarkerColor, radius = innerR, center = livePt)
                        }
                    }

                    CpuCurveMode.DELTA -> {
                        val zeroX = xOf(0f)
                        val deltaFitPts = series.fitDelta.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                        val deltaRealPts = series.rawDelta.map { (i, v) -> Triple(i, v, Offset(xOf(v), yOf(i))) }

                        if (deltaFitPts.size >= 2) {
                            val zeroCurve = deltaFitPts.map { (i, _) -> Offset(zeroX, yOf(i)) }
                            val avgDelta = series.rawDelta.map { it.second }.average()
                            val bandTint = if (avgDelta <= 0.0) activeColor else warnAccent
                            drawSmoothBandBetween(
                                firstCurve = zeroCurve,
                                secondCurve = deltaFitPts.map { it.second },
                                color = bandTint.copy(alpha = 0.15f),
                            )
                        }

                        // Vertical 0 mV baseline reference
                        drawLine(
                            color = baselineColor.copy(alpha = 0.85f),
                            start = Offset(zeroX, padTopPx),
                            end = Offset(zeroX, axisY),
                            strokeWidth = 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())),
                        )

                        // Active horizontal crosshair
                        val guideY = yOf(safeIndex)
                        drawLine(
                            color = onSurfaceVariant.copy(alpha = 0.65f),
                            start = Offset(padLeftPx, guideY),
                            end = Offset(size.width - padRightPx, guideY),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                        )

                        drawSmoothCurvePath(deltaFitPts.map { it.second }, activeColor, 2.4f)

                        for ((idx, dv, pt) in deltaRealPts) {
                            if (idx == safeIndex) continue
                            val r = 2.0.dp.toPx()
                            val dotColor = if (dv > 0f) warnAccent else activeColor
                            drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.7.dp.toPx(), center = pt)
                            drawCircle(color = dotColor.copy(alpha = 0.70f), radius = r, center = pt)
                        }
                        deltaRealPts.firstOrNull { it.first == safeIndex }?.let { (_, dv, pt) ->
                            val r = 4.6.dp.toPx()
                            val dotColor = if (dv > 0f) warnAccent else activeColor
                            drawCircle(color = surfaceColor, radius = r + 1.3.dp.toPx(), center = pt)
                            drawCircle(color = dotColor, radius = r, center = pt)
                        }
                    }
                }
            }

            val caption = when (effectiveMode) {
                CpuCurveMode.VF -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：电压 mV，越靠左电压越低）"
                CpuCurveMode.DELTA -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：基线差值 ΔmV，越靠左降压越深）"
                CpuCurveMode.LIMITS -> "含 pdp 固件硬件限位 [floor, ceil] · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：电压 mV）"
            }
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CpuStressCard(
    state: VoltSetUiState,
    hasQpt: Boolean,
    onStart: (CpuStressMode, Int) -> Unit,
    onStop: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    var mode by rememberSaveable { mutableStateOf(CpuStressMode.ALL_CORES) }
    var seconds by rememberSaveable { mutableIntStateOf(30) }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (state.cpuStressRunning) 1.5.dp else 1.dp,
            color = if (state.cpuStressRunning) MaterialTheme.colorScheme.primary else semantic.subtleBorder,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "CPU 稳定性压测",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (hasQpt) {
                            "${mode.summary}（压测时自动联动 QPT 记录均功耗）"
                        } else {
                            mode.summary
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (state.cpuStressRunning) {
                    OutlinedButton(onClick = onStop) { Text("停止压测") }
                } else {
                    Button(
                        onClick = { onStart(mode, seconds) },
                        enabled = !state.busy,
                    ) { Text("开始压测") }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (option in CpuStressMode.entries) {
                    FilterChip(
                        selected = mode == option,
                        onClick = { mode = option },
                        enabled = !state.cpuStressRunning,
                        label = { Text(option.label) },
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (duration in listOf(15, 30, 60, 120)) {
                    FilterChip(
                        selected = seconds == duration,
                        onClick = { seconds = duration },
                        enabled = !state.cpuStressRunning,
                        label = { Text("${duration} 秒") },
                    )
                }
            }

            state.cpuStressStats?.let { stats ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${stats.mode.label} · ${stats.elapsedSeconds}s / ${stats.threads} 线程 · 校验 ${stats.verifiedBlocks} 块 (${String.format(Locale.US, "%.2f", stats.opsPerSec / 1_000_000.0)} M ops/s)",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontWeight = FontWeight.Medium,
                        )
                        val qptLine = buildList {
                            state.cpuStressAvgPowerMw?.let { add("CPU 均功耗 ${it.roundToInt()} mW") }
                            if ((state.cpuStressAvgCpu0Mhz ?: 0) > 0 || (state.cpuStressAvgCpu1Mhz ?: 0) > 0) {
                                add("均频 ${state.cpuStressAvgCpu0Mhz ?: 0}/${state.cpuStressAvgCpu1Mhz ?: 0} MHz")
                            }
                            if (state.cpuStressRunning && state.liveVoltages != null) {
                                val v0 = cpuRailVoltageLabel(state.liveVoltages.apc0)
                                val v1 = cpuRailVoltageLabel(state.liveVoltages.apc1)
                                add("APC0 $v0 / APC1 $v1")
                            }
                        }.joinToString(" · ")
                        if (qptLine.isNotEmpty()) {
                            Text(
                                text = qptLine,
                                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                color = semantic.goodAccent,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            state.cpuStressMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if ("不一致" in msg || "失败" in msg) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

private fun formatMw(value: Double?): String =
    value?.let { "${it.roundToInt()} mW" } ?: "-- mW"
