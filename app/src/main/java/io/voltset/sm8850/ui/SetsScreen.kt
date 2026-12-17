package io.voltset.sm8850.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.R
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.AdjustMode
import io.voltset.sm8850.core.CdtState
import io.voltset.sm8850.core.ClusterSetEstimate
import io.voltset.sm8850.core.ClusterSetSummary
import io.voltset.sm8850.core.ClusterVoltageStats
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.ScmiPlanParser
import io.voltset.sm8850.core.SetDeviceEstimate
import io.voltset.sm8850.core.SetProfileTag
import io.voltset.sm8850.core.VoltageSetProfile

@Composable
internal fun SetsScreen(
    state: VoltSetUiState,
    snapshot: DeviceSnapshot,
    onApplySet: (VoltageSetProfile) -> Unit,
    onResetDefault: () -> Unit,
    onReboot: () -> Unit,
    onToggleExpanded: (Int) -> Unit,
    onUpdateAutoRestore: (Boolean, Int?, Boolean) -> Unit,
    onOpenCompatTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sets = snapshot.pdpCdb?.sets.orEmpty()
    val switchReference = snapshot.setSwitchReference()
    val pdp0Measured = remember(snapshot.voltageDiffRows) {
        ScmiPlanParser.summarizeByCluster(snapshot.voltageDiffRows, 0)
    }
    val pdp1Measured = remember(snapshot.voltageDiffRows) {
        ScmiPlanParser.summarizeByCluster(snapshot.voltageDiffRows, 1)
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "hero") {
            StatusHeroCard(
                snapshot = snapshot,
                pdp0Measured = pdp0Measured,
                pdp1Measured = pdp1Measured,
                controlsEnabled = state.controlsEnabled,
                onResetDefault = onResetDefault,
                onReboot = onReboot,
                onRevertBootSet = {
                    snapshot.activeBootSet?.let(onApplySet)
                },
            )
        }

        if (snapshot.cdtStatus.key7Enabled || snapshot.cdtStatus.state == CdtState.CORRUPT) {
            item(key = "cdt_warn") {
                CdtWarningBanner(cdt = snapshot.cdtStatus)
            }
        }

        item(key = "compat_strip") {
            CompatibilitySummaryStrip(
                report = snapshot.compatibility,
                onClick = onOpenCompatTab,
            )
        }

        if (snapshot.systemProbe.isAbnormalBoot || snapshot.systemProbe.hasPstoreCrash) {
            item(key = "boot_health_warn") {
                val reason = snapshot.systemProbe.bootReason
                val pstore = snapshot.systemProbe.pstoreCrash
                val body = buildString {
                    if (reason != null) append("上次启动原因：$reason")
                    if (pstore != null) {
                        if (isNotEmpty()) append('\n')
                        append("崩溃残留日志：$pstore")
                    }
                    if (isNotEmpty()) append('\n')
                    append("若刚切换较高降压档位，建议立即测试稳定性或暂退回 Set 1 / 温和档位。")
                }
                WarningBannerCard(
                    title = "检测到异常重启或内核崩溃线索",
                    body = body,
                )
            }
        }

        val autoRestore = state.autoRestore
        if (autoRestore != null) {
            item(key = "auto_restore") {
                AutoRestoreCard(
                    snapshot = snapshot,
                    autoRestore = autoRestore,
                    controlsEnabled = state.controlsEnabled,
                    onUpdateAutoRestore = onUpdateAutoRestore,
                )
            }
        }

        val cdbOverride = snapshot.pdpCdb?.overrideSetId
        if (cdbOverride != null && cdbOverride != 0) {
            item(key = "cdb_override_warn") {
                WarningBannerCard(
                    title = "固件 pdp_cdb 已强制锁定 Set $cdbOverride",
                    body = "检测到 OEM_VOLTAGE_ADJUSTMENTS_SET_OVERRIDE = $cdbOverride（非 0），固件会优先使用该档位而非 SDAM 0x7151。",
                )
            }
        }

        if (!snapshot.adjAvailable) {
            item(key = "adj_unavailable") {
                WarningBannerCard(
                    title = "未检测到 qcom_voltage_adj 内核接口",
                    body = snapshot.adjError ?: "当前内核 debugfs 未暴露 qcom_voltage_adj，仅可查看 pdp_cdb 与 SCMI 只读信息。",
                )
            }
        }

        if (snapshot.pdpCdbError != null) {
            item(key = "pdp_cdb_err") {
                WarningBannerCard(
                    title = "pdp_cdb 分区解析异常",
                    body = snapshot.pdpCdbError,
                )
            }
        } else if (sets.isNotEmpty()) {
            item(key = "section_header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 2.dp, top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "OEM 预设档位 (${sets.size} 组)",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "选择只影响下次开机；SDAM 读回不是生效确认。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(sets, key = { it.setId }) { profile ->
                val isRunningSet = profile.setId == snapshot.bootCpussIndex
                VoltageSetCard(
                    profile = profile,
                    bootLabel = snapshot.bootSet.displayBootLabel().takeIf { isRunningSet },
                    bootVerified = snapshot.bootSet.powerRecordSetIndex == profile.setId,
                    isSdamTarget = snapshot.sdamCpussIndex == profile.setId,
                    isPending = snapshot.pendingSetIndex == profile.setId,
                    measuredPdp0 = pdp0Measured.takeIf { isRunningSet && it.minDeltaMv != null && it.maxDeltaMv != null },
                    measuredPdp1 = pdp1Measured.takeIf { isRunningSet && it.minDeltaMv != null && it.maxDeltaMv != null },
                    estimate = snapshot.setEstimates[profile.setId],
                    switchReference = switchReference,
                    canApply = state.controlsEnabled && snapshot.canSelectSet(profile.setId),
                    expanded = profile.setId in state.expandedSetIds,
                    onToggleExpand = { onToggleExpanded(profile.setId) },
                    onApply = { onApplySet(profile) },
                )
            }
        }

    }
}

