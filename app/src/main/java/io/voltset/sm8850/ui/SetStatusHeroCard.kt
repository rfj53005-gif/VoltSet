package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.R
import io.voltset.sm8850.core.BaselineSource
import io.voltset.sm8850.core.BootSetStatus
import io.voltset.sm8850.core.CdtState
import io.voltset.sm8850.core.CdtStatus
import io.voltset.sm8850.core.ClusterVoltageStats
import io.voltset.sm8850.core.CompatibilityLevel
import io.voltset.sm8850.core.CompatibilityReport
import io.voltset.sm8850.core.DeviceSnapshot
import java.util.Locale

@Composable
internal fun CompatibilitySummaryStrip(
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
internal fun StatusHeroCard(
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
                        Text(
                            boot.runningIndex?.let { "Set $it" } ?: "待确认",
                            style = MaterialTheme.typography.displaySmall.merge(TabularStyle),
                        )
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
internal fun CdtBadgeChip(cdtStatus: CdtStatus) {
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
internal fun CdtWarningBanner(cdt: CdtStatus) {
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
internal fun WarningBannerCard(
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

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
