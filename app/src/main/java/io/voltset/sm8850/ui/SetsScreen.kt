package io.voltset.sm8850.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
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
import io.voltset.sm8850.core.AutoRestoreSnapshot
import io.voltset.sm8850.core.BaselineSource
import io.voltset.sm8850.core.BootSetStatus
import io.voltset.sm8850.core.CdtState
import io.voltset.sm8850.core.CdtStatus
import io.voltset.sm8850.core.ClusterSetEstimate
import io.voltset.sm8850.core.ClusterSetSummary
import io.voltset.sm8850.core.ClusterVoltageStats
import io.voltset.sm8850.core.CompatibilityLevel
import io.voltset.sm8850.core.CompatibilityReport
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.ScmiPlanParser
import io.voltset.sm8850.core.SetDeviceEstimate
import io.voltset.sm8850.core.SetProfileTag
import io.voltset.sm8850.core.VoltageSetProfile
import java.util.Locale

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
private fun CompatibilitySummaryStrip(
    report: CompatibilityReport,
    onClick: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val (bg, fg, border, iconRes) = when (report.level) {
        CompatibilityLevel.COMPATIBLE -> Quad(
            semantic.goodContainer,
            semantic.onGoodContainer,
            semantic.goodAccent.copy(alpha = 0.35f),
            R.drawable.ic_shield_check,
        )
        CompatibilityLevel.PARTIAL -> Quad(
            semantic.warnContainer,
            semantic.onWarnContainer,
            semantic.warnBorder,
            R.drawable.ic_warning,
        )
        CompatibilityLevel.UNSUPPORTED -> Quad(
            semantic.dangerContainer,
            semantic.onDangerContainer,
            semantic.dangerAccent.copy(alpha = 0.45f),
            R.drawable.ic_warning,
        )
    }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = bg),
        border = BorderStroke(1.dp, border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(18.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "设备兼容性：${report.headline}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                    )
                    Text(
                        text = report.subheadline,
                        style = MaterialTheme.typography.labelSmall,
                        color = fg.copy(alpha = 0.9f),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "详情",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = fg,
            )
        }
    }
}

