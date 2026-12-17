package io.voltset.sm8850.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.voltset.sm8850.GpuEditorState
import io.voltset.sm8850.GpuEditorViewModel
import io.voltset.sm8850.GpuExportResult
import io.voltset.sm8850.GpuVoltageReference
import io.voltset.sm8850.core.CprRailTable
import io.voltset.sm8850.core.GfxAverageDeltaSummary
import io.voltset.sm8850.core.GpuAuxTable
import io.voltset.sm8850.core.GpuDraft
import io.voltset.sm8850.core.GpuLevelValue
import io.voltset.sm8850.core.GpuRow
import io.voltset.sm8850.core.GpuTableId
import io.voltset.sm8850.core.GpuVendorBoot
import io.voltset.sm8850.core.GpuVoltageCorners
import io.voltset.sm8850.core.GpuVoltageScore
import io.voltset.sm8850.core.RailVoltage
import io.voltset.sm8850.core.decomposeGfxVoltage
import io.voltset.sm8850.core.findNearestGpuFreqIndex
import io.voltset.sm8850.core.formatSignedInt
import io.voltset.sm8850.core.summarizeGfxAverageDelta
import kotlin.math.roundToInt
import java.math.BigDecimal
import java.util.Locale

private enum class Panel(val title: String) {
    LEVELS("频压与档位"), BANDWIDTH("带宽"), GMU("GMU"), STRESS("稳定性"),
}

