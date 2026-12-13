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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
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
import io.voltset.sm8850.core.GpuAuxTable
import io.voltset.sm8850.core.GpuDraft
import io.voltset.sm8850.core.GpuLevelValue
import io.voltset.sm8850.core.GpuRow
import io.voltset.sm8850.core.GpuTableId
import io.voltset.sm8850.core.GpuVendorBoot
import io.voltset.sm8850.core.GpuVoltageCorners
import io.voltset.sm8850.core.GpuVoltageScore
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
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
    val bin = image.bins.firstOrNull { it.index == state.selectedBin } ?: image.bins.first()
    val reference = if (state.useLocalBaseline && state.localBaseline != null) {
        state.localBaseline
    } else {
        snapshot.voltageReference ?: state.localBaseline
    }
    val stockLevels = reference?.levelsFor(bin.speedBin)
    val voltageCorners = snapshot.voltageCorners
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
                        Text("${rows.count { it.value.frequencyHz > 0 }} 个频点 · 芯片分档 ${bin.speedBin ?: "默认"}",
                            style = MaterialTheme.typography.bodySmall)
                        val acd = when (snapshot.runtimeAcd) {
                            true -> "开启"
                            false -> "关闭"
                            null -> "驱动未报告"
                        }
                        Text("运行 ACD · $acd", style = MaterialTheme.typography.bodySmall)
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
                        val sharedFrequencies = reference?.voltages?.containsKey(bin.speedBin) == false
                        VoltageScoreCard(
                            reference = reference,
                            source = sourceScore,
                            draft = draftScore,
                            sharedFrequencies = sharedFrequencies,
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
                                    if (point != null) {
                                        val difference = when {
                                            point.reduction > 0 -> "低 ${point.reduction} 档"
                                            point.reduction < 0 -> "高 ${-point.reduction} 档"
                                            else -> "同档"
                                        }
                                        Text("基准 GFX ${point.factoryLevel} · $difference", style = MaterialTheme.typography.labelSmall)
                                    } else if (hz > 0 && stockLevels != null) {
                                        if (hz !in stockLevels) {
                                            Text("基准表无同频点", style = MaterialTheme.typography.labelSmall)
                                        } else if (voltageCorners != null) {
                                            Text("有效 GFX 档位暂无匹配基准", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(row.value.voltageLevel.toString(), style = MaterialTheme.typography.titleMedium)
                                    if (hz > 0 && effective != null) {
                                        Text("GFX $effective", style = MaterialTheme.typography.labelSmall)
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
    sharedFrequencies: Boolean,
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
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("GPU 电压评分", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (canSaveLocalBaseline) {
                    TextButton(onClick = onSaveLocalBaseline) {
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
                    if (reference == null) "当前芯片平台暂无评分基准（可点击右上角保存本机镜像为基准）" else "未读到 GFX 电压档位表",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    VoltageScoreSection("当前镜像", source)
                    draft?.let { VoltageScoreSection("草稿", it) }
                }
                val label = if (useLocalBaseline) "本机" else if (sharedFrequencies) "通用基准" else "基准"
                Text("$label ${reference.model} · ${reference.build}", style = MaterialTheme.typography.bodySmall)
                val estimated = source.estimate != null || draft?.estimate != null
                Text(
                    if (estimated) "基准 100 分 · 曲线按重叠频段的 GFX 档差积分"
                    else "基准 100 分 · 同频 GFX 档差按全部基准频点平均",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun VoltageScoreSection(title: String, report: GpuVoltageScore) {
    val estimate = report.estimate
    Text(title, style = MaterialTheme.typography.labelMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        VoltageScoreValue(
            "同频评分",
            report.exactScore,
            "可比频点 ${report.points.size}/${report.stockFrequencyCount}",
            Modifier.weight(1f),
        )
        VoltageScoreValue(
            "曲线估算",
            estimate?.score,
            if (estimate == null) "暂无可比频段"
            else String.format(Locale.ROOT, "重叠覆盖 %.1f%%", estimate.coverage * 100),
            Modifier.weight(1f),
        )
    }
}

@Composable
private fun VoltageScoreValue(title: String, score: Double?, coverage: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.labelMedium)
        Text(
            score?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(coverage, style = MaterialTheme.typography.labelSmall)
    }
}

private data class CurveChartPoint(
    val freqHz: Long,
    val labelMhz: String,
    val stockReq: Long?,
    val stockEff: Int?,
    val stockRank: Int?,
    val sourceReq: Long?,
    val sourceEff: Int?,
    val sourceRank: Int?,
    val activeReq: Long,
    val activeEff: Int,
    val activeRank: Int?,
)

@Composable
private fun GpuVoltageCurveCard(
    binIndex: Int,
    sourceRows: List<GpuRow>,
    draftRows: List<GpuRow>,
    stockLevels: Map<Long, Long>?,
    voltageCorners: GpuVoltageCorners?,
    referenceCorners: GpuVoltageCorners?,
) {
    val corners = voltageCorners ?: referenceCorners
    val activeRows = remember(draftRows) {
        draftRows.map { it.value }.filter { it.frequencyHz > 0L }.sortedBy { it.frequencyHz }
    }
    if (activeRows.size < 2) return

    val hasDraftChanges = remember(sourceRows, draftRows) {
        draftRows.map { it.value.frequencyHz to it.value.voltageLevel } !=
            sourceRows.map { it.value.frequencyHz to it.value.voltageLevel }
    }
    val sourceByFreq = remember(sourceRows) {
        sourceRows.map { it.value }.filter { it.frequencyHz > 0L }.associateBy { it.frequencyHz }
    }

    val points = remember(activeRows, sourceByFreq, stockLevels, corners) {
        activeRows.map { active ->
            val hz = active.frequencyHz
            val stkReq = stockLevels?.get(hz)
            val stkResolved = stkReq?.let { corners?.resolve(it) }
            val srcReq = sourceByFreq[hz]?.voltageLevel
            val srcResolved = srcReq?.let { corners?.resolve(it) }
            val actResolved = corners?.resolve(active.voltageLevel)
            CurveChartPoint(
                freqHz = hz,
                labelMhz = mhz(hz),
                stockReq = stkReq,
                stockEff = stkResolved?.level ?: stkReq?.toInt(),
                stockRank = stkResolved?.index?.plus(1),
                sourceReq = srcReq,
                sourceEff = srcResolved?.level ?: srcReq?.toInt(),
                sourceRank = srcResolved?.index?.plus(1),
                activeReq = active.voltageLevel,
                activeEff = actResolved?.level ?: active.voltageLevel.toInt(),
                activeRank = actResolved?.index?.plus(1),
            )
        }
    }

    val hasStockCurve = remember(points) { points.count { it.stockEff != null } >= 2 }
    val supportsRankMode = remember(points, corners) {
        corners != null && points.all { it.activeRank != null }
    }

    var rankMode by rememberSaveable(supportsRankMode) { mutableStateOf(supportsRankMode) }
    val effectiveRankMode = rankMode && supportsRankMode
    var selectedIndex by remember(binIndex, points.size) { mutableIntStateOf(points.lastIndex) }
    val safeIndex = selectedIndex.coerceIn(0, points.lastIndex)
    val selected = points[safeIndex]

    val semantic = LocalVoltSetColors.current
    val surfaceColor = MaterialTheme.colorScheme.surface
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val baselineColor = Color(0xFFD97706) // crisp warm amber for reference curve
    val activeColor = semantic.goodAccent // vibrant emerald for undervolted curve
    val sourceOverlayColor = MaterialTheme.colorScheme.primary
    val activeLabel = if (hasDraftChanges) "草稿" else "当前镜像"
    val baselineLabel = if (hasStockCurve) "原厂基准" else "当前镜像"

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "GPU 频压曲线（${points.size} 档）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (supportsRankMode) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CurveModePill(
                            text = "按档位",
                            selected = effectiveRankMode,
                            onClick = { rankMode = true },
                        )
                        CurveModePill(
                            text = "按数值",
                            selected = !effectiveRankMode,
                            onClick = { rankMode = false },
                        )
                    }
                }
            }

            // Compact legend row
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (hasStockCurve) {
                    CurveLegendItem(color = baselineColor, label = "原厂基准")
                } else if (hasDraftChanges) {
                    CurveLegendItem(color = baselineColor, label = "当前镜像")
                }
                if (hasStockCurve && hasDraftChanges) {
                    CurveLegendItem(color = sourceOverlayColor, label = "当前镜像", dashed = true)
                }
                CurveLegendItem(color = activeColor, label = activeLabel)
            }

            // Interactive readout strip for selected frequency
            val baseRank = if (hasStockCurve) selected.stockRank else selected.sourceRank
            val baseEff = if (hasStockCurve) selected.stockEff else selected.sourceEff
            val dropSteps = if (baseRank != null && selected.activeRank != null) {
                baseRank - selected.activeRank
            } else null
            val badgeText = when {
                dropSteps != null && dropSteps > 0 -> "降 $dropSteps 档"
                dropSteps != null && dropSteps < 0 -> "升 ${-dropSteps} 档"
                dropSteps == 0 -> "同档"
                else -> null
            }
            val (badgeBg, badgeFg) = when {
                dropSteps != null && dropSteps > 0 -> semantic.goodContainer to semantic.onGoodContainer
                dropSteps != null && dropSteps < 0 -> semantic.warnContainer to semantic.onWarnContainer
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
                        if (baseEff != null && (hasStockCurve || hasDraftChanges)) {
                            append(baselineLabel)
                            append(' ')
                            append(baseEff)
                            baseRank?.let { append(" (L$it)") }
                            append(" → ")
                        }
                        append(activeLabel)
                        append(' ')
                        append(selected.activeEff)
                        selected.activeRank?.let { append(" (L$it)") }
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
                }
            }

            // Interactive Canvas chart: X-axis = Voltage corner, Y-axis = Every GPU frequency (MHz)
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

            val curveSeries = remember(points, effectiveRankMode, hasStockCurve, hasDraftChanges) {
                val rawActive = mutableListOf<Pair<Int, Float>>()
                val rawBase = mutableListOf<Pair<Int, Float>>()
                val rawSource = mutableListOf<Pair<Int, Float>>()
                points.forEachIndexed { i, p ->
                    val actVal = if (effectiveRankMode) p.activeRank?.toFloat() else p.activeEff.toFloat()
                    if (actVal != null) rawActive += i to actVal

                    val baseVal = if (hasStockCurve) {
                        if (effectiveRankMode) p.stockRank?.toFloat() else p.stockEff?.toFloat()
                    } else if (hasDraftChanges) {
                        if (effectiveRankMode) p.sourceRank?.toFloat() else p.sourceEff?.toFloat()
                    } else null
                    if (baseVal != null) rawBase += i to baseVal

                    if (hasStockCurve && hasDraftChanges) {
                        val srcVal = if (effectiveRankMode) p.sourceRank?.toFloat() else p.sourceEff?.toFloat()
                        if (srcVal != null) rawSource += i to srcVal
                    }
                }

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
                    rawBase = rawBase,
                    rawActive = rawActive,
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
                    for ((_, v) in curveSeries.fitActive) add(v)
                    for ((_, v) in curveSeries.fitBase) add(v)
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
                        v to v.roundToInt().toString()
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
                val baseFitPts = curveSeries.fitBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val sourceFitPts = curveSeries.fitSource.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val activeFitPts = curveSeries.fitActive.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val baseRealPts = curveSeries.rawBase.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }
                val activeRealPts = curveSeries.rawActive.map { (i, v) -> i to Offset(xOf(v), yOf(i)) }

                // Smooth shaded undervolt band between fitted baseline and fitted active curves
                val baseFitByIdx = baseFitPts.toMap()
                val actFitByIdx = activeFitPts.toMap()
                val sharedIndices = points.indices.filter { it in baseFitByIdx && it in actFitByIdx }
                if (sharedIndices.size >= 2) {
                    val sharedBase = sharedIndices.map { baseFitByIdx.getValue(it) }
                    val sharedAct = sharedIndices.map { actFitByIdx.getValue(it) }
                    val baseSegs = buildMonotoneCubicSegments(sharedBase)
                    val actSegs = buildMonotoneCubicSegments(sharedAct)
                    val fillPath = Path().apply {
                        moveTo(sharedBase.first().x, sharedBase.first().y)
                        for ((c1, c2, pNext) in baseSegs) {
                            cubicTo(c1.x, c1.y, c2.x, c2.y, pNext.x, pNext.y)
                        }
                        lineTo(sharedAct.last().x, sharedAct.last().y)
                        for (k in actSegs.lastIndex downTo 0) {
                            val (c1, c2, _) = actSegs[k]
                            val pPrev = sharedAct[k]
                            cubicTo(c2.x, c2.y, c1.x, c1.y, pPrev.x, pPrev.y)
                        }
                        close()
                    }
                    drawPath(fillPath, color = activeColor.copy(alpha = 0.14f))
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

                fun drawSmoothCurve(coords: List<Pair<Int, Offset>>, color: Color, widthDp: Float, effect: PathEffect? = null) {
                    if (coords.size < 2) return
                    val pts = coords.map { it.second }
                    val segs = buildMonotoneCubicSegments(pts)
                    val path = Path().apply {
                        moveTo(pts.first().x, pts.first().y)
                        for ((c1, c2, pNext) in segs) {
                            cubicTo(c1.x, c1.y, c2.x, c2.y, pNext.x, pNext.y)
                        }
                    }
                    drawPath(
                        path = path,
                        color = color,
                        style = Stroke(
                            width = widthDp.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                            pathEffect = effect,
                        ),
                    )
                }

                // Draw smooth fitted curves: baseline -> optional flashed-source overlay -> active
                drawSmoothCurve(baseFitPts, baselineColor, 2.0f)
                if (sourceFitPts.size >= 2) {
                    drawSmoothCurve(
                        sourceFitPts,
                        sourceOverlayColor.copy(alpha = 0.75f),
                        1.8f,
                        PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())),
                    )
                }
                drawSmoothCurve(activeFitPts, activeColor, 2.5f)

                // Draw subtle actual discrete scatter points, with crisp highlight on selected frequency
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
            }

            Text(
                text = "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：GFX 电压档，越靠左电压越低）",
                style = MaterialTheme.typography.labelSmall,
                color = onSurfaceVariant,
            )
        }
    }
}