@Composable
private fun StatusHeroCard(
    snapshot: DeviceSnapshot,
    pdp0Measured: ClusterVoltageStats,
    pdp1Measured: ClusterVoltageStats,
    controlsEnabled: Boolean,
    onResetDefault: () -> Unit,
    onReboot: () -> Unit,
    onRevertBootSet: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val boot = snapshot.bootSet
    val bootIndex = boot.runningIndex
    val liveIndex = snapshot.sdamCpussIndex
    val pendingIndex = snapshot.pendingSetIndex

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
            BootStateReadout(
                boot = boot,
                readback = liveIndex,
                global = snapshot.sdamGlobalIndex,
                registerHex = snapshot.reg7151Hex,
                cdt = snapshot.cdtStatus,
            )

            if (boot.scmiAmbiguousAcrossDriftModels) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "SCMI 曲线无法唯一确认开机档位。仅凭此结果，无需重启。",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            val previous = boot.previousTargetIndex
            val firstRead = boot.firstSdamIndex
            if (snapshot.sdamResetAfterBoot && bootIndex != null) {
                val liveLabel = if (liveIndex == 0) "索引 0" else "Set $liveIndex"
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Set $bootIndex 降压已生效，但 SDAM2 已被重置",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "本次开机 SCMI 实测已按 Set $bootIndex 运行，但 SDAM2 当前读回为 $liveLabel；直接再次重启会掉档。建议补写并开启下方「开机自动补写」。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (snapshot.activeBootSet != null) {
                            Button(
                                onClick = onRevertBootSet,
                                enabled = controlsEnabled && snapshot.canSelectSet(bootIndex),
                            ) {
                                Text("立即补写 Set $bootIndex（防掉档）")
                            }
                        }
                    }
                }
            } else if (boot.sdamUnappliedByFirmware) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "注意：SDAM 读回 Set ${boot.firstSdamIndex}，但 SCMI 实测电压与原厂 Set 1 一致，本机固件可能未应用 SDAM 档位。",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else if (previous != null && firstRead != null) {
                if (boot.rebootReadbackMismatch) {
                    val observed = if (firstRead == 0) "索引 0" else "Set $firstRead"
                    if (boot.inferredFromScmi && bootIndex != null && bootIndex in 2..7 && liveIndex == bootIndex) {
                        Text(
                            text = "SCMI 实测 Set $bootIndex 已生效 · SDAM2 已补写保持 Set $liveIndex",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.onGoodContainer,
                        )
                    } else {
                        val msg = if (boot.inferredFromScmi && bootIndex == 1) {
                            "重启后已掉档：上次写入 Set $previous，本次开机 SDAM（$observed）与 SCMI 实测均回落至 Set 1。可开启下方「开机自动补写」防掉档。"
                        } else {
                            "重启后读回不一致。上次写入 Set $previous，本次首次读回 $observed。若有原厂基线，将通过 SCMI 实测核对实际生效档位。"
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = semantic.warnContainer,
                            contentColor = semantic.onWarnContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = msg,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                } else {
                    Text(
                        text = if (boot.stockResetToZeroAfterSet1) {
                            "重启后 SDAM 归零（索引 0，默认 Set 1），与上次还原 Set 1 一致"
                        } else {
                            "重启后 SDAM 读回与上次写入一致 · Set $firstRead"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.onGoodContainer,
                    )
                }
            }

            if (pdp0Measured.minDeltaMv != null || pdp1Measured.minDeltaMv != null) {
                val hasLowered = pdp0Measured.loweredBins > 0 || pdp1Measured.loweredBins > 0
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (hasLowered) semantic.goodContainer.copy(alpha = 0.65f) else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (hasLowered) semantic.onGoodContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "本机实测 SCMI 降幅",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        pdp0Measured.minDeltaMv?.let { min0 ->
                            val max0 = pdp0Measured.maxDeltaMv ?: min0
                            Text(
                                text = "小核 PDP0：${formatRange(min0, max0)}（降压 ${pdp0Measured.loweredBins}/${pdp0Measured.totalBins} 档）",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            )
                        }
                        pdp1Measured.minDeltaMv?.let { min1 ->
                            val max1 = pdp1Measured.maxDeltaMv ?: min1
                            Text(
                                text = "大核 PDP1：${formatRange(min1, max1)}（降压 ${pdp1Measured.loweredBins}/${pdp1Measured.totalBins} 档）",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            )
                        }
                    }
                }
            } else if (snapshot.baselineSource == BaselineSource.NONE && snapshot.scmiError == null) {
                if (boot.firstSdamIndex == 0 && boot.previousTargetIndex == null && !snapshot.overrideLockedByFirmware) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "检测到出厂默认索引 0：点击下方「还原默认 Set 1」并重启一次，即可自动采集原厂基线，后续每次开机都将支持 SCMI 实测核对。",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                } else {
                    Text(
                        text = "切回 Set 1 重启后自动采集原厂基线，首页即可按本机体质显示各档预计/实测降幅。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (pendingIndex != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        InstrumentTag("待重启核对", tone = InstrumentTone.WARNING, icon = R.drawable.ic_restart)
                        Text(
                            "下次开机目标 · Set $pendingIndex",
                            style = MaterialTheme.typography.titleMedium.merge(TabularStyle),
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            "已读回目标档，尚未确认本次电压已切换。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onReboot, enabled = controlsEnabled) {
                                Icon(painterResource(R.drawable.ic_restart), null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("立即重启")
                            }
                            if (bootIndex != null && snapshot.activeBootSet != null) {
                                OutlinedButton(
                                    onClick = onRevertBootSet,
                                    enabled = controlsEnabled && snapshot.canSelectSet(bootIndex),
                                ) {
                                    Text("撤回至 Set $bootIndex")
                                }
                            }
                        }
                    }
                }
            }

            if (snapshot.needsStockRestage && !snapshot.sdamResetAfterBoot) {
                Text(
                    "SDAM 已读回 Set 1，但 SCMI 更符合降压档；不能确认电压已恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (liveIndex != null && (liveIndex != 1 || snapshot.needsStockRestage) && !snapshot.overrideLockedByFirmware) {
                OutlinedButton(
                    onClick = onResetDefault,
                    enabled = controlsEnabled && snapshot.canSelectSet(1),
                ) {
                    Icon(painterResource(R.drawable.ic_restore), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (snapshot.needsStockRestage) "重新写入默认 Set 1" else "还原默认 Set 1")
                }
            }
        }
    }
}

