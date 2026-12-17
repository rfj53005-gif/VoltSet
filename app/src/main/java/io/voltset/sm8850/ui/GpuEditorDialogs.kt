package io.voltset.sm8850.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.GpuExportResult
import io.voltset.sm8850.core.CprRailTable
import io.voltset.sm8850.core.GpuLevelValue
import io.voltset.sm8850.core.GpuRow
import io.voltset.sm8850.core.GpuVendorBoot
import io.voltset.sm8850.core.GpuVoltageCorners
import java.util.Locale

@Composable
internal fun BatchShiftDialog(
    binIndex: Int,
    onDismiss: () -> Unit,
    onApplyShift: (stepDelta: Int, minFreqHz: Long) -> Unit,
) {
    var highFreqOnly by rememberSaveable { mutableStateOf(false) }
    val minFreqHz = if (highFreqOnly) 800_000_000L else 0L
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("表 $binIndex · 批量调压") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "按本机有效 GFX 电压阶梯统一步进微调，并自动钳位边界与保持单调递增。",
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !highFreqOnly,
                        onClick = { highFreqOnly = false },
                        label = { Text("全部频点") },
                    )
                    FilterChip(
                        selected = highFreqOnly,
                        onClick = { highFreqOnly = true },
                        label = { Text("仅高频 (≥800 MHz)") },
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = { onApplyShift(-1, minFreqHz) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("统一降 1 档") }
                    OutlinedButton(
                        onClick = { onApplyShift(-2, minFreqHz) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("统一降 2 档") }
                    OutlinedButton(
                        onClick = { onApplyShift(1, minFreqHz) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("统一升 1 档") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun ExportResultDialog(
    result: GpuExportResult,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sizeMb = String.format(Locale.ROOT, "%.1f MB", result.sizeBytes / (1024.0 * 1024.0))
    val flashCmd = "fastboot flash ${result.partitionName} <导出的镜像.img>"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (result.isStockBackup) "原厂镜像备份完成" else "GPU 镜像导出完成") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("目标分区：${result.partitionName} ($sizeMb)", style = MaterialTheme.typography.bodySmall)
                Text("SHA-256：", style = MaterialTheme.typography.labelSmall)
                Text(
                    text = result.sha256Hex,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Text("刷写参考命令：", style = MaterialTheme.typography.labelSmall)
                Text(
                    text = flashCmd,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("SHA-256", result.sha256Hex))
                onDismiss()
            }) { Text("复制 SHA-256") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
internal fun LevelDialog(
    image: GpuVendorBoot, bin: Int, index: Int, row: GpuRow, frequencies: List<Long>, levels: List<Long>,
    gfxRail: CprRailTable?, key7Active: Boolean, corners: GpuVoltageCorners?,
    removable: Boolean, duplicable: Boolean, onDismiss: () -> Unit,
    onEdit: (GpuLevelValue) -> String?, onRemove: () -> Unit, onDuplicate: () -> Unit,
) {
    var value by remember(row) { mutableStateOf(row.value) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("表 $bin · P$index") },
        text = {
            Column(
                Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SelectValue("频率", value.frequencyHz, frequencies, { "${mhz(it)} MHz" }) {
                    value = image.carryAcd(bin, row.copy(value = value.copy(frequencyHz = it))).value
                    error = null
                }
                SelectValue(
                    "电压档位",
                    value.voltageLevel,
                    levels,
                    { lvl ->
                        val c = gfxRail?.resolveGfxCorner(lvl, corners)
                        if (c != null) "$lvl (${c.formatRangeMv(key7Active)})" else lvl.toString()
                    },
                ) {
                    value = value.copy(voltageLevel = it)
                    error = null
                }
                val acd = value.acdLevel
                if (acd == null) {
                    Text("ACD 未配置", style = MaterialTheme.typography.bodySmall)
                } else {
                    val choices = image.acdChoices(bin, row.template, value.frequencyHz)
                    val factory = image.factoryAcd(bin, value.frequencyHz)
                    SelectValue("ACD 标定", acd, choices, { if (it == factory?.code) "原厂 ${acdLabel(it)}" else acdLabel(it) }) {
                        value = value.copy(acdLevel = it)
                        error = null
                    }
                    if (factory != null && value.voltageLevel != factory.voltageLevel) {
                        Text(
                            "草稿电压档 ${value.voltageLevel}，原厂标定对应 ${factory.voltageLevel}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else if (choices == listOf(0L)) {
                        Text("本分档无此频率的 ACD 标定", style = MaterialTheme.typography.bodySmall)
                    }
                }
                val bus = value.bus
                val busIndices = image.busIndices
                if (bus != null && busIndices.isNotEmpty()) {
                    SelectValue("DDR 最低索引", bus.minimum, busIndices.filter { it <= bus.target }, Long::toString) {
                        value = value.copy(bus = bus.copy(minimum = it))
                        error = null
                    }
                    SelectValue("DDR 目标索引", bus.target, busIndices.filter { it in bus.minimum..bus.maximum }, Long::toString) {
                        value = value.copy(bus = bus.copy(target = it))
                        error = null
                    }
                    SelectValue("DDR 最高索引", bus.maximum, busIndices.filter { it >= bus.target }, Long::toString) {
                        value = value.copy(bus = bus.copy(maximum = it))
                        error = null
                    }
                }
                Row {
                    if (duplicable) TextButton(onClick = onDuplicate) { Text("复制频点") }
                    if (removable) TextButton(onClick = onRemove) { Text("删除频点") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = { error = onEdit(value) }) { Text("暂存改动") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun SelectValue(label: String, value: Long, choices: List<Long>, format: (Long) -> String, onChange: (Long) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, enabled = choices.any { it != value }, modifier = Modifier.fillMaxWidth()) {
            Text("$label · ${format(value)}", Modifier.fillMaxWidth())
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 300.dp)) {
            for (choice in choices) {
                DropdownMenuItem(text = { Text(format(choice) + if (choice == value) " · 已选" else "") }, onClick = {
                    expanded = false
                    onChange(choice)
                })
            }
        }
    }
}

@Composable
internal fun NumberDialog(title: String, choices: List<Long>, format: (Long) -> String, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 310.dp).verticalScroll(rememberScrollState())) {
                for (value in choices) TextButton(onClick = { onPick(value) }, modifier = Modifier.fillMaxWidth()) {
                    Text(format(value), Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