@Composable
internal fun GpuEditorScreen(
    state: GpuEditorState,
    model: GpuEditorViewModel,
    onPickConfig: () -> Unit,
    onSaveConfig: (String) -> Unit,
    onSaveImage: (String) -> Unit,
    onSaveStockBackup: (String) -> Unit,
    modifier: Modifier = Modifier,
    liveGfxVoltage: RailVoltage? = null,
    liveGpuFreqHz: Long = 0L,
    qptMonitoring: Boolean = false,
    onToggleQptMonitor: (() -> Unit)? = null,
) {
    val snapshot = state.snapshot
    if (snapshot == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.loading) {
                    CircularProgressIndicator()
                    Text("正在读取 GPU 表…")
                } else {
                    Text(state.loadError ?: "从当前槽读取 GPU 调参表")
                    Button(onClick = model::refresh) { Text("读取当前镜像") }
                }
            }
        }
        return
    }
    val image = snapshot.image
    val bin = image.editorBin(state.selectedBin, snapshot.activeBin)
    val reference = if (state.useLocalBaseline && state.localBaseline != null) {
        state.localBaseline
    } else {
        snapshot.voltageReference ?: state.localBaseline
    }
    val stockLevels = reference?.levelsForTable(bin)?.takeIf { it.isNotEmpty() }
    val voltageCorners = snapshot.voltageCorners
    val gfxRail = snapshot.gfxVoltageRail
    val key7Active = snapshot.cdtKey7Active
    val resolvedCorners = voltageCorners ?: reference?.corners
    val sourceRows = image.rows(GpuDraft(), bin.index)
    val rows = image.rows(state.draft, bin.index)
    val sourceScore = remember(sourceRows, reference, stockLevels, voltageCorners) {
        if (reference != null && stockLevels != null && voltageCorners != null) {
            GpuVoltageScore.evaluate(sourceRows, stockLevels, voltageCorners, reference.corners)
        } else null
    }
    val draftScore = remember(rows, sourceRows, reference, stockLevels, voltageCorners) {
        val changed = rows.map { it.value.frequencyHz to it.value.voltageLevel } !=
            sourceRows.map { it.value.frequencyHz to it.value.voltageLevel }
        if (changed && reference != null && stockLevels != null && voltageCorners != null) {
            GpuVoltageScore.evaluate(rows, stockLevels, voltageCorners, reference.corners)
        } else null
    }
    val factoryAcdChanges = remember(image, rows, bin.index) {
        rows.count { row ->
            val current = row.value.acdLevel
            val factory = image.factoryAcd(bin.index, row.value.frequencyHz)
            current != null && factory != null && current != factory.code
        }
    }
    val source = snapshot.source
    val slot = source.slot.removePrefix("_").uppercase(Locale.ROOT)
    val filename = "VoltSet-GPU-" + source.device.replace(Regex("[^A-Za-z0-9._-]"), "_")
    var panelName by rememberSaveable { mutableStateOf(Panel.LEVELS.name) }
    val panel = Panel.valueOf(panelName)
    var editing by remember(image, bin.index) { mutableStateOf<Int?>(null) }
    var adding by remember(image, bin.index) { mutableStateOf(false) }
    var copyLevel by remember(image, bin.index) { mutableStateOf<Int?>(null) }
    var copyingBin by remember(image, bin.index) { mutableStateOf(false) }
    var batchShifting by remember(image, bin.index) { mutableStateOf(false) }
    var reviewing by rememberSaveable { mutableStateOf(false) }
    var localError by remember(image) { mutableStateOf<String?>(null) }

    Column(modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("${source.device} · 槽 $slot · DTB ${source.dtbIndex} · ${source.build}", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in Panel.entries) {
                    FilterChip(selected = option == panel, onClick = { panelName = option.name }, label = { Text(option.title) })
                }
            }
        }
        val status = state.loadError ?: state.operation ?: localError ?: state.message
        status?.let {
            Text(it, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                color = if (state.loadError != null || localError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        }

        Box(Modifier.weight(1f)) {
            when (panel) {
                Panel.LEVELS -> LazyColumn(
                    modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (option in image.bins) {
                                FilterChip(selected = option.index == bin.index, onClick = {
                                    localError = null
                                    model.selectBin(option.index)
                                }, label = {
                                    val suffix = if (option.index == snapshot.activeBin) " · 当前" else ""
                                    Text("表 ${option.index}$suffix")
                                })
                            }
                        }
                        val acd = when (snapshot.runtimeAcd) {
                            true -> "开启"
                            false -> "关闭"
                            null -> "未报告"
                        }
                        Text(
                            "${rows.count { it.value.frequencyHz > 0 }} 频点 · 分档 ${bin.speedBin ?: "默认"} · 运行 ACD $acd",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (gfxRail != null) {
                            val deltaNote = if (key7Active && gfxRail.affectedLevels > 0) {
                                " · 底层 ${gfxRail.formatDeltaSummary()}"
                            } else ""
                            Text(
                                "本机 GFX 熔丝 · ${gfxRail.levels.size} 个角点 (${if (key7Active) "Key 7 生效" else "原厂"} · ${gfxRail.minRangeMv(key7Active)}–${gfxRail.maxRangeMv(key7Active)} mV$deltaNote)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (snapshot.activeBin == null) {
                            Text(
                                if (snapshot.dtboPresent) {
                                    "运行频点未唯一匹配，请确认选中的表（检测到 dtbo 分区，部分机型 GPU 频压可能由 dtbo overlay 覆盖）。"
                                } else {
                                    "运行频点未唯一匹配，请确认选中的表。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    item {
                        val sharedFrequencies = reference?.localTables == null &&
                            reference?.voltages?.get(bin.speedBin).isNullOrEmpty() && stockLevels != null
                        val sourceAvgDelta = remember(sourceRows, stockLevels, resolvedCorners, gfxRail, key7Active) {
                            summarizeGfxAverageDelta(sourceRows, stockLevels, resolvedCorners, gfxRail, key7Active)
                        }
                        val draftAvgDelta = remember(rows, draftScore, stockLevels, resolvedCorners, gfxRail, key7Active) {
                            if (draftScore != null) {
                                summarizeGfxAverageDelta(rows, stockLevels, resolvedCorners, gfxRail, key7Active)
                            } else null
                        }
                        VoltageScoreCard(
                            reference = reference,
                            source = sourceScore,
                            draft = draftScore,
                            sourceAvgDelta = sourceAvgDelta,
                            draftAvgDelta = draftAvgDelta,
                            sharedFrequencies = sharedFrequencies,
                            hasReferenceLevels = stockLevels != null,
                            hasGenericReference = snapshot.voltageReference != null,
                            hasLocalBaseline = state.localBaseline != null,
                            useLocalBaseline = state.useLocalBaseline || snapshot.voltageReference == null,
                            canSaveLocalBaseline = state.editable && snapshot.voltageCorners != null,
                            onSelectBaseline = model::setUseLocalBaseline,
                            onSaveLocalBaseline = model::saveLocalBaseline,
                        )
                    }
                    item {
                        GpuVoltageCurveCard(
                            binIndex = bin.index,
                            sourceRows = sourceRows,
                            draftRows = rows,
                            stockLevels = stockLevels,
                            voltageCorners = voltageCorners,
                            referenceCorners = reference?.corners,
                            gfxRail = gfxRail,
                            key7Active = key7Active,
                            liveGfxVoltage = liveGfxVoltage,
                            liveGpuFreqHz = liveGpuFreqHz,
                            qptMonitoring = qptMonitoring,
                            onToggleQptMonitor = onToggleQptMonitor,
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { batchShifting = true }, enabled = state.editable) {
                                Text("批量调压")
                            }
                            TextButton(onClick = { adding = true }, enabled = state.editable && image.canInsert(bin, rows)) {
                                Text("新增频点")
                            }
                            TextButton(onClick = { copyingBin = true }, enabled = state.editable && image.bins.any {
                                it.index != bin.index && image.canReindex(it)
                            }) { Text("复制整表") }
                            if (factoryAcdChanges > 0) {
                                TextButton(onClick = { localError = model.restoreFactoryAcd(bin.index) }, enabled = state.editable) {
                                    Text("套用原厂 ACD（$factoryAcdChanges）")
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            Text("频率（MHz）", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                            Text("电压请求档", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    itemsIndexed(rows) { index, row ->
                        val original = image.baseValue(row.template)
                        val changed = row.value != original || row.template.bin != bin.index
                        val hz = row.value.frequencyHz
                        val point = (draftScore ?: sourceScore)?.points?.get(hz)
                        val effective = point?.effectiveLevel ?: voltageCorners?.resolve(row.value.voltageLevel)?.level
                        val activeCorner = if (hz > 0L) {
                            (effective?.toLong() ?: row.value.voltageLevel).let {
                                gfxRail?.resolveGfxCorner(it, resolvedCorners)
                            }
                        } else null
                        val stockCorner = if (point != null && hz > 0L) {
                            gfxRail?.resolveGfxCorner(point.factoryLevel.toLong(), resolvedCorners)
                        } else null
                        Surface(
                            modifier = Modifier.fillMaxWidth().clickable(
                                enabled = state.editable && row.value.frequencyHz > 0,
                            ) { editing = index },
                            shape = MaterialTheme.shapes.medium,
                            color = if (changed) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(if (hz == 0L) "休眠" else mhz(hz), fontWeight = FontWeight.SemiBold)
                                    val details = listOfNotNull(
                                        "P$index",
                                        row.value.bus?.let { "DDR ${it.minimum}/${it.target}/${it.maximum}" },
                                        row.value.acdLevel?.let { "ACD ${acdLabel(it)}" },
                                    )
                                    Text(details.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                                    val breakdown = remember(stockCorner, activeCorner, key7Active) {
                                        decomposeGfxVoltage(stockCorner, activeCorner, key7Active)
                                    }
                                    if (point != null) {
                                        val mvSuffix = breakdown?.formatRowSuffix(point.reduction).orEmpty()
                                        val difference = when {
                                            point.reduction > 0 -> "低 ${point.reduction} 档$mvSuffix"
                                            point.reduction < 0 -> "高 ${-point.reduction} 档$mvSuffix"
                                            else -> "同档$mvSuffix"
                                        }
                                        Text("基准 GFX ${point.factoryLevel} · $difference", style = MaterialTheme.typography.labelSmall)
                                    } else if (hz > 0 && stockLevels != null) {
                                        val key7Note = if (breakdown?.hasKey7Stacking == true) {
                                            " · Key7 ${formatSignedInt(breakdown.key7DeltaMv)} mV"
                                        } else ""
                                        if (hz !in stockLevels) {
                                            Text("基准表无同频点$key7Note", style = MaterialTheme.typography.labelSmall)
                                        } else if (voltageCorners != null) {
                                            Text("有效 GFX 档位暂无匹配基准$key7Note", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(row.value.voltageLevel.toString(), style = MaterialTheme.typography.titleMedium.merge(TabularStyle))
                                    if (hz > 0 && effective != null) {
                                        Text("GFX $effective", style = MaterialTheme.typography.labelSmall.merge(TabularStyle))
                                    }
                                    if (activeCorner != null) {
                                        Text(
                                            text = activeCorner.formatRangeMv(key7Active),
                                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Panel.BANDWIDTH, Panel.GMU -> {
                    val tables = image.tables.filter {
                        if (panel == Panel.GMU) it.id in setOf(GpuTableId.GMU_CLOCKS, GpuTableId.GMU_DDR)
                        else it.id in setOf(GpuTableId.DDR, GpuTableId.CNOC)
                    }
                    AuxiliaryTables(tables, image, state.draft, state.editable) { id, index, value ->
                        localError = model.editTable(id, index, value)
                    }
                }

                Panel.STRESS -> StressPanel(state, model)
            }
        }

        if (panel != Panel.STRESS) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = model::undoDraft, enabled = state.editable && state.canUndo) { Text("撤销") }
                TextButton(onClick = model::redoDraft, enabled = state.editable && state.canRedo) { Text("重做") }
                TextButton(onClick = onPickConfig, enabled = state.editable) { Text("导入配置") }
                TextButton(onClick = { onSaveConfig("$filename.json") }, enabled = state.editable) { Text("导出配置") }
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.draft.isEmpty) "源镜像" else "草稿 · ${state.draft.bins.size + state.draft.tables.size} 张表",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = { onSaveStockBackup("$filename-stock-$slot.img") },
                    enabled = state.editable,
                ) { Text("备份原厂") }
                TextButton(onClick = { localError = null; model.clearDraft() }, enabled = state.editable && !state.draft.isEmpty) { Text("清空") }
                Button(onClick = { reviewing = true }, enabled = state.editable && !state.draft.isEmpty) { Text("预览并导出") }
            }
        }
    }

    editing?.let { index ->
        rows.getOrNull(index)?.let { row ->
            LevelDialog(
                image, bin.index, index, row, image.frequencyChoices(rows, index), image.voltageChoices(rows, index),
                gfxRail = gfxRail,
                key7Active = key7Active,
                corners = resolvedCorners,
                removable = image.canReindex(bin) && rows.count { it.value.frequencyHz > 0 } > 1,
                duplicable = image.canInsert(bin, rows),
                onDismiss = { editing = null },
                onEdit = { value -> model.editRow(bin.index, index, value).also { if (it == null) editing = null } },
                onRemove = { localError = model.removeRow(bin.index, index); editing = null },
                onDuplicate = { copyLevel = index; editing = null; adding = true },
            )
        }
    }
    if (adding && state.editable) {
        val choices = image.spareFrequencies(rows)
        NumberDialog(
            if (copyLevel == null) "新增频点" else "复制频点",
            choices, { "${mhz(it)} MHz" },
            onDismiss = { adding = false; copyLevel = null },
            onPick = {
                localError = model.addRow(bin.index, it, copyLevel)
                adding = false
                copyLevel = null
            },
        )
    }
    if (copyingBin && state.editable) {
        NumberDialog(
            "把表 ${bin.index} 复制到",
            image.bins.filter { it.index != bin.index && image.canReindex(it) }.map { it.index.toLong() },
            { "表 $it" }, onDismiss = { copyingBin = false },
            onPick = { localError = model.copyBin(bin.index, it.toInt()); copyingBin = false },
        )
    }
    if (batchShifting && state.editable) {
        BatchShiftDialog(
            binIndex = bin.index,
            onDismiss = { batchShifting = false },
            onApplyShift = { stepDelta, minFreqHz ->
                localError = model.shiftBinVoltage(bin.index, stepDelta, minFreqHz)
                batchShifting = false
            },
        )
    }
    val incoming = state.incoming
    if (state.editable && (incoming != null || reviewing && !state.draft.isEmpty)) {
        val candidate = incoming ?: state.draft
        val summary = remember(image, candidate) { describe(image, candidate) }
        fun close() {
            reviewing = false
            model.discardImport()
        }
        AlertDialog(
            onDismissRequest = ::close,
            title = { Text(if (incoming == null) "导出前核对" else "配置迁移预览") },
            text = {
                Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text("槽 $slot · DTB ${source.dtbIndex}")
                    if (incoming == null && snapshot.hasAvbFooter) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ) {
                            Text(
                                text = "AVB 提醒：检测到 vendor_boot 末尾含 AVBf 校验脚标。直接刷入修改镜像前请确认 vbmeta 已禁用校验，并保留一份原厂镜像备份。",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                    for (line in summary) Text(line, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (incoming != null) model.acceptImport()
                    else {
                        reviewing = false
                        onSaveImage("$filename-DTB${source.dtbIndex}-$slot.img")
                    }
                }) { Text(if (incoming == null) "导出镜像" else "载入草稿") }
            },
            dismissButton = { TextButton(onClick = ::close) { Text("返回") } },
        )
    }
    state.lastExportResult?.let { result ->
        ExportResultDialog(result = result, onDismiss = model::dismissExportResult)
    }
}

@Composable
private fun VoltageScoreCard(
    reference: GpuVoltageReference?,
    source: GpuVoltageScore?,
    draft: GpuVoltageScore?,
    sourceAvgDelta: GfxAverageDeltaSummary?,
    draftAvgDelta: GfxAverageDeltaSummary?,
    sharedFrequencies: Boolean,
    hasReferenceLevels: Boolean,
    hasGenericReference: Boolean,
    hasLocalBaseline: Boolean,
    useLocalBaseline: Boolean,
    canSaveLocalBaseline: Boolean,
    onSelectBaseline: (Boolean) -> Unit,
    onSaveLocalBaseline: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("GPU 电压评分", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (canSaveLocalBaseline) {
                    TextButton(
                        onClick = onSaveLocalBaseline,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(if (hasLocalBaseline) "更新本机基准" else "存为本机基准")
                    }
                }
            }
            if (hasGenericReference && hasLocalBaseline) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !useLocalBaseline,
                        onClick = { onSelectBaseline(false) },
                        label = { Text("SM8850 通用基准") },
                    )
                    FilterChip(
                        selected = useLocalBaseline,
                        onClick = { onSelectBaseline(true) },
                        label = { Text("本机原厂基准") },
                    )
                }
            }
            if (source == null || reference == null) {
                Text(
                    when {
                        reference == null -> "当前芯片平台暂无评分基准（可点击右上角保存本机镜像为基准）"
                        !hasReferenceLevels && useLocalBaseline -> "本机基准无法唯一匹配当前表，已停用对比。请确认镜像为原厂版本后再更新基准。"
                        !hasReferenceLevels -> "当前芯片分档暂无可用基准，已保留本表频点，不显示评分"
                        else -> "未读到 GFX 电压档位表"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    VoltageScoreSection(
                        title = "当前镜像",
                        report = source,
                        avgDelta = sourceAvgDelta,
                        showTitle = draft != null,
                    )
                    draft?.let {
                        VoltageScoreSection(
                            title = "草稿",
                            report = it,
                            avgDelta = draftAvgDelta,
                            showTitle = true,
                        )
                    }
                }
                val label = if (useLocalBaseline) "本机" else if (sharedFrequencies) "通用基准" else "基准"
                val shareNote = if (sharedFrequencies) " · 共享频点" else ""
                Text(
                    "$label ${reference.model} · ${reference.build}$shareNote（100 分起按档差）",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun VoltageScoreSection(
    title: String,
    report: GpuVoltageScore,
    avgDelta: GfxAverageDeltaSummary?,
    showTitle: Boolean,
) {
    val estimate = report.estimate
    if (showTitle) {
        Text(title, style = MaterialTheme.typography.labelMedium)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        VoltageScoreValue(
            title = "同频评分",
            valueText = report.exactScore?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—",
            subline = "可比 ${report.points.size}/${report.stockFrequencyCount}",
            modifier = Modifier.weight(1f),
        )
        VoltageScoreValue(
            title = "曲线估算",
            valueText = estimate?.score?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—",
            subline = if (estimate == null) "暂无可比频段"
            else String.format(Locale.ROOT, "覆盖 %.0f%%", estimate.coverage * 100),
            modifier = Modifier.weight(1f),
        )
        if (avgDelta != null) {
            val rounded = if (kotlin.math.abs(avgDelta.avgTotalDeltaMv) < 0.05) 0.0 else avgDelta.avgTotalDeltaMv
            val avgText = if (rounded == 0.0) "0.0 mV" else String.format(Locale.ROOT, "%+.1f mV", rounded)
            val detail = when {
                avgDelta.hasKey7Contribution && kotlin.math.abs(avgDelta.avgTableDeltaMv) >= 0.05 ->
                    String.format(Locale.ROOT, "改表%+.0f/K7%+.0f", avgDelta.avgTableDeltaMv, avgDelta.avgKey7DeltaMv)
                avgDelta.hasKey7Contribution ->
                    String.format(Locale.ROOT, "Key7 %+.1f mV", avgDelta.avgKey7DeltaMv)
                else -> "${avgDelta.matchedCount} 频点均值"
            }
            VoltageScoreValue(
                title = "平均实压差",
                valueText = avgText,
                subline = detail,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun VoltageScoreValue(title: String, valueText: String, subline: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.labelSmall)
        Text(
            text = valueText,
            style = MaterialTheme.typography.titleLarge.merge(TabularStyle),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Text(subline, style = MaterialTheme.typography.labelSmall.merge(TabularStyle), maxLines = 1)
    }
}

private enum class GpuCurveMode(val label: String) {
    MV("按电压"),
    RANK("按档位"),
    VLVL("按数值"),
}

private data class CurveChartPoint(
    val freqHz: Long,
    val labelMhz: String,
    val stockReq: Long?,
    val stockEff: Int?,
    val stockRank: Int?,
    val stockHiMv: Int?,
    val stockLoMv: Int?,
    val sourceReq: Long?,
    val sourceEff: Int?,
    val sourceRank: Int?,
    val sourceHiMv: Int?,
    val activeReq: Long,
    val activeEff: Int,
    val activeRank: Int?,
    val activeHiMv: Int?,
    val activeLoMv: Int?,
    val breakdown: io.voltset.sm8850.core.GfxVoltageBreakdown? = null,
)

@Composable
private fun GpuVoltageCurveCard(
    binIndex: Int,
    sourceRows: List<GpuRow>,
    draftRows: List<GpuRow>,
    stockLevels: Map<Long, Long>?,
    voltageCorners: GpuVoltageCorners?,
    referenceCorners: GpuVoltageCorners?,
    gfxRail: CprRailTable?,
    key7Active: Boolean,
    liveGfxVoltage: RailVoltage? = null,
    liveGpuFreqHz: Long = 0L,
    qptMonitoring: Boolean = false,
    onToggleQptMonitor: (() -> Unit)? = null,
) {
    val corners = voltageCorners ?: referenceCorners
    val activeRows = remember(draftRows) {
        draftRows.map { it.value }.filter { it.frequencyHz > 0L }.sortedBy { it.frequencyHz }
    }
    if (activeRows.size < 2) return
    val liveRowIndex = remember(activeRows, liveGpuFreqHz) {
        findNearestGpuFreqIndex(activeRows.map { it.frequencyHz }, liveGpuFreqHz)
    }
    val liveActiveMv = liveGfxVoltage?.activeMv
    val liveSetpointMv = liveGfxVoltage?.setMv?.takeIf { it > 0 }
    val liveAnyMv = liveActiveMv ?: liveSetpointMv
    val liveMarkerColor = Color(0xFF0EA5E9)

    val hasDraftChanges = remember(sourceRows, draftRows) {
        draftRows.map { it.value.frequencyHz to it.value.voltageLevel } !=
            sourceRows.map { it.value.frequencyHz to it.value.voltageLevel }
    }
    val sourceByFreq = remember(sourceRows) {
        sourceRows.map { it.value }.filter { it.frequencyHz > 0L }.associateBy { it.frequencyHz }
    }

    val points = remember(activeRows, sourceByFreq, stockLevels, corners, gfxRail, key7Active) {
        activeRows.map { active ->
            val hz = active.frequencyHz
            val stkReq = stockLevels?.get(hz)
            val stkResolved = stkReq?.let { corners?.resolve(it) }
            val stkEff = stkResolved?.level ?: stkReq?.toInt()
            val stkCpr = stkEff?.let { gfxRail?.resolveGfxCorner(it.toLong(), corners) }
            val srcReq = sourceByFreq[hz]?.voltageLevel
            val srcResolved = srcReq?.let { corners?.resolve(it) }
            val srcEff = srcResolved?.level ?: srcReq?.toInt()
            val srcCpr = srcEff?.let { gfxRail?.resolveGfxCorner(it.toLong(), corners) }
            val actResolved = corners?.resolve(active.voltageLevel)
            val actEff = actResolved?.level ?: active.voltageLevel.toInt()
            val actCpr = gfxRail?.resolveGfxCorner(actEff.toLong(), corners)
            CurveChartPoint(
                freqHz = hz,
                labelMhz = mhz(hz),
                stockReq = stkReq,
                stockEff = stkEff,
                stockRank = stkResolved?.index?.plus(1),
                stockHiMv = stkCpr?.hiMv(key7Active),
                stockLoMv = stkCpr?.loMv(key7Active),
                sourceReq = srcReq,
                sourceEff = srcEff,
                sourceRank = srcResolved?.index?.plus(1),
                sourceHiMv = srcCpr?.hiMv(key7Active),
                activeReq = active.voltageLevel,
                activeEff = actEff,
                activeRank = actResolved?.index?.plus(1),
                activeHiMv = actCpr?.hiMv(key7Active),
                activeLoMv = actCpr?.loMv(key7Active),
                breakdown = decomposeGfxVoltage(stkCpr, actCpr, key7Active),
            )
        }
    }

    val hasStockCurve = remember(points) { points.count { it.stockEff != null } >= 2 }
    val hasPureStockCurve = remember(points, key7Active) {
        key7Active && points.count { p ->
            val pure = p.breakdown?.pureStockHiMv
            pure != null && pure != p.stockHiMv
        } >= 2
    }
    val supportsRankMode = remember(points, corners) {
        corners != null && points.all { it.activeRank != null }
    }
    val supportsMvMode = remember(points) {
        points.count { it.activeHiMv != null } >= 2
    }

    var modeName by rememberSaveable(supportsMvMode, supportsRankMode) {
        mutableStateOf(
            when {
                supportsMvMode -> GpuCurveMode.MV.name
                supportsRankMode -> GpuCurveMode.RANK.name
                else -> GpuCurveMode.VLVL.name
            },
        )
    }
    val effectiveMode = when (GpuCurveMode.valueOf(modeName)) {
        GpuCurveMode.MV -> if (supportsMvMode) GpuCurveMode.MV else if (supportsRankMode) GpuCurveMode.RANK else GpuCurveMode.VLVL
        GpuCurveMode.RANK -> if (supportsRankMode) GpuCurveMode.RANK else GpuCurveMode.VLVL
        GpuCurveMode.VLVL -> GpuCurveMode.VLVL
    }
    val effectiveRankMode = effectiveMode == GpuCurveMode.RANK
    var selectedIndex by remember(binIndex, points.size) { mutableIntStateOf(points.lastIndex) }
    val safeIndex = selectedIndex.coerceIn(0, points.lastIndex)
    val selected = points[safeIndex]

    val semantic = LocalVoltSetColors.current
    val surfaceColor = MaterialTheme.colorScheme.surface
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val pureStockColor = semantic.dangerAccent.copy(alpha = 0.78f)
    val baselineColor = Color(0xFFD97706) // crisp warm amber for reference curve
    val activeColor = semantic.goodAccent // vibrant emerald for undervolted curve
    val sourceOverlayColor = MaterialTheme.colorScheme.primary
    val activeLabel = if (hasDraftChanges) "草稿" else "当前镜像"
    val showPureStockOnChart = effectiveMode == GpuCurveMode.MV && hasStockCurve && hasPureStockCurve
    val livePlotMv = if (effectiveMode == GpuCurveMode.MV && liveRowIndex != null) liveAnyMv else null
    val baselineLabel = when {
        showPureStockOnChart -> "原厂表(Key7)"
        hasStockCurve -> "原厂基准"
        else -> "当前镜像"
    }

    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = surfaceColor,
        border = BorderStroke(1.dp, semantic.subtleBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header + mode toggle
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "GPU 频压曲线（${points.size} 档）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                if (supportsMvMode || supportsRankMode || onToggleQptMonitor != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (supportsMvMode) {
                            CurveModePill(
                                text = GpuCurveMode.MV.label,
                                selected = effectiveMode == GpuCurveMode.MV,
                                onClick = { modeName = GpuCurveMode.MV.name },
                            )
                        }
                        if (supportsRankMode) {
                            CurveModePill(
                                text = GpuCurveMode.RANK.label,
                                selected = effectiveMode == GpuCurveMode.RANK,
                                onClick = { modeName = GpuCurveMode.RANK.name },
                            )
                        }
                        if (supportsMvMode || supportsRankMode) {
                            CurveModePill(
                                text = GpuCurveMode.VLVL.label,
                                selected = effectiveMode == GpuCurveMode.VLVL,
                                onClick = { modeName = GpuCurveMode.VLVL.name },
                            )
                        }
                        if (onToggleQptMonitor != null) {
                            CurveModePill(
                                text = if (qptMonitoring) "停PMIC" else "测PMIC",
                                selected = qptMonitoring,
                                onClick = onToggleQptMonitor,
                            )
                        }
                    }
                }
            }

            // Compact legend row
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (showPureStockOnChart) {
                    CurveLegendItem(color = pureStockColor, label = "纯原厂(未开Key7)", dashed = true)
                }
                if (hasStockCurve) {
                    CurveLegendItem(color = baselineColor, label = baselineLabel)
                } else if (hasDraftChanges) {
                    CurveLegendItem(color = baselineColor, label = "当前镜像")
                }
                if (hasStockCurve && hasDraftChanges) {
                    CurveLegendItem(color = sourceOverlayColor, label = "当前镜像", dashed = true)
                }
                CurveLegendItem(color = activeColor, label = activeLabel)
                if (livePlotMv != null && liveRowIndex != null) {
                    val liveFreqM = mhz(activeRows[liveRowIndex].frequencyHz)
                    val liveLegend = if (liveActiveMv != null) {
                        "PMIC实测(${liveActiveMv}mV·${liveFreqM}M)"
                    } else {
                        "PMIC休眠设定(${livePlotMv}mV·${liveFreqM}M)"
                    }
                    CurveLegendItem(color = liveMarkerColor, label = liveLegend)
                }
            }

            // Interactive readout strip for selected frequency
            val selectedBreakdown = selected.breakdown
            val baseRank = if (hasStockCurve) selected.stockRank else selected.sourceRank
            val baseEff = if (hasStockCurve) selected.stockEff else selected.sourceEff
            val baseHiMv = if (hasStockCurve) selected.stockHiMv else selected.sourceHiMv
            val dropSteps = if (baseRank != null && selected.activeRank != null) {
                baseRank - selected.activeRank
            } else null
            val mvSuffix = if (hasStockCurve && selectedBreakdown != null) {
                selectedBreakdown.formatCurveBadgeSuffix(dropSteps)
            } else {
                val mvDelta = if (baseHiMv != null && selected.activeHiMv != null) {
                    selected.activeHiMv - baseHiMv
                } else null
                when {
                    mvDelta == null || mvDelta == 0 -> ""
                    mvDelta > 0 -> " (+$mvDelta mV)"
                    else -> " ($mvDelta mV)"
                }
            }
            val badgeText = when {
                dropSteps != null && dropSteps > 0 -> "降 $dropSteps 档$mvSuffix"
                dropSteps != null && dropSteps < 0 -> "升 ${-dropSteps} 档$mvSuffix"
                dropSteps == 0 && mvSuffix.isNotEmpty() -> mvSuffix.removePrefix(" · ")
                dropSteps == 0 -> "同档"
                else -> null
            }
            val effectiveMvDelta = if (hasStockCurve) {
                selectedBreakdown?.totalDeltaMv
            } else {
                selectedBreakdown?.key7DeltaMv?.takeIf { it != 0 }
            }
            val (badgeBg, badgeFg) = when {
                (effectiveMvDelta != null && effectiveMvDelta < 0) || (effectiveMvDelta == null && dropSteps != null && dropSteps > 0) ->
                    semantic.goodContainer to semantic.onGoodContainer
                (effectiveMvDelta != null && effectiveMvDelta > 0) || (effectiveMvDelta == null && dropSteps != null && dropSteps < 0) ->
                    semantic.warnContainer to semantic.onWarnContainer
                else -> surfaceColor to onSurfaceVariant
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
                                text = "${selected.labelMhz} MHz",
                                style = MaterialTheme.typography.labelLarge,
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
                                        style = MaterialTheme.typography.labelSmall,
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
                                enabled = safeIndex < points.lastIndex,
                                onClick = { selectedIndex = (safeIndex + 1).coerceAtMost(points.lastIndex) },
                            )
                        }
                    }
                    val detailLine = buildString {
                        val pureStockMv = selectedBreakdown?.pureStockHiMv
                        if (hasStockCurve && key7Active && pureStockMv != null && pureStockMv != baseHiMv && baseEff != null) {
                            val curTag = if (hasDraftChanges) "草稿" else "当前"
                            append("纯原厂 ")
                            append(baseEff)
                            append(' ')
                            append(pureStockMv)
                            if (baseHiMv != null && (baseHiMv != selected.activeHiMv || baseEff != selected.activeEff)) {
                                append(" → Key7基准 $baseHiMv")
                            }
                            append(" → $curTag ${selected.activeEff}")
                            selected.activeHiMv?.let { append(" $it") }
                            append(" mV")
                        } else {
                            if (baseEff != null && (hasStockCurve || hasDraftChanges)) {
                                append(baselineLabel)
                                append(' ')
                                append(baseEff)
                                baseRank?.let { append(" (L$it)") }
                                baseHiMv?.let { append(" $it mV") }
                                append(" → ")
                            }
                            append(activeLabel)
                            append(' ')
                            append(selected.activeEff)
                            selected.activeRank?.let { append(" (L$it)") }
                        }
                        if (selected.activeReq.toInt() != selected.activeEff) {
                            append(" · 请求 ${selected.activeReq}")
                        }
                    }
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = onSurfaceVariant,
                    )
                    if (selected.activeLoMv != null && selected.activeHiMv != null) {
                        val rangeText = if (selected.activeLoMv == selected.activeHiMv) {
                            "${selected.activeHiMv} mV"
                        } else {
                            "${selected.activeLoMv}–${selected.activeHiMv} mV"
                        }
                        val breakdownClause = selectedBreakdown?.formatRangeClause()
                        val cprNote = when {
                            breakdownClause != null -> "闭环底线–上限 · $breakdownClause"
                            key7Active -> "Key 7 实效 [闭环底线–上限]"
                            else -> "原厂熔丝 [闭环底线–上限]"
                        }
                        Text(
                            text = "本机 GFX 电压：$rangeText（$cprNote）",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (livePlotMv != null && liveRowIndex != null) {
                        val liveFreqText = mhz(activeRows[liveRowIndex].frequencyHz)
                        val liveStatus = if (liveActiveMv != null) "实测 $liveActiveMv mV" else "休眠设定 $livePlotMv mV"
                        Text(
                            text = "实时 PMIC（$liveFreqText MHz）：$liveStatus",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF0284C7),
                        )
                    }
                }
            }

            // Interactive Canvas chart: X-axis = Voltage (mV or corner), Y-axis = Every GPU frequency (MHz)
            val density = LocalDensity.current
            val yLabelPaintNormal = remember(onSurfaceVariant, density, points.size) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurfaceVariant.toArgb()
                    textSize = with(density) { (if (points.size >= 20) 9.5f else 10.5f).sp.toPx() }
                    textAlign = AndroidPaint.Align.RIGHT
                    typeface = Typeface.MONOSPACE
                }
            }
            val yLabelPaintActive = remember(onSurface, density, points.size) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurface.toArgb()
                    textSize = with(density) { (if (points.size >= 20) 10f else 11f).sp.toPx() }
                    textAlign = AndroidPaint.Align.RIGHT
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                }
            }
            val xLabelPaint = remember(onSurfaceVariant, density, effectiveRankMode) {
                AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = onSurfaceVariant.toArgb()
                    textSize = with(density) { (if (effectiveRankMode) 9.5f else 10.5f).sp.toPx() }
                    textAlign = if (effectiveRankMode) AndroidPaint.Align.RIGHT else AndroidPaint.Align.CENTER
                    typeface = Typeface.MONOSPACE
                }
            }

            val padLeftPx = with(density) { 44.dp.toPx() }
            val padRightPx = with(density) { 14.dp.toPx() }
            val padTopPx = with(density) { 12.dp.toPx() }
            val padBottomPx = with(density) { (if (effectiveRankMode) 42.dp else 26.dp).toPx() }
            val chartHeightDp = (points.size * 16 + if (effectiveRankMode) 58 else 42).coerceIn(240, 420).dp

            val curveSeries = remember(points, effectiveMode, hasStockCurve, hasDraftChanges, showPureStockOnChart) {
                val rawActive = mutableListOf<Pair<Int, Float>>()
                val rawBase = mutableListOf<Pair<Int, Float>>()
                val rawSource = mutableListOf<Pair<Int, Float>>()
                val rawPureStock = mutableListOf<Pair<Int, Float>>()
                points.forEachIndexed { i, p ->
                    val actVal = when (effectiveMode) {
                        GpuCurveMode.MV -> p.activeHiMv?.toFloat()
                        GpuCurveMode.RANK -> p.activeRank?.toFloat()
                        GpuCurveMode.VLVL -> p.activeEff.toFloat()
                    }
                    if (actVal != null) rawActive += i to actVal

                    if (showPureStockOnChart) {
                        p.breakdown?.pureStockHiMv?.toFloat()?.let { rawPureStock += i to it }
                    }

                    val baseVal = if (hasStockCurve) {
                        when (effectiveMode) {
                            GpuCurveMode.MV -> p.stockHiMv?.toFloat()
                            GpuCurveMode.RANK -> p.stockRank?.toFloat()
                            GpuCurveMode.VLVL -> p.stockEff?.toFloat()
                        }
                    } else if (hasDraftChanges) {
                        when (effectiveMode) {
                            GpuCurveMode.MV -> p.sourceHiMv?.toFloat()
                            GpuCurveMode.RANK -> p.sourceRank?.toFloat()
                            GpuCurveMode.VLVL -> p.sourceEff?.toFloat()
                        }
                    } else null
                    if (baseVal != null) rawBase += i to baseVal

                    if (hasStockCurve && hasDraftChanges) {
                        val srcVal = when (effectiveMode) {
                            GpuCurveMode.MV -> p.sourceHiMv?.toFloat()
                            GpuCurveMode.RANK -> p.sourceRank?.toFloat()
                            GpuCurveMode.VLVL -> p.sourceEff?.toFloat()
                        }
                        if (srcVal != null) rawSource += i to srcVal
                    }
                }

                val fitPureStock = fitSmoothSeries(rawPureStock)
                val fitBase = fitSmoothSeries(rawBase)
                val fitSource = fitSmoothSeries(rawSource)
                var fitActive = fitSmoothSeries(rawActive)

                // Keep fitted undervolt/overvolt curve from falsely crossing baseline when raw data never crosses
                val rawBaseMap = rawBase.toMap()
                val rawActMap = rawActive.toMap()
                val fitBaseMap = fitBase.toMap()
                val shared = points.indices.filter { it in rawBaseMap && it in rawActMap && it in fitBaseMap }
                if (shared.isNotEmpty()) {
                    val allLe = shared.all { rawActMap.getValue(it) <= rawBaseMap.getValue(it) }
                    val allGe = shared.all { rawActMap.getValue(it) >= rawBaseMap.getValue(it) }
                    if (allLe) {
                        fitActive = fitActive.map { (idx, v) ->
                            val bv = fitBaseMap[idx]
                            idx to if (bv != null) minOf(v, bv) else v
                        }
                    } else if (allGe) {
                        fitActive = fitActive.map { (idx, v) ->
                            val bv = fitBaseMap[idx]
                            idx to if (bv != null) maxOf(v, bv) else v
                        }
                    }
                }

                FittedCurveSeries(
                    rawPureStock = rawPureStock,
                    rawBase = rawBase,
                    rawActive = rawActive,
                    fitPureStock = fitPureStock,
                    fitBase = fitBase,
                    fitSource = fitSource,
                    fitActive = fitActive,
                )
            }

            fun pickNearestRow(touchY: Float, totalHeight: Float) {
                val ch = (totalHeight - padTopPx - padBottomPx).coerceAtLeast(1f)
                val raw = ((padTopPx + ch - touchY) / ch) * (points.size - 1)
                selectedIndex = raw.roundToInt().coerceIn(0, points.lastIndex)
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeightDp)
                    .pointerInput(points.size, padTopPx, padBottomPx) {
                        detectTapGestures { offset ->
                            pickNearestRow(offset.y, size.height.toFloat())
                        }
                    },
            ) {
                val cw = (size.width - padLeftPx - padRightPx).coerceAtLeast(1f)
                val ch = (size.height - padTopPx - padBottomPx).coerceAtLeast(1f)
                fun yOf(i: Int): Float = padTopPx + ch - (i.toFloat() / (points.size - 1)) * ch

                val allX = buildList {
                    for ((_, v) in curveSeries.rawActive) add(v)
                    for ((_, v) in curveSeries.rawBase) add(v)
                    for ((_, v) in curveSeries.rawPureStock) add(v)
                    for ((_, v) in curveSeries.fitActive) add(v)
                    for ((_, v) in curveSeries.fitBase) add(v)
                    for ((_, v) in curveSeries.fitPureStock) add(v)
                    if (livePlotMv != null) add(livePlotMv.toFloat())
                }
                val rawMinX = allX.minOrNull() ?: 0f
                val rawMaxX = allX.maxOrNull() ?: 1f
                val spanX = (rawMaxX - rawMinX).coerceAtLeast(1f)
                val minX = rawMinX - spanX * 0.05f
                val maxX = rawMaxX + spanX * 0.06f
                fun xOf(v: Float): Float = padLeftPx + ((v - minX) / (maxX - minX)) * cw

                val axisY = padTopPx + ch
                val dashedGrid = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))

                // Vertical dashed gridlines + X-axis voltage corner labels
                val xTicks: List<Pair<Float, String>> = if (effectiveRankMode && corners != null) {
                    val avail = corners.availableLevels
                    val loRank = rawMinX.roundToInt().coerceAtLeast(1)
                    val hiRank = rawMaxX.roundToInt().coerceAtMost(avail.size)
                    val count = 5
                    (0..count).map { step ->
                        val r = (loRank + (hiRank - loRank) * step / count.toFloat()).roundToInt()
                            .coerceIn(1, avail.size)
                        r.toFloat() to "L$r(${avail[r - 1]})"
                    }.distinctBy { it.first }
                } else {
                    val count = 5
                    (0..count).map { step ->
                        val v = rawMinX + spanX * step / count.toFloat()
                        val lbl = if (effectiveMode == GpuCurveMode.MV) "${v.roundToInt()}mV" else v.roundToInt().toString()
                        v to lbl
                    }.distinctBy { it.second }
                }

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
                    if (effectiveRankMode) {
                        val labelY = axisY + 12.dp.toPx()
                        drawContext.canvas.nativeCanvas.apply {
                            save()
                            rotate(-32f, x, labelY)
                            drawText(label, x + 4.dp.toPx(), labelY, xLabelPaint)
                            restore()
                        }
                    } else {
                        drawContext.canvas.nativeCanvas.drawText(
                            label,
                            x,
                            axisY + 15.dp.toPx(),
                            xLabelPaint,
                        )
                    }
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

                // Every single GPU frequency row: horizontal subtle guide + crisp Y-axis label
                points.forEachIndexed { i, p ->
                    val y = yOf(i)
                    drawLine(
                        color = gridColor.copy(alpha = 0.28f),
                        start = Offset(padLeftPx, y),
                        end = Offset(size.width - padRightPx, y),
                        strokeWidth = 1.dp.toPx(),
                    )
                    drawLine(
                        color = onSurfaceVariant.copy(alpha = 0.55f),
                        start = Offset(padLeftPx - 3.dp.toPx(), y),
                        end = Offset(padLeftPx, y),
                        strokeWidth = 1.dp.toPx(),
                    )
                    val paint = if (i == safeIndex) yLabelPaintActive else yLabelPaintNormal
                    drawContext.canvas.nativeCanvas.drawText(
                        p.labelMhz,
                        padLeftPx - 6.dp.toPx(),
                        y + paint.textSize * 0.35f,
                        paint,
                    )
                }

                // Map fitted & raw series into screen coordinates (X = voltage, Y = frequency)
                val pureStockFitPts = curveSeries.fitPureStock.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val baseFitPts = curveSeries.fitBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val sourceFitPts = curveSeries.fitSource.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val activeFitPts = curveSeries.fitActive.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val pureStockRealPts = curveSeries.rawPureStock.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val baseRealPts = curveSeries.rawBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val activeRealPts = curveSeries.rawActive.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }

                // Smooth shaded undervolt band between fitted baseline and fitted active curves
                val baseFitByIdx = baseFitPts.toMap()
                val actFitByIdx = activeFitPts.toMap()
                val sharedIndices = points.indices.filter { it in baseFitByIdx && it in actFitByIdx }
                if (sharedIndices.size >= 2) {
                    drawSmoothBandBetween(
                        firstCurve = sharedIndices.map { baseFitByIdx.getValue(it) },
                        secondCurve = sharedIndices.map { actFitByIdx.getValue(it) },
                        color = activeColor.copy(alpha = 0.14f),
                    )
                }

                // Horizontal active crosshair for selected frequency
                val guideY = yOf(safeIndex)
                drawLine(
                    color = onSurfaceVariant.copy(alpha = 0.65f),
                    start = Offset(padLeftPx, guideY),
                    end = Offset(size.width - padRightPx, guideY),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                )

                // Draw smooth fitted curves: optional pure-stock (Key 7 off) -> baseline -> optional source -> active
                if (pureStockFitPts.size >= 2) {
                    drawSmoothCurvePath(
                        pureStockFitPts.map { it.second },
                        pureStockColor,
                        1.8f,
                        PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                    )
                }
                drawSmoothCurvePath(baseFitPts.map { it.second }, baselineColor, 2.0f)
                if (sourceFitPts.size >= 2) {
                    drawSmoothCurvePath(
                        sourceFitPts.map { it.second },
                        sourceOverlayColor.copy(alpha = 0.75f),
                        1.8f,
                        PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())),
                    )
                }
                drawSmoothCurvePath(activeFitPts.map { it.second }, activeColor, 2.5f)

                // Draw subtle actual discrete scatter points, with crisp highlight on selected frequency
                for ((idx, pt) in pureStockRealPts) {
                    if (idx == safeIndex) continue
                    val r = 1.8.dp.toPx()
                    drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.7.dp.toPx(), center = pt)
                    drawCircle(color = pureStockColor.copy(alpha = 0.55f), radius = r, center = pt)
                }
                for ((idx, pt) in baseRealPts) {
                    if (idx == safeIndex) continue
                    val r = 2.0.dp.toPx()
                    drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.8.dp.toPx(), center = pt)
                    drawCircle(color = baselineColor.copy(alpha = 0.60f), radius = r, center = pt)
                }
                for ((idx, pt) in activeRealPts) {
                    if (idx == safeIndex) continue
                    val r = 2.2.dp.toPx()
                    drawCircle(color = surfaceColor.copy(alpha = 0.85f), radius = r + 0.8.dp.toPx(), center = pt)
                    drawCircle(color = activeColor.copy(alpha = 0.65f), radius = r, center = pt)
                }
                pureStockRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    val r = 3.8.dp.toPx()
                    drawCircle(color = surfaceColor, radius = r + 1.2.dp.toPx(), center = pt)
                    drawCircle(color = pureStockColor, radius = r, center = pt)
                }
                baseRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    val r = 4.2.dp.toPx()
                    drawCircle(color = surfaceColor, radius = r + 1.4.dp.toPx(), center = pt)
                    drawCircle(color = baselineColor, radius = r, center = pt)
                }
                activeRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    val r = 4.8.dp.toPx()
                    drawCircle(color = surfaceColor, radius = r + 1.4.dp.toPx(), center = pt)
                    drawCircle(color = activeColor, radius = r, center = pt)
                }
                if (livePlotMv != null && liveRowIndex != null) {
                    val livePt = Offset(xOf(livePlotMv.toFloat()), yOf(liveRowIndex))
                    activeRealPts.firstOrNull { it.first == liveRowIndex }?.second?.let { planPt ->
                        drawLine(
                            color = liveMarkerColor.copy(alpha = 0.72f),
                            start = livePt,
                            end = planPt,
                            strokeWidth = 1.6.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())),
                        )
                    }
                    val innerR = 4.2.dp.toPx()
                    if (liveActiveMv != null) {
                        drawCircle(color = liveMarkerColor.copy(alpha = 0.24f), radius = 7.5.dp.toPx(), center = livePt)
                        drawCircle(color = surfaceColor, radius = innerR + 1.4.dp.toPx(), center = livePt)
                        drawCircle(color = liveMarkerColor, radius = innerR, center = livePt)
                    } else {
                        drawCircle(color = surfaceColor, radius = innerR + 1.0.dp.toPx(), center = livePt)
                        drawCircle(color = liveMarkerColor, radius = innerR, center = livePt, style = Stroke(width = 2.dp.toPx()))
                    }
                }
            }

            Text(
                text = when (effectiveMode) {
                    GpuCurveMode.MV -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：GFX 上限电压 mV，越靠左越低）"
                    GpuCurveMode.RANK -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：GFX 电压档，越靠左电压越低）"
                    GpuCurveMode.VLVL -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：GFX vlvl 请求值）"
                },
                style = MaterialTheme.typography.labelSmall,
                color = onSurfaceVariant,
            )
        }
    }
}