private data class FittedCurveSeries(
    val rawBase: List<Pair<Int, Float>>,
    val rawActive: List<Pair<Int, Float>>,
    val fitBase: List<Pair<Int, Float>>,
    val fitSource: List<Pair<Int, Float>>,
    val fitActive: List<Pair<Int, Float>>,
)

/**
 * Endpoint-anchored Whittaker smoothing spline (second-difference penalty) that converts stepped
 * hardware voltage corners into a smooth monotonic trend curve across any number of frequency tiers.
 */
private fun fitSmoothSeries(series: List<Pair<Int, Float>>): List<Pair<Int, Float>> {
    val n = series.size
    if (n <= 2) return series
    val vals = DoubleArray(n) { series[it].second.toDouble() }
    val lam = (2.5 * (n / 18.0) * (n / 18.0)).coerceIn(0.6, 6.0)
    val endWeight = 8.0

    val a = Array(n) { DoubleArray(n) }
    val b = DoubleArray(n)
    for (i in 0 until n) {
        val w = if (i == 0 || i == n - 1) endWeight else 1.0
        a[i][i] += w
        b[i] = w * vals[i]
    }
    for (i in 1 until n - 1) {
        val idx = intArrayOf(i - 1, i, i + 1)
        val c = doubleArrayOf(1.0, -2.0, 1.0)
        for (r in 0..2) {
            for (col in 0..2) {
                a[idx[r]][idx[col]] += lam * c[r] * c[col]
            }
        }
    }

    // Gaussian elimination with partial pivoting
    for (k in 0 until n) {
        var piv = k
        var maxAbs = abs(a[k][k])
        for (r in k + 1 until n) {
            val v = abs(a[r][k])
            if (v > maxAbs) {
                maxAbs = v
                piv = r
            }
        }
        if (maxAbs < 1e-12) return series
        if (piv != k) {
            val tmpRow = a[k]
            a[k] = a[piv]
            a[piv] = tmpRow
            val tmpB = b[k]
            b[k] = b[piv]
            b[piv] = tmpB
        }
        val diag = a[k][k]
        for (r in k + 1 until n) {
            val factor = a[r][k] / diag
            if (factor == 0.0) continue
            for (c in k until n) {
                a[r][c] -= factor * a[k][c]
            }
            b[r] -= factor * b[k]
        }
    }

    val z = DoubleArray(n)
    for (i in n - 1 downTo 0) {
        var sum = b[i]
        for (j in i + 1 until n) sum -= a[i][j] * z[j]
        z[i] = sum / a[i][i]
    }

    var lo = vals[0]
    var hi = vals[0]
    for (v in vals) {
        if (v < lo) lo = v
        if (v > hi) hi = v
    }
    for (i in 0 until n) {
        z[i] = z[i].coerceIn(lo, hi)
    }

    val nonDecreasing = (0 until n - 1).all { vals[it] <= vals[it + 1] }
    val nonIncreasing = (0 until n - 1).all { vals[it] >= vals[it + 1] }
    if (nonDecreasing) {
        for (i in 1 until n) if (z[i] < z[i - 1]) z[i] = z[i - 1]
    } else if (nonIncreasing) {
        for (i in 1 until n) if (z[i] > z[i - 1]) z[i] = z[i - 1]
    }

    return List(n) { i -> series[i].first to z[i].toFloat() }
}