/** Presentation only: never substitutes a new running index for the firmware model. */
internal fun BootSetStatus.displayBootLabel(): String = when {
    firmwareIndex != null -> "固件锁定"
    scmiAmbiguousAcrossDriftModels -> "SCMI 无法唯一核对"
    powerRecordSetIndex != null -> "SCMI 已核对"
    inferredFromScmi -> "SCMI 结合提示推定"
    scmiInferredIndex != null && runningIndex != null && scmiInferredIndex != runningIndex ->
        "首次 SDAM 读回与 SCMI 不一致"
    stockResetToZeroAfterSet1 -> "还原 Set 1 后默认档"
    runningIndex != null -> "首次 SDAM 读回推定"
    firstSdamIndex == 0 && previousTargetIndex == null -> "SDAM 初始索引 0"
    else -> "缺少开机档位证据"
}

@Composable
internal fun BootStateReadout(
    boot: BootSetStatus,
    readback: Int?,
    global: Int?,
    registerHex: String?,
    cdt: CdtStatus,
) {
    val scheme = MaterialTheme.colorScheme
    val evidenceTone = when {
        boot.firmwareIndex != null -> InstrumentTone.ACCENT
        boot.powerRecordSetIndex != null -> InstrumentTone.GOOD
        boot.runningIndex != null && boot.scmiInferredIndex == null && !boot.scmiAmbiguousAcrossDriftModels ->
            InstrumentTone.NEUTRAL
        else -> InstrumentTone.WARNING
    }
    val readbackValue = when (readback) {
        null -> "未读到"
        0 -> "索引 0"
        else -> "Set $readback"
    }
    val hex = registerHex?.uppercase(Locale.US)?.let { "0x$it" } ?: "—"

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "开机档位",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            CdtBadgeChip(cdt)
        }
        val glassShape = RoundedCornerShape(13.dp)
        Surface(
            modifier = Modifier.fillMaxWidth().instrumentGlass(LocalInstrumentGlass.current.bootReadout, glassShape),
            shape = glassShape,
            color = Color.Transparent,
            contentColor = scheme.onPrimaryContainer,
        ) {
            BoxWithConstraints(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                val stack = maxWidth < 252.dp || LocalDensity.current.fontScale >= 1.3f
                val value: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本次开机", style = MaterialTheme.typography.labelMedium)
                        Text(boot.runningIndex?.let { "Set $it" } ?: "待确认",
                            style = MaterialTheme.typography.displaySmall.merge(TabularStyle))
                    }
                }
                val evidence: @Composable (Modifier) -> Unit = { modifier ->
                    InstrumentTag(
                        boot.displayBootLabel(),
                        tone = evidenceTone,
                        icon = when (evidenceTone) {
                            InstrumentTone.GOOD -> R.drawable.ic_shield_check
                            InstrumentTone.WARNING -> R.drawable.ic_warning
                            else -> null
                        },
                        modifier = modifier,
                    )
                }
                if (stack) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        value()
                        evidence(Modifier)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(Modifier.weight(1f)) { value() }
                        evidence(Modifier.weight(1f, fill = false).padding(bottom = 3.dp))
                    }
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = scheme.surfaceVariant,
            contentColor = scheme.onSurfaceVariant,
        ) {
            FlowRow(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SDAM 当前读回", style = MaterialTheme.typography.labelMedium)
                Text(readbackValue, style = MaterialTheme.typography.titleSmall.merge(TabularStyle), color = scheme.onSurface)
                Text("Global ${global ?: "—"} · $hex", style = MaterialTheme.typography.bodySmall.merge(TabularStyle))
            }
        }
    }
}

@Composable
private fun CdtBadgeChip(cdtStatus: CdtStatus) {
    val (label, tone, icon) = when {
        cdtStatus.key7Enabled -> Triple("CDT Key 7 已启用", InstrumentTone.DANGER, R.drawable.ic_warning)
        cdtStatus.state == CdtState.CORRUPT -> Triple("CDT 异常", InstrumentTone.DANGER, R.drawable.ic_warning)
        cdtStatus.state == CdtState.EMPTY || cdtStatus.state == CdtState.STOCK ->
            Triple("CDT Key 7 未开启", InstrumentTone.GOOD, R.drawable.ic_shield_check)
        else -> Triple("CDT 未知", InstrumentTone.NEUTRAL, R.drawable.ic_warning)
    }
    InstrumentTag(label, tone = tone, icon = icon)
}

