package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.core.AutoRestoreSnapshot
import io.voltset.sm8850.core.CdtState
import io.voltset.sm8850.core.CompatibilityLevel
import io.voltset.sm8850.core.DeviceSnapshot

@Composable
internal fun AutoRestoreCard(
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
        AutoRestoreCdtRiskDialog(
            targetSet = displayedTarget,
            onConfirm = {
                showCdtRiskDialog = false
                onUpdateAutoRestore(true, displayedTarget, true)
            },
            onDismiss = { showCdtRiskDialog = false },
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