/**
 * Fritsch-Carlson monotone cubic Hermite spline parameterized along strictly monotonic Y,
 * returning cubic Bezier segments (c1, c2, endPoint) with C1 continuity and zero X overshoot.
 */
private fun buildMonotoneCubicSegments(points: List<Offset>): List<Triple<Offset, Offset, Offset>> {
    val n = points.size
    if (n < 2) return emptyList()
    val dy = FloatArray(n - 1) { points[it + 1].y - points[it].y }
    val d = FloatArray(n - 1) { i ->
        if (abs(dy[i]) < 1e-5f) 0f else (points[i + 1].x - points[i].x) / dy[i]
    }
    val m = FloatArray(n)
    m[0] = d[0]
    m[n - 1] = d[n - 2]
    for (i in 1 until n - 1) {
        if (d[i - 1] * d[i] <= 0f) {
            m[i] = 0f
        } else {
            val h0 = abs(dy[i - 1])
            val h1 = abs(dy[i])
            val w1 = 2f * h1 + h0
            val w2 = h1 + 2f * h0
            m[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
        }
    }
    for (i in 0 until n - 1) {
        if (abs(d[i]) < 1e-6f) {
            m[i] = 0f
            m[i + 1] = 0f
        } else {
            val alpha = m[i] / d[i]
            val beta = m[i + 1] / d[i]
            val sq = alpha * alpha + beta * beta
            if (sq > 9f) {
                val tau = 3f / sqrt(sq)
                m[i] = tau * alpha * d[i]
                m[i + 1] = tau * beta * d[i]
            }
        }
    }
    return List(n - 1) { i ->
        val p0 = points[i]
        val p1 = points[i + 1]
        val segDy = dy[i]
        val c1 = Offset(p0.x + m[i] * segDy / 3f, p0.y + segDy / 3f)
        val c2 = Offset(p1.x - m[i + 1] * segDy / 3f, p1.y - segDy / 3f)
        Triple(c1, c2, p1)
    }
}

@Composable
private fun CurveStepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
        )
    }
}

@Composable
private fun CurveModePill(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CurveLegendItem(color: Color, label: String, dashed: Boolean = false) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Canvas(Modifier.width(14.dp).height(6.dp)) {
            drawLine(
                color = color,
                start = Offset(0f, size.height / 2f),
                end = Offset(size.width, size.height / 2f),
                strokeWidth = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())) else null,
            )
        }
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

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
                SelectValue("电压档位", value.voltageLevel, levels, Long::toString) {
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