@Composable
private fun CdtWarningBanner(cdt: CdtStatus) {
    val semantic = LocalVoltSetColors.current
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = semantic.dangerContainer),
        border = BorderStroke(1.dp, semantic.dangerAccent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = semantic.onDangerContainer,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (cdt.key7Enabled) "警告：CDT Key 7（SLT+ACD）当前已开启！" else "警告：CDT 分区状态异常",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = semantic.onDangerContainer,
                )
                Text(
                    text = if (cdt.key7Enabled) {
                        "${cdt.detail}\n固件实测证明 CDT SLT 会与 OEM Set 降压互相叠加（同一频率双重降压），叠加激进档位极易无法开机。切换更高 Set 前建议先恢复原厂 CDT。"
                    } else {
                        cdt.detail
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.onDangerContainer,
                )
            }
        }
    }
}

@Composable
private fun WarningBannerCard(
    title: String,
    body: String,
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
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = semantic.onWarnContainer,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = semantic.onWarnContainer,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.onWarnContainer,
                )
            }
        }
    }
}

@Composable
private fun AutoRestoreCard(
    snapshot: DeviceSnapshot,
    autoRestore: AutoRestoreSnapshot,
    controlsEnabled: Boolean,
    onUpdateAutoRestore: (Boolean, Int?, Boolean) -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val sets = snapshot.pdpCdb?.sets.orEmpty().filter { it.setId in 2..7 }
    val cfg = autoRestore.config
    val defaultTarget = cfg.targetSet
        ?: snapshot.sdamCpussIndex?.takeIf { it in 2..7 }
        ?: snapshot.bootCpussIndex?.takeIf { it in 2..7 }
        ?: sets.lastOrNull()?.setId
        ?: 2
    var selectedTarget by remember(defaultTarget, sets) { mutableIntStateOf(defaultTarget) }
    val displayedTarget = if (cfg.enabled) (cfg.targetSet ?: selectedTarget) else selectedTarget
    var menuExpanded by remember { mutableStateOf(false) }
    var showCdtRiskDialog by remember { mutableStateOf(false) }

    val cdtState = snapshot.cdtStatus.state
    val cdtKey7Risk = snapshot.cdtStatus.key7Enabled
    val hardBlockReason = when {
        !snapshot.canWriteOverrides -> "缺少 SDAM 写入权限或接口"
        snapshot.overrideLockedByFirmware -> "pdp_cdb 固件已强制锁档"
        cdtState != CdtState.EMPTY && cdtState != CdtState.STOCK && cdtState != CdtState.SLT_ENABLED ->
            "无法确认 CDT 分区状态"
        snapshot.pdpCdbSha256 == null -> "缺少 pdp_cdb 指纹"
        snapshot.compatibility.level == CompatibilityLevel.UNSUPPORTED -> "当前设备兼容性检测未通过"
        sets.isEmpty() -> "未检测到 Set 2..7 档位"
        else -> null
    }
    val needsReview = cfg.enabled &&
        (cfg.pdpCdbSha256 == null || cfg.pdpCdbSha256 != snapshot.pdpCdbSha256)

    if (showCdtRiskDialog) {
        AlertDialog(
            onDismissRequest = { showCdtRiskDialog = false },
            title = { Text("高风险确认：CDT Key 7 已开启", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "当前设备已启用 CDT Key 7（SLT+ACD），它会与 OEM Set ${displayedTarget} 降压相互叠加（同一频点双重降压），极易导致死机或无法开机。\n\n即使强行开启开机自动补写，原厂基线采集与 SCMI 档位反推仍会保持禁用，以免降压数据被 CDT 污染。若发生无法开机，需通过 Recovery / TWRP 删除 /data/adb/voltset/persistent/auto-restore.conf 或强行重启排查。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showCdtRiskDialog = false
                        onUpdateAutoRestore(true, displayedTarget, true)
                    },
                ) {
                    Text("已知晓风险，强制开启")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCdtRiskDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (autoRestore.moduleInstalled) "每次开机自动补写 Set（KSU/Magisk 模块）" else "每次开机/关机自动补写 Set",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (autoRestore.moduleInstalled) {
                            "针对红米/小米等机型重启后重置 SDAM2 导致的掉档（开机 + 延迟复检）"
                        } else {
                            "针对重启后重置 SDAM2 导致的掉档（应用内广播触发，建议开启自启动或刷入 KSU/Magisk 模块）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                val (chipLabel, chipBg, chipFg) = when {
                    cfg.enabled && needsReview -> Triple(
                        "待确认 · Set ${cfg.targetSet ?: selectedTarget}",
                        semantic.warnContainer,
                        semantic.onWarnContainer,
                    )
                    cfg.enabled && cfg.allowCdtKey7 -> Triple(
                        "已开启(含CDT风险) · Set ${cfg.targetSet ?: selectedTarget}",
                        semantic.warnContainer,
                        semantic.onWarnContainer,
                    )
                    cfg.enabled -> Triple(
                        "已开启 · Set ${cfg.targetSet ?: selectedTarget}",
                        semantic.goodContainer,
                        semantic.onGoodContainer,
                    )
                    else -> Triple(
                        "已关闭",
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusMiniChip(chipLabel, chipBg, chipFg)
            }

            if (hardBlockReason != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = hardBlockReason,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            } else if (cdtKey7Risk) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semantic.dangerContainer,
                    contentColor = semantic.onDangerContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (cfg.enabled && !cfg.allowCdtKey7) {
                            "检测到 CDT Key 7 开启：当前未授权高风险忽略 CDT，开机自动补写会被跳过。可手动确认强制开启，或先恢复原厂 CDT；开启 CDT 期间原厂基线采集与 SCMI 核对仍保持禁用。"
                        } else {
                            "高风险提示：检测到 CDT Key 7 开启（叠加降压危险）。默认禁止开机自动补写，需点击下方“高风险开启自动写”并二次确认；开启 CDT 期间原厂基线采集与 SCMI 核对仍保持禁用。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
            if (needsReview) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semantic.warnContainer,
                    contentColor = semantic.onWarnContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "pdp_cdb 指纹缺失或已变化。确认目标档位后，关闭再开启自动写入。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    OutlinedButton(
                        onClick = { menuExpanded = true },
                        enabled = controlsEnabled && hardBlockReason == null && !needsReview && sets.isNotEmpty(),
                    ) {
                        Text("目标 Set $displayedTarget")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        for (profile in sets) {
                            DropdownMenuItem(
                                text = { Text("Set ${profile.setId}") },
                                onClick = {
                                    menuExpanded = false
                                    if (cfg.enabled) {
                                        if (profile.setId != cfg.targetSet) {
                                            onUpdateAutoRestore(true, profile.setId, cdtKey7Risk || cfg.allowCdtKey7)
                                        }
                                    } else {
                                        selectedTarget = profile.setId
                                    }
                                },
                            )
                        }
                    }
                }
                if (cfg.enabled) {
                    OutlinedButton(
                        onClick = { onUpdateAutoRestore(false, displayedTarget, false) },
                        enabled = controlsEnabled,
                    ) {
                        Text("关闭开机自动写")
                    }
                } else {
                    Button(
                        onClick = {
                            if (cdtKey7Risk) showCdtRiskDialog = true
                            else onUpdateAutoRestore(true, displayedTarget, false)
                        },
                        enabled = controlsEnabled && hardBlockReason == null,
                    ) {
                        Text(if (cdtKey7Risk) "高风险开启自动写" else "开启开机自动写")
                    }
                }
            }

            autoRestore.status?.detail?.let { detail ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "上次开机执行（${autoRestore.status.time ?: "--"}）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(text = detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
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
private fun StatusMiniChip(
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

private data class SetSwitchReference(val estimate: SetDeviceEstimate, val fromScmi: Boolean)

private fun DeviceSnapshot.setSwitchReference(): SetSwitchReference? {
    val scmiIndex = bootSet.scmiSwitchReferenceIndex
    val estimate = setEstimates[scmiIndex ?: bootCpussIndex] ?: return null
    return SetSwitchReference(estimate, fromScmi = scmiIndex != null)
}

@Composable
private fun SetSwitchPreview(target: SetDeviceEstimate?, reference: SetSwitchReference?) {
    if (target == null || reference == null) return
    val running = reference.estimate
    if (target.setId == running.setId) return
    val comparisons = remember(target, running) {
        listOfNotNull(target.clus0?.compareWith(running.clus0), target.clus1?.compareWith(running.clus1))
    }
    if (comparisons.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val referenceLabel = if (reference.fromScmi) "SCMI 推定的 Set ${running.setId}" else "本次开机 Set ${running.setId}"
        Text("相对$referenceLabel 的同频 CX 变化（估算）", style = MaterialTheme.typography.labelMedium)
        for (stats in comparisons) {
            val cluster = if (stats.domain == 0) "小核" else "大核"
            Text(
                text = "$cluster ${formatRange(stats.minDeltaMv!!, stats.maxDeltaMv!!)} · " +
                    "降低 ${stats.loweredBins} / 持平 ${stats.unchangedBins} / 升高 ${stats.raisedBins} 个频点",
                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
            )
        }
    }
}

@Composable
internal fun ApplySetConfirmDialog(
    snapshot: DeviceSnapshot,
    target: VoltageSetProfile,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val globalIdx = snapshot.sdamGlobalIndex ?: return
    val rawDec = (target.setId shl 4) or globalIdx
    val targetHexByte = rawDec or 0x88
    val currentHex = snapshot.reg7151Hex?.uppercase(Locale.US)?.let { "0x$it" } ?: "--"
    val targetHex = "0x%02X".format(Locale.US, targetHexByte)
    val estimate = snapshot.setEstimates[target.setId]

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "确认写入 Set ${target.setId}",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "CPU 目标为 Set ${target.setId}，Global 保持 $globalIdx。SDAM2 0x7151 将从 $currentHex 变为 $targetHex。",
                    style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
                )

                Text(
                    if (target.setId == 1) "将先关闭开机自动写入，再暂存 Set 1。重启后请核对实际档位。"
                    else "如已开启开机自动写入，将在校验通过后同步目标档位。",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (snapshot.pdpCdb == null) {
                    Text("未读到固件档位表，可恢复默认 CPU 档位 Set 1。", style = MaterialTheme.typography.bodySmall)
                } else Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "表定偏移（pdp_cdb）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "小核 PDP0：CX ${formatRange(target.clus0.minCxMv, target.clus0.maxCxMv)}，MX ${formatRange(target.clus0.minMxMv, target.clus0.maxMxMv)}",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        )
                        Text(
                            text = "大核 PDP1：CX ${formatRange(target.clus1.minCxMv, target.clus1.maxCxMv)}，MX ${formatRange(target.clus1.minMxMv, target.clus1.maxMxMv)}",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        )
                        if (estimate != null && (estimate.clus0 != null || estimate.clus1 != null)) {
                            val est0 = estimate.clus0?.let { formatRange(it.minDeltaMv, it.maxDeltaMv) } ?: "--"
                            val est1 = estimate.clus1?.let { formatRange(it.minDeltaMv, it.maxDeltaMv) } ?: "--"
                            val anyLowered = (estimate.clus0?.minDeltaMv ?: 0) < 0 || (estimate.clus1?.minDeltaMv ?: 0) < 0
                            Text(
                                text = "相对 Set 1 的 CX 估算：小核 $est0 · 大核 $est1",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                fontWeight = FontWeight.SemiBold,
                                color = if (anyLowered) semantic.goodAccent else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        SetSwitchPreview(estimate, snapshot.setSwitchReference())
                    }
                }

                if (snapshot.cdtStatus.key7Enabled || target.isAggressive) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = semantic.dangerContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (snapshot.cdtStatus.key7Enabled) {
                                Text(
                                    text = if (target.setId == 1) "CDT Key 7 已开启。恢复 Set 1 只会重置 OEM 档位。"
                                        else "CDT Key 7 已开启，可能与 Set ${target.setId} 叠加降压。上面的估算仅覆盖 OEM 档位。",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = semantic.onDangerContainer,
                                )
                            }
                            if (target.isAggressive) {
                                Text(
                                    text = "激进提示：Set ${target.setId} 最大 CX 降压达到 ${minOf(target.clus0.minCxMv, target.clus1.minCxMv)} mV，建议先从小档位逐步测试稳定性。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.onDangerContainer,
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "注意：SDAM2 在正常重启与断电前都会保持，且 XBL 无死机看门狗自动回退；若新档位不稳定无法进系统，需借助已备份方式排查或长按电源硬重启。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("确认写入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
internal fun RebootConfirmDialog(
    snapshot: DeviceSnapshot,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targetSet = snapshot.pendingSetIndex ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认立即重启？", fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = "设备将立即重启。下次打开 VoltSet 时会核对 SDAM 是否仍为 Set $targetSet。",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("立即重启")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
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

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
