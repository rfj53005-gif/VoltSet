package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.core.CprCornerLevel
import io.voltset.sm8850.core.CprRailOverview
import io.voltset.sm8850.core.CprRailTable
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.RailCategory
import io.voltset.sm8850.core.RailDescriptor
import io.voltset.sm8850.core.cornerMeaning
import io.voltset.sm8850.core.cornerTag
import io.voltset.sm8850.core.descriptorForRail
import java.util.Locale

private val OrderedRailCategories = listOf(
    RailCategory.MEMORY_BUS,
    RailCategory.GPU,
    RailCategory.MEDIA_AI,
    RailCategory.MODEM_LPI,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SystemPowerRailsCard(
    overview: CprRailOverview?,
    error: String?,
    liveVoltages: LiveRailVoltages?,
    modifier: Modifier = Modifier,
) {
    if (overview == null && error == null) return

    val semantic = LocalVoltSetColors.current
    var previewKey7 by rememberSaveable(overview?.key7Active) { mutableStateOf(false) }
    var selectedRailId by rememberSaveable { mutableStateOf<Int?>(null) }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (overview == null) {
                Text(
                    text = "系统电源轨计划 (XBL + QFPROM)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = error ?: "未能读取活动槽位 XBL / QFPROM 系统电源轨电压表",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                return@Column
            }

            val showComparison = overview.key7Active || previewKey7
            val (pillText, pillBg, pillFg) = if (overview.key7Active) {
                Triple(
                    "Key 7 生效 · ${overview.affectedRailCount}/${overview.rails.size} 轨降压",
                    semantic.goodContainer,
                    semantic.onGoodContainer,
                )
            } else {
                Triple(
                    "原厂熔丝 · ${overview.rails.size} 轨",
                    MaterialTheme.colorScheme.surfaceVariant,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "系统电源轨计划",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    val slotLabel = overview.slot.ifBlank { "活动槽位" }
                    val engineLabel = overview.engine.ifBlank { "CPR" }
                    Text(
                        text = String.format(
                            Locale.US,
                            "直读 xbl%s 与 QFPROM（%s · %.1f ms）；仅反映 CDT Key 7（不含 CPU OEM Set）",
                            slotLabel,
                            engineLabel,
                            overview.elapsedMs,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(pillBg)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = pillText,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontWeight = FontWeight.SemiBold,
                        color = pillFg,
                    )
                }
            }

            if (!overview.key7Active) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CurveModePill(
                        text = "当前原厂",
                        selected = !previewKey7,
                        onClick = { previewKey7 = false },
                    )
                    CurveModePill(
                        text = "预览 Key 7 变化",
                        selected = previewKey7,
                        onClick = { previewKey7 = true },
                    )
                }
            }

            val grouped = remember(overview.rails) {
                OrderedRailCategories.mapNotNull { cat ->
                    val items = overview.rails.filter { descriptorForRail(it.id, it.rawName).category == cat }
                    if (items.isEmpty()) null else cat to items
                }
            }

            for ((category, rails) in grouped) {
                Text(
                    text = category.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, semantic.subtleBorder.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        rails.forEachIndexed { idx, rail ->
                            if (idx > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                    color = semantic.subtleBorder.copy(alpha = 0.45f),
                                )
                            }
                            val liveMv = liveMvForRail(rail.id, liveVoltages)
                            SystemRailRow(
                                rail = rail,
                                showComparison = showComparison,
                                key7Active = overview.key7Active,
                                liveMv = liveMv,
                                onClick = { selectedRailId = rail.id },
                            )
                        }
                    }
                }
            }

            Text(
                text = "点击任意电源轨查看各角点（vlvl）详细电压表；闭合环轨实测电压会在 [下限, 上限] 间动态收敛。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val activeRail = overview?.let { ov ->
        selectedRailId?.let { id -> ov.rails.firstOrNull { it.id == id } }
    }
    if (overview != null && activeRail != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedRailId = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemRailDetailSheet(
                rail = activeRail,
                key7Active = overview.key7Active,
                showComparison = overview.key7Active || previewKey7,
                liveMv = liveMvForRail(activeRail.id, liveVoltages),
            )
        }
    }
}

