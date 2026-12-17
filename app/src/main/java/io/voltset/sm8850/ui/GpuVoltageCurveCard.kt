package io.voltset.sm8850.ui

import android.graphics.Paint as AndroidPaint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.voltset.sm8850.core.CprRailTable
import io.voltset.sm8850.core.GfxVoltageBreakdown
import io.voltset.sm8850.core.GpuRow
import io.voltset.sm8850.core.GpuVoltageCorners
import io.voltset.sm8850.core.RailVoltage
import io.voltset.sm8850.core.decomposeGfxVoltage
import io.voltset.sm8850.core.findNearestGpuFreqIndex
import kotlin.math.roundToInt

internal enum class GpuCurveMode(val label: String) {
    MV("按电压"),
    RANK("按档位"),
    VLVL("按数值"),
}

internal data class CurveChartPoint(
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
    val breakdown: GfxVoltageBreakdown? = null,
)

internal data class FittedCurveSeries(
    val rawPureStock: List<Pair<Int, Float>>,
    val rawBase: List<Pair<Int, Float>>,
    val rawActive: List<Pair<Int, Float>>,
    val fitPureStock: List<Pair<Int, Float>>,
    val fitBase: List<Pair<Int, Float>>,
    val fitSource: List<Pair<Int, Float>>,
    val fitActive: List<Pair<Int, Float>>,
)

internal fun buildGpuFittedCurveSeries(
    points: List<CurveChartPoint>,
    effectiveMode: GpuCurveMode,
    hasStockCurve: Boolean,
    hasDraftChanges: Boolean,
    showPureStockOnChart: Boolean,
): FittedCurveSeries {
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
    val fitActive = clampFittedSeriesToBaseline(
        rawBase = rawBase,
        rawActive = rawActive,
        fitBase = fitBase,
        fitActive = fitSmoothSeries(rawActive),
    )

    return FittedCurveSeries(
        rawPureStock = rawPureStock,
        rawBase = rawBase,
        rawActive = rawActive,
        fitPureStock = fitPureStock,
        fitBase = fitBase,
        fitSource = fitSource,
        fitActive = fitActive,
    )
}

internal fun buildGpuCurveXTicks(
    effectiveMode: GpuCurveMode,
    xRange: CurveAxisRange,
    availableLevels: List<Int>?,
): List<Pair<Float, String>> = if (effectiveMode == GpuCurveMode.RANK && !availableLevels.isNullOrEmpty()) {
    val loRank = xRange.rawMin.roundToInt().coerceAtLeast(1)
    val hiRank = xRange.rawMax.roundToInt().coerceAtMost(availableLevels.size)
    val count = 5
    (0..count).map { step ->
        val r = (loRank + (hiRank - loRank) * step / count.toFloat()).roundToInt()
            .coerceIn(1, availableLevels.size)
        r.toFloat() to "L$r(${availableLevels[r - 1]})"
    }.distinctBy { it.first }
} else {
    val count = 5
    (0..count).map { step ->
        val v = xRange.rawMin + xRange.span * step / count.toFloat()
        val lbl = if (effectiveMode == GpuCurveMode.MV) "${v.roundToInt()}mV" else v.roundToInt().toString()
        v to lbl
    }.distinctBy { it.second }
}

