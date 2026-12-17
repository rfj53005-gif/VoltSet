package io.voltset.sm8850.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.SetDeviceEstimate
import io.voltset.sm8850.core.VoltageSetProfile
import java.util.Locale

internal data class SetSwitchReference(val estimate: SetDeviceEstimate, val fromScmi: Boolean)

internal fun DeviceSnapshot.setSwitchReference(): SetSwitchReference? {
    val scmiIndex = bootSet.scmiSwitchReferenceIndex
    val estimate = setEstimates[scmiIndex ?: bootCpussIndex] ?: return null
    return SetSwitchReference(estimate, fromScmi = scmiIndex != null)
}

@Composable
internal fun SetSwitchPreview(target: SetDeviceEstimate?, reference: SetSwitchReference?) {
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
internal fun AutoRestoreCdtRiskDialog(
    targetSet: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("高风险确认：CDT Key 7 已开启", fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = "当前设备已启用 CDT Key 7（SLT+ACD），它会与 OEM Set ${targetSet} 降压相互叠加（同一频点双重降压），极易导致死机或无法开机。\n\n即使强行开启开机自动补写，原厂基线采集与 SCMI 档位反推仍会保持禁用，以免降压数据被 CDT 污染。若发生无法开机，需通过 Recovery / TWRP 删除 /data/adb/voltset/persistent/auto-restore.conf 或强行重启排查。",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("已知晓风险，强制开启")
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