@Composable
private fun SystemRailRow(
    rail: CprRailTable,
    showComparison: Boolean,
    key7Active: Boolean,
    liveMv: Int?,
    onClick: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    val desc = remember(rail.id, rail.rawName) { descriptorForRail(rail.id, rail.rawName) }
    val warnAccent = showComparison && desc.highlightRisk && rail.affectedLevels > 0

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(50.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = desc.code,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = desc.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                if (liveMv != null) {
                    Text(
                        text = "实测 ${liveMv}mV",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        color = Color(0xFF0284C7),
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }
            Text(
                text = desc.shortMeaning,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!showComparison) {
                Text(
                    text = "${rail.minStockMv}–${rail.maxStockMv} mV",
                    style = MaterialTheme.typography.labelMedium.merge(TabularStyle),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${rail.levels.size} 档 · ${if (rail.isClosedLoop) "闭环" else "开环"}",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val (badgeBg, badgeFg) = when {
                    rail.affectedLevels == 0 -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                    rail.hasVoltageIncrease -> semantic.dangerContainer to semantic.onDangerContainer
                    warnAccent -> semantic.warnContainer to semantic.onWarnContainer
                    else -> semantic.goodContainer to semantic.onGoodContainer
                }
                val deltaText = if (rail.affectedLevels == 0) "无变化" else rail.formatDeltaSummary()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = deltaText,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeFg,
                    )
                }
                val lo = rail.minRangeMv(key7Active)
                val hi = rail.maxRangeMv(key7Active)
                Text(
                    text = if (rail.affectedLevels == 0) "$lo–$hi mV"
                    else "${rail.minKey7Mv}–${rail.maxKey7Mv} mV · ${rail.affectedLevels}/${rail.levels.size} 档",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SystemRailDetailSheet(
    rail: CprRailTable,
    key7Active: Boolean,
    showComparison: Boolean,
    liveMv: Int?,
) {
    val semantic = LocalVoltSetColors.current
    val desc = remember(rail.id, rail.rawName) { descriptorForRail(rail.id, rail.rawName) }
    val warnAccent = showComparison && desc.highlightRisk && rail.affectedLevels > 0
    val accent = if (warnAccent) semantic.warnBorder else semantic.goodAccent
    val windowHeightDp = with(LocalDensity.current) {
        LocalWindowInfo.current.containerSize.height.toDp()
    }
    val maxSheetHeight = (windowHeightDp * 0.78f).coerceAtLeast(320.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = desc.code,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = desc.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showComparison) {
                val (badgeBg, badgeFg) = when {
                    rail.affectedLevels == 0 -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
                    rail.hasVoltageIncrease -> semantic.dangerContainer to semantic.onDangerContainer
                    warnAccent -> semantic.warnContainer to semantic.onWarnContainer
                    else -> semantic.goodContainer to semantic.onGoodContainer
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(badgeBg)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (rail.affectedLevels == 0) "无变化" else rail.formatDeltaSummary(),
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeFg,
                    )
                }
            }
        }

        Text(
            text = desc.meaning,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val stateText = when {
            key7Active -> "Key 7 已生效"
            showComparison -> "预览 Key 7 效果（当前未开启）"
            else -> "原厂（Key 7=0）"
        }
        val loopText = if (rail.isClosedLoop) "闭环 CPR" else "开环"
        val agingText = if (rail.hasAgingSensor) "含老化补偿" else "无老化传感"
        val stepMv = rail.stepUv / 1000.0
        val metaLine = buildString {
            append("$stateText · ${rail.levels.size} 档 · $loopText · $agingText · 步进 ${decimalStep(stepMv)} mV")
            if (liveMv != null) append(" · PMIC 实测 $liveMv mV")
        }
        Text(
            text = metaLine,
            style = MaterialTheme.typography.labelMedium.merge(TabularStyle),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        RailDetailChart(
            levels = rail.levels,
            showComparison = showComparison,
            accent = accent,
        )

        RailDetailTable(
            rail = rail,
            showComparison = showComparison,
            highlightRisk = warnAccent,
        )

        val hasFloorDiff = if (showComparison) rail.hasFloorDifference else rail.hasStockFloorDifference
        if (rail.isClosedLoop && hasFloorDiff) {
            Text(
                text = "此电源轨启用闭环 CPR：括号或区间表示 [硬件底线 floor, 计划上限 ceil]，轻载/低温下芯片可能进一步收敛到底线。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        desc.detailNote?.let { note ->
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = if (warnAccent) semantic.onWarnContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RailDetailChart(
    levels: List<CprCornerLevel>,
    showComparison: Boolean,
    accent: Color,
) {
    if (levels.size < 2) return
    val chartBg = MaterialTheme.colorScheme.surfaceContainer
    val baselineColor = Color(0xFFD97706)
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelStyle = MaterialTheme.typography.labelSmall.merge(TabularStyle)
    val allMv = remember(levels, showComparison) {
        if (showComparison) levels.flatMap { listOf(it.stockHiMv, it.key7HiMv) }
        else levels.map { it.stockHiMv }
    }
    val lowMv = (allMv.min() / 50) * 50
    val highMv = (((allMv.max() + 49) / 50) * 50).coerceAtLeast(lowMv + 50)
    val midMv = (lowMv + highMv) / 2

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = chartBg,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showComparison) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CurveLegendItem(color = baselineColor, label = "原厂上限", dashed = true)
                    CurveLegendItem(color = accent, label = "Key 7 上限")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.height(104.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("${highMv} mV", style = labelStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${midMv} mV", style = labelStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${lowMv} mV", style = labelStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(104.dp),
                ) {
                    val inset = 5.dp.toPx()
                    val w = (size.width - 2 * inset).coerceAtLeast(1f)
                    val h = (size.height - 2 * inset).coerceAtLeast(1f)
                    val bottomY = inset + h
                    val n = levels.size

                    for (g in 0..2) {
                        val y = inset + h * g / 2f
                        drawLine(gridColor, Offset(inset, y), Offset(inset + w, y), 1.dp.toPx())
                    }

                    fun pt(idx: Int, mv: Int): Offset {
                        val x = inset + w * idx.toFloat() / (n - 1).coerceAtLeast(1)
                        val y = inset + h * (highMv - mv).toFloat() / (highMv - lowMv).coerceAtLeast(1)
                        return Offset(x, y)
                    }

                    val primaryPath = Path()
                    val fillPath = Path()
                    val stockPath = Path()
                    levels.forEachIndexed { idx, lvl ->
                        val pStock = pt(idx, lvl.stockHiMv)
                        val pMain = pt(idx, if (showComparison) lvl.key7HiMv else lvl.stockHiMv)
                        if (idx == 0) {
                            stockPath.moveTo(pStock.x, pStock.y)
                            primaryPath.moveTo(pMain.x, pMain.y)
                            fillPath.moveTo(pMain.x, bottomY)
                            fillPath.lineTo(pMain.x, pMain.y)
                        } else {
                            stockPath.lineTo(pStock.x, pStock.y)
                            primaryPath.lineTo(pMain.x, pMain.y)
                            fillPath.lineTo(pMain.x, pMain.y)
                        }
                        if (idx == n - 1) {
                            fillPath.lineTo(pMain.x, bottomY)
                            fillPath.close()
                        }
                    }

                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(accent.copy(alpha = 0.16f), accent.copy(alpha = 0.0f)),
                            startY = inset,
                            endY = bottomY,
                        ),
                    )
                    if (showComparison) {
                        drawPath(
                            path = stockPath,
                            color = baselineColor,
                            style = Stroke(
                                width = 1.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 5f)),
                            ),
                        )
                    }
                    drawPath(
                        path = primaryPath,
                        color = accent,
                        style = Stroke(
                            width = 2.2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun RailDetailTable(
    rail: CprRailTable,
    showComparison: Boolean,
    highlightRisk: Boolean,
) {
    val semantic = LocalVoltSetColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "角点 (vlvl)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1.35f),
                )
                if (showComparison) {
                    Text(
                        text = "原厂",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.9f),
                    )
                    Text(
                        text = "Key 7",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.9f),
                    )
                    Text(
                        text = "差值",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.75f),
                    )
                } else {
                    Text(
                        text = "电压 [下限–上限]",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1.6f),
                    )
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )

            rail.levels.forEachIndexed { idx, lvl ->
                if (idx > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1.35f)) {
                        Text(
                            text = "${cornerTag(lvl.cornerId, lvl.vlvl)} (${lvl.vlvl})",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = cornerMeaning(lvl.vlvl),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showComparison) {
                        Text(
                            text = lvl.formatRangeMv(key7Active = false, includeUnit = false),
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.End,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(0.9f),
                        )
                        Text(
                            text = lvl.formatRangeMv(key7Active = true, includeUnit = false),
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(0.9f),
                        )
                        val deltaColor = when {
                            lvl.deltaHiMv > 0 -> semantic.dangerAccent
                            lvl.deltaHiMv < 0 && highlightRisk -> semantic.onWarnContainer
                            lvl.deltaHiMv < 0 -> semantic.goodAccent
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = lvl.formatDeltaHi(includeUnit = false),
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (lvl.deltaHiMv != 0) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = TextAlign.End,
                            color = deltaColor,
                            modifier = Modifier.weight(0.75f),
                        )
                    } else {
                        Text(
                            text = lvl.formatRangeMv(key7Active = false, includeUnit = true),
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1.6f),
                        )
                    }
                }
            }
        }
    }
}

private fun liveMvForRail(railId: Int, liveVoltages: LiveRailVoltages?): Int? {
    if (liveVoltages == null) return null
    val reading = when (railId) {
        CprRailOverview.RAIL_ID_GFX -> liveVoltages.gfx
        CprRailOverview.RAIL_ID_CX -> liveVoltages.cx
        CprRailOverview.RAIL_ID_MX -> liveVoltages.mx
        else -> null
    } ?: return null
    return reading.activeMv ?: reading.setMv.takeIf { it > 0 }
}

private fun decimalStep(mv: Double): String =
    if (mv == mv.toInt().toDouble()) mv.toInt().toString()
    else String.format(Locale.US, "%.1f", mv)