@Composable
internal fun GpuVoltageCurveCard(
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
                createChartTextPaint(
                    color = onSurfaceVariant,
                    textSizePx = with(density) { (if (points.size >= 20) 9.5f else 10.5f).sp.toPx() },
                    align = AndroidPaint.Align.RIGHT,
                )
            }
            val yLabelPaintActive = remember(onSurface, density, points.size) {
                createChartTextPaint(
                    color = onSurface,
                    textSizePx = with(density) { (if (points.size >= 20) 10f else 11f).sp.toPx() },
                    align = AndroidPaint.Align.RIGHT,
                    bold = true,
                )
            }
            val xLabelPaint = remember(onSurfaceVariant, density, effectiveRankMode) {
                createChartTextPaint(
                    color = onSurfaceVariant,
                    textSizePx = with(density) { (if (effectiveRankMode) 9.5f else 10.5f).sp.toPx() },
                    align = if (effectiveRankMode) AndroidPaint.Align.RIGHT else AndroidPaint.Align.CENTER,
                )
            }

            val padLeftPx = with(density) { 44.dp.toPx() }
            val padRightPx = with(density) { 14.dp.toPx() }
            val padTopPx = with(density) { 12.dp.toPx() }
            val padBottomPx = with(density) { (if (effectiveRankMode) 42.dp else 26.dp).toPx() }
            val chartHeightDp = (points.size * 16 + if (effectiveRankMode) 58 else 42).coerceIn(240, 420).dp

            val curveSeries = remember(points, effectiveMode, hasStockCurve, hasDraftChanges, showPureStockOnChart) {
                buildGpuFittedCurveSeries(
                    points = points,
                    effectiveMode = effectiveMode,
                    hasStockCurve = hasStockCurve,
                    hasDraftChanges = hasDraftChanges,
                    showPureStockOnChart = showPureStockOnChart,
                )
            }
            val yLabels = remember(points) { points.map { it.labelMhz } }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeightDp)
                    .pointerInput(points.size, padTopPx, padBottomPx) {
                        detectTapGestures { offset ->
                            val plot = CurvePlotArea(
                                padLeftPx = padLeftPx,
                                padRightPx = padRightPx,
                                padTopPx = padTopPx,
                                padBottomPx = padBottomPx,
                                widthPx = size.width.toFloat(),
                                heightPx = size.height.toFloat(),
                            )
                            selectedIndex = plot.pickNearestRowIndex(offset.y, points.size)
                        }
                    },
            ) {
                val plot = CurvePlotArea(
                    padLeftPx = padLeftPx,
                    padRightPx = padRightPx,
                    padTopPx = padTopPx,
                    padBottomPx = padBottomPx,
                    widthPx = size.width,
                    heightPx = size.height,
                )

                val allX = buildList {
                    for ((_, v) in curveSeries.rawActive) add(v)
                    for ((_, v) in curveSeries.rawBase) add(v)
                    for ((_, v) in curveSeries.rawPureStock) add(v)
                    for ((_, v) in curveSeries.fitActive) add(v)
                    for ((_, v) in curveSeries.fitBase) add(v)
                    for ((_, v) in curveSeries.fitPureStock) add(v)
                    if (livePlotMv != null) add(livePlotMv.toFloat())
                }
                val xRange = computeCurveXRange(allX, minSpan = 1f, padLowRatio = 0.05f, padHighRatio = 0.06f)
                val xTicks = buildGpuCurveXTicks(effectiveMode, xRange, corners?.availableLevels)

                drawCurveAxesAndGrid(
                    plot = plot,
                    xRange = xRange,
                    xTicks = xTicks,
                    yLabels = yLabels,
                    selectedIndex = safeIndex,
                    gridColor = gridColor,
                    tickColor = onSurfaceVariant,
                    xLabelPaint = xLabelPaint,
                    yLabelPaintNormal = yLabelPaintNormal,
                    yLabelPaintActive = yLabelPaintActive,
                    rotateXLabels = effectiveRankMode,
                )

                fun ptOf(i: Int, v: Float): Offset =
                    Offset(plot.xOfValue(v, xRange.min, xRange.max), plot.yOfIndex(i, points.size))

                // Map fitted & raw series into screen coordinates (X = voltage, Y = frequency)
                val pureStockFitPts = curveSeries.fitPureStock.map { (i, v) -> i to ptOf(i, v) }
                val baseFitPts = curveSeries.fitBase.map { (i, v) -> i to ptOf(i, v) }
                val sourceFitPts = curveSeries.fitSource.map { (i, v) -> i to ptOf(i, v) }
                val activeFitPts = curveSeries.fitActive.map { (i, v) -> i to ptOf(i, v) }
                val pureStockRealPts = curveSeries.rawPureStock.map { (i, v) -> i to ptOf(i, v) }
                val baseRealPts = curveSeries.rawBase.map { (i, v) -> i to ptOf(i, v) }
                val activeRealPts = curveSeries.rawActive.map { (i, v) -> i to ptOf(i, v) }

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
                drawHorizontalCrosshair(plot, plot.yOfIndex(safeIndex, points.size), onSurfaceVariant)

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
                    drawOutlinedScatterPoint(pt, 1.8f, pureStockColor.copy(alpha = 0.55f), surfaceColor.copy(alpha = 0.85f), 0.7f)
                }
                for ((idx, pt) in baseRealPts) {
                    if (idx == safeIndex) continue
                    drawOutlinedScatterPoint(pt, 2.0f, baselineColor.copy(alpha = 0.60f), surfaceColor.copy(alpha = 0.85f), 0.8f)
                }
                for ((idx, pt) in activeRealPts) {
                    if (idx == safeIndex) continue
                    drawOutlinedScatterPoint(pt, 2.2f, activeColor.copy(alpha = 0.65f), surfaceColor.copy(alpha = 0.85f), 0.8f)
                }
                pureStockRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    drawOutlinedScatterPoint(pt, 3.8f, pureStockColor, surfaceColor, 1.2f)
                }
                baseRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    drawOutlinedScatterPoint(pt, 4.2f, baselineColor, surfaceColor, 1.4f)
                }
                activeRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                    drawOutlinedScatterPoint(pt, 4.8f, activeColor, surfaceColor, 1.4f)
                }
                if (livePlotMv != null && liveRowIndex != null) {
                    val livePt = ptOf(liveRowIndex, livePlotMv.toFloat())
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
                        drawOutlinedScatterPoint(livePt, 4.2f, liveMarkerColor, surfaceColor, 1.4f)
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