@Composable
private fun VoltageSetCard(
    profile: VoltageSetProfile,
    bootLabel: String?,
    bootVerified: Boolean,
    isSdamTarget: Boolean,
    isPending: Boolean,
    measuredPdp0: ClusterVoltageStats?,
    measuredPdp1: ClusterVoltageStats?,
    estimate: SetDeviceEstimate?,
    switchReference: SetSwitchReference?,
    canApply: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onApply: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val highlighted = bootLabel != null || isPending
    val borderColor = when {
        isPending -> semantic.warnBorder
        highlighted -> MaterialTheme.colorScheme.primary
        else -> semantic.subtleBorder
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(if (highlighted) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Set ${profile.setId}",
                    style = MaterialTheme.typography.titleLarge.merge(TabularStyle),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                SetTagChip(profile = profile)
                if (profile.isAggressive) {
                    InstrumentTag("激进", tone = InstrumentTone.DANGER, icon = R.drawable.ic_warning)
                }
            }
            if (bootLabel != null || isSdamTarget || isPending) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (bootLabel != null) {
                        InstrumentTag("本次开机 · $bootLabel", tone = if (bootVerified) InstrumentTone.GOOD else InstrumentTone.ACCENT)
                    }
                    if (isSdamTarget) InstrumentTag("SDAM 读回")
                    if (isPending) InstrumentTag("待重启核对", tone = InstrumentTone.WARNING, icon = R.drawable.ic_restart)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ClusterSummaryBox(
                    title = "小核 PDP0 (CPU0–5)",
                    summary = profile.clus0,
                    measured = measuredPdp0,
                    estimate = estimate?.clus0,
                    modifier = Modifier.weight(1f),
                )
                ClusterSummaryBox(
                    title = "大核 PDP1 (CPU6–7)",
                    summary = profile.clus1,
                    measured = measuredPdp1,
                    estimate = estimate?.clus1,
                    modifier = Modifier.weight(1f),
                )
            }

            val limited0 = estimate?.clus0?.bins.orEmpty().count { it.deltaMv != it.cdbOffsetMv || it.atStockCeiling }
            val limited1 = estimate?.clus1?.bins.orEmpty().count { it.deltaMv != it.cdbOffsetMv || it.atStockCeiling }
            val hasDetails = profile.clus0.entries.isNotEmpty() || profile.clus1.entries.isNotEmpty() ||
                profile.clus0.allCxMv != 0 || profile.clus1.allCxMv != 0 ||
                profile.clus0.allMxMv != 0 || profile.clus1.allMxMv != 0 ||
                limited0 > 0 || limited1 > 0 ||
                (estimate != null && switchReference != null && estimate.setId != switchReference.estimate.setId)

            if (hasDetails) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onToggleExpand)
                        .heightIn(min = 48.dp)
                        .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val totalPoints = profile.clus0.entries.size + profile.clus1.entries.size
                    val totalLimited = limited0 + limited1
                    val label = buildList {
                        if (totalPoints > 0) add("分频规则 $totalPoints 条") else add("规则明细")
                        if (totalLimited > 0) add("受限频点 $totalLimited 个")
                    }.joinToString(" · ")
                    Text(
                        text = "查看 pdp_cdb $label",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Icon(
                        painter = painterResource(
                            if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                AnimatedVisibility(visible = expanded) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        HorizontalDivider(color = semantic.subtleBorder)
                        SetSwitchPreview(estimate, switchReference)
                        ClusterDetailBlock("小核 PDP0 明细", profile.clus0, estimate?.clus0)
                        ClusterDetailBlock("大核 PDP1 明细", profile.clus1, estimate?.clus1)
                    }
                }
            }

            if (!isSdamTarget) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onApply, enabled = canApply, shape = RoundedCornerShape(10.dp)) {
                        Text("设为下次开机")
                    }
                }
            }
        }
    }
}