private data class FittedCurveSeries(
    val rawPureStock: List<Pair<Int, Float>>,
    val rawBase: List<Pair<Int, Float>>,
    val rawActive: List<Pair<Int, Float>>,
    val fitPureStock: List<Pair<Int, Float>>,
    val fitBase: List<Pair<Int, Float>>,
    val fitSource: List<Pair<Int, Float>>,
    val fitActive: List<Pair<Int, Float>>,
)

@Composable
private fun BatchShiftDialog(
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
private fun ExportResultDialog(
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
private fun LevelDialog(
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
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                        Text("草稿电压档 ${value.voltageLevel}，原厂标定对应 ${factory.voltageLevel}",
                            style = MaterialTheme.typography.bodySmall)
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
private fun SelectValue(label: String, value: Long, choices: List<Long>, format: (Long) -> String, onChange: (Long) -> Unit) {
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
private fun NumberDialog(title: String, choices: List<Long>, format: (Long) -> String, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(Modifier.heightIn(max = 310.dp).verticalScroll(rememberScrollState())) {
            for (value in choices) TextButton(onClick = { onPick(value) }, modifier = Modifier.fillMaxWidth()) {
                Text(format(value), Modifier.fillMaxWidth())
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun AuxiliaryTables(
    tables: List<GpuAuxTable>, image: GpuVendorBoot, draft: GpuDraft, editable: Boolean,
    onChange: (GpuTableId, Int, Long) -> Unit,
) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (tables.isEmpty()) item { Text("当前设备树没有这类调参表") }
        for (table in tables) {
            val entries = image.values(draft, table.id)
            item { Text(table.id.label, style = MaterialTheme.typography.titleLarge) }
            itemsIndexed(entries, key = { i, _ -> "${table.id}:$i" }) { index, value ->
                val clock = table.id == GpuTableId.GMU_CLOCKS
                val frequency = clock && index % 2 == 0
                val label = if (clock) {
                    "P${index / 2} " + if (frequency) "频率" else "电压档位"
                } else "索引 $index"
                val choices = if (editable) image.tableChoices(table.id, entries, index) else emptyList()
                SelectValue(label, value, choices, { if (frequency) "${mhz(it)} MHz" else it.toString() }) {
                    onChange(table.id, index, it)
                }
            }
        }
    }
}

@Composable
private fun StressPanel(state: GpuEditorState, model: GpuEditorViewModel) {
    var seconds by rememberSaveable { mutableIntStateOf(30) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("GPU 稳定性测试", style = MaterialTheme.typography.titleLarge)
        Text("用当前运行配置离屏渲染，并定期核对回读图样。", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (duration in listOf(10, 30, 60, 180)) {
                FilterChip(selected = seconds == duration, onClick = { seconds = duration },
                    enabled = !state.stressRunning, label = { Text("$duration 秒") })
            }
        }
        if (state.stressRunning) Button(onClick = model::stopStress) { Text("停止测试") }
        else Button(onClick = { model.startStress(seconds) }, enabled = !state.busy) { Text("开始测试") }

        state.stressStats?.let { result ->
            Text(result.renderer, style = MaterialTheme.typography.titleSmall)
            Text("${result.elapsedSeconds} 秒 · ${result.frames} 帧 · ${decimal(result.fps)} FPS")
            Text("最慢一帧 ${decimal(result.worstFrameMs)} ms · 已核对 ${result.verifiedSamples} 个样本")
        }
        state.stressMessage?.let { Text(it) }
    }
}

private fun describe(image: GpuVendorBoot, draft: GpuDraft): List<String> = buildList {
    for ((bin, rows) in draft.bins.toSortedMap()) {
        val original = image.rows(GpuDraft(), bin)
        val old = original.associateBy { it.value.frequencyHz }
        val new = rows.associateBy { it.value.frequencyHz }
        add("表 $bin · ${original.size} → ${rows.size} 个档位")
        for (before in original) if (before.value.frequencyHz !in new) add("移除 ${mhz(before.value.frequencyHz)} MHz")
        for (after in rows) {
            val hz = after.value.frequencyHz
            val before = old[hz]
            if (before == after) continue
            val beforeLevel = before?.value?.voltageLevel
            val voltage = if (beforeLevel == null) "新增档位 ${after.value.voltageLevel}"
                else if (beforeLevel != after.value.voltageLevel) "电压档位 $beforeLevel → ${after.value.voltageLevel}" else ""
            val beforeBus = before?.value?.bus
            val afterBus = after.value.bus
            val bus = if (afterBus != null && beforeBus != afterBus) {
                val start = beforeBus?.let { "${it.minimum}/${it.target}/${it.maximum} → " }.orEmpty()
                "DDR $start${afterBus.minimum}/${afterBus.target}/${afterBus.maximum}"
            } else ""
            val beforeAcd = before?.value?.acdLevel
            val afterAcd = after.value.acdLevel
            val acd = if (beforeAcd != afterAcd) {
                val factory = image.factoryAcd(bin, hz)
                val context = if (factory != null && afterAcd == factory.code &&
                    after.value.voltageLevel != factory.voltageLevel) {
                    "（草稿电压档 ${after.value.voltageLevel}，原厂 ${factory.voltageLevel}）"
                } else ""
                "ACD ${acdLabel(beforeAcd)} → ${acdLabel(afterAcd)}$context"
            } else ""
            val info = listOf(voltage, bus, acd).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "频点来源已更改" }
            add("${mhz(hz)} MHz · $info")
        }
    }
    for ((id, target) in draft.tables) {
        val before = image.values(GpuDraft(), id)
        add(id.label)
        for ((i, value) in target.withIndex()) if (value != before[i]) {
            val clock = id == GpuTableId.GMU_CLOCKS
            val frequency = clock && i % 2 == 0
            val name = if (clock) "P${i / 2} " + if (frequency) "频率" else "档位" else "索引 $i"
            add(if (frequency) "$name ${mhz(before[i])} → ${mhz(value)} MHz" else "$name ${before[i]} → $value")
        }
    }
    if (isEmpty()) add("配置与当前源镜像一致")
}

private fun mhz(hz: Long): String = BigDecimal.valueOf(hz, 6).stripTrailingZeros().toPlainString()
private fun decimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
private fun acdLabel(value: Long?): String = when (value) {
    null -> "未配置"
    0L -> "关闭"
    else -> "0x" + value.toString(16).padStart(8, '0')
}