@Composable
private fun SetTagChip(profile: VoltageSetProfile) {
    val semantic = LocalVoltSetColors.current
    val (label, bg, fg) = when (profile.tag) {
        SetProfileTag.DEFAULT -> Triple(
            "原厂默认",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SetProfileTag.UNIFORM -> Triple(
            "全频均匀",
            semantic.goodContainer,
            semantic.onGoodContainer,
        )
        SetProfileTag.CURVE -> Triple(
            "分频曲线",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
    StatusMiniChip(text = label, container = bg, content = fg)
}

@Composable
internal fun StatusMiniChip(
    text: String,
    container: Color,
    content: Color,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(container)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = content,
        )
    }
}

@Composable
private fun ClusterSummaryBox(
    title: String,
    summary: ClusterSetSummary,
    measured: ClusterVoltageStats?,
    estimate: ClusterSetEstimate?,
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
            when {
                measured != null && measured.minDeltaMv != null && measured.maxDeltaMv != null -> {
                    Text(
                        text = "实测  ${formatRange(measured.minDeltaMv, measured.maxDeltaMv)}",
                        style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = if (measured.minDeltaMv < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "表定 CX ${formatRange(summary.minCxMv, summary.maxCxMv)} · MX ${formatRange(summary.minMxMv, summary.maxMxMv)}",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "降压 ${measured.loweredBins}/${measured.totalBins} 档",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                estimate != null -> {
                    val prefix = if (estimate.hasRoundingVariance || estimate.ceilingRiskBins > 0) "预计约" else "预计"
                    Text(
                        text = "$prefix  ${formatRange(estimate.minDeltaMv, estimate.maxDeltaMv)}",
                        style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = if (estimate.minDeltaMv < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "表定 CX ${formatRange(summary.minCxMv, summary.maxCxMv)} · MX ${formatRange(summary.minMxMv, summary.maxMxMv)}",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatEstimateMicroNote(estimate),
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    Text(
                        text = "表定 CX  ${formatRange(summary.minCxMv, summary.maxCxMv)}",
                        style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = if (summary.minCxMv < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "表定 MX  ${formatRange(summary.minMxMv, summary.maxMxMv)}",
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal fun formatEstimateMicroNote(estimate: ClusterSetEstimate): String {
    val hasRoundingLoss = estimate.bins.any {
        !it.clampedByFloor && !it.clampedByMonotonicity && it.deltaMv != it.cdbOffsetMv
    }
    val notes = buildList {
        if (estimate.loweredBins in 1 until estimate.totalBins) {
            add("降压 ${estimate.loweredBins}/${estimate.totalBins} 档")
        }
        if (estimate.floorClampedBins > 0) add("${estimate.floorClampedBins} 档触及下限")
        if (estimate.monotonicityClampedBins > 0) add("${estimate.monotonicityClampedBins} 档受单调限位")
        if (estimate.ceilingRiskBins > 0) add("${estimate.ceilingRiskBins} 档原厂顶上限")
    }
    return when {
        notes.isNotEmpty() -> notes.joinToString(" · ")
        estimate.loweredBins == estimate.totalBins && !hasRoundingLoss -> "全 ${estimate.totalBins} 档按表定生效"
        estimate.loweredBins == estimate.totalBins -> "全 ${estimate.totalBins} 档降压 · 4mV 步进收敛"
        estimate.bins.any { it.cdbOffsetMv < 0 } -> "降压 0/${estimate.totalBins} 档 · 4mV 步进收敛"
        estimate.maxDeltaMv > 0 -> "无降压频点（共 ${estimate.totalBins} 档）"
        else -> "保持原厂（共 ${estimate.totalBins} 档）"
    }
}

private fun formatConstraintReason(bin: io.voltset.sm8850.core.BinVoltageEstimate): String {
    val reasons = buildList {
        if (bin.clampedByFloor) add("触及下限 ${bin.floorMv}")
        if (bin.clampedByMonotonicity) add("单调限位")
        if (bin.atStockCeiling) add("原厂顶上限 ${bin.ceilMv}")
        if (!bin.clampedByFloor && !bin.clampedByMonotonicity && bin.cdbOffsetMv % 4 != 0 && bin.deltaMv != bin.cdbOffsetMv) {
            add("4mV 对齐")
        }
    }
    return if (reasons.isNotEmpty()) reasons.joinToString("·") else "步进收敛"
}

@Composable
private fun ClusterDetailBlock(
    title: String,
    summary: ClusterSetSummary,
    estimate: ClusterSetEstimate?,
) {
    val semantic = LocalVoltSetColors.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "全局基底 ALL",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "CX ${formatSignedMv(summary.allCxMv)}  /  MX ${formatSignedMv(summary.allMxMv)}",
                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                fontWeight = FontWeight.SemiBold,
            )
        }

        for (entry in summary.entries) {
            val targetLabel = when (entry.mode) {
                AdjustMode.FREQ -> formatFreqMhz(entry.value)
                AdjustMode.PSTATE -> "P-State #${entry.value}"
                else -> "#${entry.value}"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = targetLabel,
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.width(105.dp),
                )
                Text(
                    text = "叠加 ${formatSignedMv(entry.rawDeltaCxMv)} / ${formatSignedMv(entry.rawDeltaMxMv)}",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "合计 CX ${formatSignedMv(entry.effectiveCxMv)} · MX ${formatSignedMv(entry.effectiveMxMv)}",
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    fontWeight = FontWeight.Medium,
                    color = if (entry.effectiveCxMv < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        val limitedBins = estimate?.bins.orEmpty().filter {
            it.deltaMv != it.cdbOffsetMv || it.atStockCeiling
        }
        if (limitedBins.isNotEmpty()) {
            Text(
                text = "本机受限频点预览 (${limitedBins.size} 档)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            for (bin in limitedBins) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatFreqMhz(bin.freqKhz),
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(92.dp),
                    )
                    Text(
                        text = "${bin.baselineMv}→${bin.estimatedMv} (${formatSignedMv(bin.deltaMv)})",
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        color = if (bin.deltaMv < 0) semantic.goodAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatConstraintReason(bin),
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = semantic.onWarnContainer,
                    )
                }
            }
        }
    }
}

internal fun formatSignedMv(mv: Int): String = when {
    mv > 0 -> "+$mv mV"
    mv < 0 -> "$mv mV"
    else -> "0 mV"
}

internal fun formatRange(minMv: Int, maxMv: Int): String =
    if (minMv == maxMv) {
        formatSignedMv(minMv)
    } else {
        val minStr = if (minMv > 0) "+$minMv" else "$minMv"
        "$minStr ~ ${formatSignedMv(maxMv)}"
    }

internal fun formatFreqMhz(freqKhz: Long): String {
    val whole = freqKhz / 1000L
    val tenths = ((freqKhz % 1000L) / 100L)
    return if (tenths == 0L) "$whole MHz" else "$whole.$tenths MHz"
}
