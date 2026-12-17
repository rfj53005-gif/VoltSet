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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.voltset.sm8850.core.ClusterHardwareLimits
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.VoltageDiffRow
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class CpuCurveMode(val label: String) {
    VF("频压曲线"),
    DELTA("降压差值"),
    LIMITS("硬件限位"),
}

private data class CpuFittedSeries(
    val rawBase: List<Pair<Int, Float>>,
    val rawCur: List<Pair<Int, Float>>,
    val rawDelta: List<Pair<Int, Float>>,
    val fitBase: List<Pair<Int, Float>>,
    val fitCur: List<Pair<Int, Float>>,
    val fitDelta: List<Pair<Int, Float>>,
    val fitFloor: List<Pair<Int, Float>>,
    val fitCeil: List<Pair<Int, Float>>,
)

@Composable
internal fun CpuVoltageCurveCard(
    rows: List<VoltageDiffRow>,
    limits0: ClusterHardwareLimits?,
    limits1: ClusterHardwareLimits?,
    selectedClusterFilter: Int?,
    liveVoltages: LiveRailVoltages? = null,
    liveCpu0FreqKhz: Int = 0,
    liveCpu1FreqKhz: Int = 0,
) {
    val semantic = LocalVoltSetColors.current
    var localCluster by rememberSaveable { mutableIntStateOf(0) }
    val activeCluster = selectedClusterFilter ?: localCluster
    val clusterRows = remember(rows, activeCluster) {
        rows.filter { it.domain == activeCluster }.sortedBy { it.freqKhz }
    }
    if (clusterRows.size < 2) return
    val limits = if (activeCluster == 0) limits0 else limits1
    val liveRail = if (activeCluster == 0) liveVoltages?.apc0 else liveVoltages?.apc1
    val liveFreqKhz = if (activeCluster == 0) liveCpu0FreqKhz else liveCpu1FreqKhz
    val liveActiveMv = liveRail?.activeMv
    val liveRowIndex = remember(clusterRows, liveFreqKhz) {
        if (liveFreqKhz <= 0) {
            null
        } else {
            val target = liveFreqKhz.toLong()
            var bestIdx = -1
            var bestDiff = Long.MAX_VALUE
            clusterRows.forEachIndexed { idx, row ->
                val d = abs(row.freqKhz - target)
                if (d < bestDiff) {
                    bestDiff = d
                    bestIdx = idx
                }
            }
            bestIdx.takeIf { it >= 0 && bestDiff <= 15_000L }
        }
    }
    val liveMarkerColor = Color(0xFF0EA5E9)

    val hasBaseline = remember(clusterRows) { clusterRows.count { it.baselineMv != null } >= 2 }
    val hasDelta = remember(clusterRows) { clusterRows.count { it.deltaMv != null } >= 2 }
    val hasLimits = remember(clusterRows, limits) {
        clusterRows.count { limits?.limitsByFreqKhz?.containsKey(it.freqKhz) == true } >= 2
    }

    var mode by rememberSaveable { mutableStateOf(CpuCurveMode.VF) }
    val effectiveMode = when (mode) {
        CpuCurveMode.DELTA -> if (hasDelta) CpuCurveMode.DELTA else CpuCurveMode.VF
        CpuCurveMode.LIMITS -> if (hasLimits) CpuCurveMode.LIMITS else CpuCurveMode.VF
        CpuCurveMode.VF -> CpuCurveMode.VF
    }

    var selectedIndex by remember(activeCluster, clusterRows.size) { mutableIntStateOf(clusterRows.lastIndex) }
    val safeIndex = selectedIndex.coerceIn(0, clusterRows.lastIndex)
    val selected = clusterRows[safeIndex]
    val selectedLimit = limits?.limitsByFreqKhz?.get(selected.freqKhz)

    val series = remember(clusterRows, limits) {
        val rawBase = mutableListOf<Pair<Int, Float>>()
        val rawCur = mutableListOf<Pair<Int, Float>>()
        val rawDelta = mutableListOf<Pair<Int, Float>>()
        val rawFloor = mutableListOf<Pair<Int, Float>>()
        val rawCeil = mutableListOf<Pair<Int, Float>>()

        clusterRows.forEachIndexed { i, r ->
            rawCur += i to r.currentMv.toFloat()
            r.baselineMv?.let { rawBase += i to it.toFloat() }
            r.deltaMv?.let { rawDelta += i to it.toFloat() }
            limits?.limitsByFreqKhz?.get(r.freqKhz)?.let { lim ->
                rawFloor += i to lim.cxFloorMv.toFloat()
                rawCeil += i to lim.cxCeilMv.toFloat()
            }
        }

        val fitBase = fitSmoothSeries(rawBase)
        val fitCur = clampFittedSeriesToBaseline(
            rawBase = rawBase,
            rawActive = rawCur,
            fitBase = fitBase,
            fitActive = fitSmoothSeries(rawCur),
        )
        val fitDelta = fitSmoothSeries(rawDelta)
        val fitFloor = fitSmoothSeries(rawFloor)
        val fitCeil = fitSmoothSeries(rawCeil)

        CpuFittedSeries(
            rawBase = rawBase,
            rawCur = rawCur,
            rawDelta = rawDelta,
            fitBase = fitBase,
            fitCur = fitCur,
            fitDelta = fitDelta,
            fitFloor = fitFloor,
            fitCeil = fitCeil,
        )
    }

    val surfaceColor = MaterialTheme.colorScheme.surface
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val baselineColor = Color(0xFFD97706) // warm amber for stock baseline
    val activeColor = semantic.goodAccent // vibrant emerald for undervolted curve
    val warnAccent = semantic.warnBorder
    val limitColor = MaterialTheme.colorScheme.primary

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, semantic.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header + cluster switcher
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${if (activeCluster == 0) "小核 PDP0" else "大核 PDP1"} 频压曲线（${clusterRows.size} 档）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (selectedClusterFilter == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CurveModePill(
                            text = "PDP0",
                            selected = localCluster == 0,
                            onClick = { localCluster = 0 },
                        )
                        CurveModePill(
                            text = "PDP1",
                            selected = localCluster == 1,
                            onClick = { localCluster = 1 },
                        )
                    }
                }
            }

            // View mode switcher (频压曲线 / 降压差值 / 硬件限位) + legend
            if (hasDelta || hasLimits) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CurveModePill(
                        text = CpuCurveMode.VF.label,
                        selected = effectiveMode == CpuCurveMode.VF,
                        onClick = { mode = CpuCurveMode.VF },
                    )
                    if (hasDelta) {
                        CurveModePill(
                            text = CpuCurveMode.DELTA.label,
                            selected = effectiveMode == CpuCurveMode.DELTA,
                            onClick = { mode = CpuCurveMode.DELTA },
                        )
                    }
                    if (hasLimits) {
                        CurveModePill(
                            text = CpuCurveMode.LIMITS.label,
                            selected = effectiveMode == CpuCurveMode.LIMITS,
                            onClick = { mode = CpuCurveMode.LIMITS },
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when (effectiveMode) {
                    CpuCurveMode.VF -> {
                        if (hasBaseline) CurveLegendItem(color = baselineColor, label = "原厂基线")
                        CurveLegendItem(color = activeColor, label = "当前计划")
                        if (liveActiveMv != null && liveRowIndex != null) {
                            CurveLegendItem(color = liveMarkerColor, label = "PMIC 实测 ($liveActiveMv mV)")
                        }
                    }
                    CpuCurveMode.DELTA -> {
                        CurveLegendItem(color = baselineColor, label = "基线 0 mV", dashed = true)
                        CurveLegendItem(color = activeColor, label = "降压幅度 (ΔmV)")
                    }
                    CpuCurveMode.LIMITS -> {
                        CurveLegendItem(color = limitColor.copy(alpha = 0.28f), label = "硬件限位 [floor, ceil]", band = true)
                        if (hasBaseline) CurveLegendItem(color = baselineColor, label = "原厂基线")
                        CurveLegendItem(color = activeColor, label = "当前计划")
                        if (liveActiveMv != null && liveRowIndex != null) {
                            CurveLegendItem(color = liveMarkerColor, label = "PMIC 实测 ($liveActiveMv mV)")
                        }
                    }
                }
            }

            // Interactive readout strip for selected CPU frequency
            val delta = selected.deltaMv
            val (badgeBg, badgeFg, badgeText) = when {
                delta != null && delta < 0 -> Triple(semantic.goodContainer, semantic.onGoodContainer, "$delta mV")
                delta != null && delta > 0 -> Triple(semantic.warnContainer, semantic.onWarnContainer, "+$delta mV")
                delta == 0 -> Triple(surfaceColor, onSurfaceVariant, "0 mV")
                selected.expectedCdbCxMv != null -> Triple(
                    surfaceColor,
                    onSurfaceVariant,
                    "目标 ${formatSignedMv(selected.expectedCdbCxMv)}",
                )
                else -> Triple(surfaceColor, onSurfaceVariant, null)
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
                                text = formatFreqMhz(selected.freqKhz),
                                style = MaterialTheme.typography.labelLarge.merge(TabularStyle),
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
                                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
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
                                enabled = safeIndex < clusterRows.lastIndex,
                                onClick = { selectedIndex = (safeIndex + 1).coerceAtMost(clusterRows.lastIndex) },
                            )
                        }
                    }
                    val detailLine = buildString {
                        if (selected.baselineMv != null) {
                            append("原厂基线 ${selected.baselineMv} mV → 当前 ${selected.currentMv} mV")
                        } else {
                            append("当前计划电压 ${selected.currentMv} mV")
                        }
                        selected.expectedCdbCxMv?.let {
                            append(" · 表定 ${formatSignedMv(it)}")
                        }
                    }
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        fontFamily = FontFamily.Monospace,
                        color = onSurfaceVariant,
                    )
                    selectedLimit?.let { lim ->
                        val headroom = selected.currentMv - lim.cxFloorMv
                        val headroomText = if (headroom <= 0) "已触硬件底线" else "距底线 +$headroom mV"
                        val acdSuffix = if (lim.olvAcdMarginMv > 0) " · ACD ${lim.olvAcdMarginMv} mV" else ""
                        Text(
                            text = "硬件限位 ${lim.cxFloorMv}–${lim.cxCeilMv} mV · $headroomText$acdSuffix",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            fontFamily = FontFamily.Monospace,
                            color = onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
            }

            // Interactive Canvas: Y-axis = Every CPU frequency (MHz), X-axis = Voltage (mV) or Delta (ΔmV)
            val density = LocalDensity.current
            val yFontSp = when {
                clusterRows.size >= 32 -> 8.2f
                clusterRows.size >= 22 -> 9.0f
                else -> 10.5f
            }
            val rowPitchDp = when {
                clusterRows.size >= 32 -> 13
                clusterRows.size >= 22 -> 14
                else -> 16
            }
            val yLabelPaintNormal = remember(onSurfaceVariant, density, yFontSp) {
                createChartTextPaint(
                    color = onSurfaceVariant,
                    textSizePx = with(density) { yFontSp.sp.toPx() },
                    align = AndroidPaint.Align.RIGHT,
                )
            }
            val yLabelPaintActive = remember(onSurface, density, yFontSp) {
                createChartTextPaint(
                    color = onSurface,
                    textSizePx = with(density) { (yFontSp + 0.6f).sp.toPx() },
                    align = AndroidPaint.Align.RIGHT,
                    bold = true,
                )
            }
            val xLabelPaint = remember(onSurfaceVariant, density) {
                createChartTextPaint(
                    color = onSurfaceVariant,
                    textSizePx = with(density) { 10f.sp.toPx() },
                    align = AndroidPaint.Align.CENTER,
                )
            }

            val padLeftPx = with(density) { 44.dp.toPx() }
            val padRightPx = with(density) { 14.dp.toPx() }
            val padTopPx = with(density) { 12.dp.toPx() }
            val padBottomPx = with(density) { 26.dp.toPx() }
            val chartHeightDp = (clusterRows.size * rowPitchDp + 40).coerceIn(250, 480).dp
            val yLabels = remember(clusterRows) {
                clusterRows.map { (it.freqKhz / 1000.0).roundToInt().toString() }
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeightDp)
                    .pointerInput(clusterRows.size, padTopPx, padBottomPx) {
                        detectTapGestures { offset ->
                            val plot = CurvePlotArea(
                                padLeftPx = padLeftPx,
                                padRightPx = padRightPx,
                                padTopPx = padTopPx,
                                padBottomPx = padBottomPx,
                                widthPx = size.width.toFloat(),
                                heightPx = size.height.toFloat(),
                            )
                            selectedIndex = plot.pickNearestRowIndex(offset.y, clusterRows.size)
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
                    when (effectiveMode) {
                        CpuCurveMode.VF -> {
                            series.rawCur.forEach { add(it.second) }
                            series.rawBase.forEach { add(it.second) }
                            series.fitCur.forEach { add(it.second) }
                            series.fitBase.forEach { add(it.second) }
                            if (liveActiveMv != null && liveRowIndex != null) add(liveActiveMv.toFloat())
                        }
                        CpuCurveMode.DELTA -> {
                            add(0f)
                            series.rawDelta.forEach { add(it.second) }
                            series.fitDelta.forEach { add(it.second) }
                        }
                        CpuCurveMode.LIMITS -> {
                            series.rawCur.forEach { add(it.second) }
                            series.rawBase.forEach { add(it.second) }
                            series.fitFloor.forEach { add(it.second) }
                            series.fitCeil.forEach { add(it.second) }
                            if (liveActiveMv != null && liveRowIndex != null) add(liveActiveMv.toFloat())
                        }
                    }
                }
                val xRange = computeCurveXRange(
                    values = allX,
                    minSpan = if (effectiveMode == CpuCurveMode.DELTA) 8f else 20f,
                    padLowRatio = 0.06f,
                    padHighRatio = 0.06f,
                    symmetricZeroSpan = if (effectiveMode == CpuCurveMode.DELTA) 8f else null,
                )

                val tickCount = if (effectiveMode == CpuCurveMode.DELTA) 4 else 5
                val tickLo = if (effectiveMode == CpuCurveMode.DELTA && xRange.rawMax == xRange.rawMin) -4f else xRange.rawMin
                val tickHi = if (effectiveMode == CpuCurveMode.DELTA && xRange.rawMax == xRange.rawMin) 4f else xRange.rawMax
                val xTicks = (0..tickCount).map { step ->
                    val v = tickLo + (tickHi - tickLo) * step / tickCount.toFloat()
                    val rounded = v.roundToInt()
                    val lbl = if (effectiveMode == CpuCurveMode.DELTA && rounded > 0) "+$rounded" else rounded.toString()
                    v to lbl
                }.distinctBy { it.second }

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
                    rotateXLabels = false,
                    horizontalGuideAlpha = 0.24f,
                    horizontalGuideWidthDp = 0.8f,
                    yTickAlpha = 0.50f,
                    yTickWidthDp = 0.9f,
                )

                fun ptOf(i: Int, v: Float): Offset =
                    Offset(plot.xOfValue(v, xRange.min, xRange.max), plot.yOfIndex(i, clusterRows.size))

                // Draw mode-specific bands & smooth fitted curves
                when (effectiveMode) {
                    CpuCurveMode.VF, CpuCurveMode.LIMITS -> {
                        if (effectiveMode == CpuCurveMode.LIMITS &&
                            series.fitFloor.size >= 2 &&
                            series.fitCeil.size == series.fitFloor.size
                        ) {
                            val floorPts = series.fitFloor.map { (i, v) -> ptOf(i, v) }
                            val ceilPts = series.fitCeil.map { (i, v) -> ptOf(i, v) }
                            drawSmoothBandBetween(ceilPts, floorPts, limitColor.copy(alpha = 0.11f))
                            val limitDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                            drawSmoothCurvePath(floorPts, limitColor.copy(alpha = 0.45f), 1.2f, limitDash)
                            drawSmoothCurvePath(ceilPts, limitColor.copy(alpha = 0.45f), 1.2f, limitDash)
                        }

                        val baseFitPts = series.fitBase.map { (i, v) -> i to ptOf(i, v) }
                        val curFitPts = series.fitCur.map { (i, v) -> i to ptOf(i, v) }
                        val baseRealPts = series.rawBase.map { (i, v) -> i to ptOf(i, v) }
                        val curRealPts = series.rawCur.map { (i, v) -> i to ptOf(i, v) }

                        val baseByIdx = baseFitPts.toMap()
                        val curByIdx = curFitPts.toMap()
                        val shared = clusterRows.indices.filter { it in baseByIdx && it in curByIdx }
                        if (shared.size >= 2) {
                            drawSmoothBandBetween(
                                firstCurve = shared.map { baseByIdx.getValue(it) },
                                secondCurve = shared.map { curByIdx.getValue(it) },
                                color = activeColor.copy(alpha = 0.15f),
                            )
                        }

                        drawHorizontalCrosshair(plot, plot.yOfIndex(safeIndex, clusterRows.size), onSurfaceVariant)

                        drawSmoothCurvePath(baseFitPts.map { it.second }, baselineColor, 2.0f)
                        drawSmoothCurvePath(curFitPts.map { it.second }, activeColor, 2.4f)

                        for ((idx, pt) in baseRealPts) {
                            if (idx == safeIndex) continue
                            drawOutlinedScatterPoint(pt, 1.8f, baselineColor.copy(alpha = 0.58f), surfaceColor.copy(alpha = 0.85f), 0.7f)
                        }
                        for ((idx, pt) in curRealPts) {
                            if (idx == safeIndex) continue
                            drawOutlinedScatterPoint(pt, 1.9f, activeColor.copy(alpha = 0.64f), surfaceColor.copy(alpha = 0.85f), 0.7f)
                        }
                        baseRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                            drawOutlinedScatterPoint(pt, 4.0f, baselineColor, surfaceColor, 1.3f)
                        }
                        curRealPts.firstOrNull { it.first == safeIndex }?.second?.let { pt ->
                            drawOutlinedScatterPoint(pt, 4.6f, activeColor, surfaceColor, 1.3f)
                        }
                        if (liveActiveMv != null && liveRowIndex != null) {
                            val livePt = ptOf(liveRowIndex, liveActiveMv.toFloat())
                            curRealPts.firstOrNull { it.first == liveRowIndex }?.second?.let { planPt ->
                                drawLine(
                                    color = liveMarkerColor.copy(alpha = 0.7f),
                                    start = livePt,
                                    end = planPt,
                                    strokeWidth = 1.6.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())),
                                )
                            }
                            drawCircle(color = liveMarkerColor.copy(alpha = 0.24f), radius = 7.5.dp.toPx(), center = livePt)
                            drawOutlinedScatterPoint(livePt, 4.2f, liveMarkerColor, surfaceColor, 1.4f)
                        }
                    }

                    CpuCurveMode.DELTA -> {
                        val zeroX = plot.xOfValue(0f, xRange.min, xRange.max)
                        val deltaFitPts = series.fitDelta.map { (i, v) -> i to ptOf(i, v) }
                        val deltaRealPts = series.rawDelta.map { (i, v) -> Triple(i, v, ptOf(i, v)) }

                        if (deltaFitPts.size >= 2) {
                            val zeroCurve = deltaFitPts.map { (i, _) -> Offset(zeroX, plot.yOfIndex(i, clusterRows.size)) }
                            val avgDelta = series.rawDelta.map { it.second }.average()
                            val bandTint = if (avgDelta <= 0.0) activeColor else warnAccent
                            drawSmoothBandBetween(
                                firstCurve = zeroCurve,
                                secondCurve = deltaFitPts.map { it.second },
                                color = bandTint.copy(alpha = 0.15f),
                            )
                        }

                        // Vertical 0 mV baseline reference
                        drawLine(
                            color = baselineColor.copy(alpha = 0.85f),
                            start = Offset(zeroX, plot.padTopPx),
                            end = Offset(zeroX, plot.axisY),
                            strokeWidth = 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())),
                        )

                        drawHorizontalCrosshair(plot, plot.yOfIndex(safeIndex, clusterRows.size), onSurfaceVariant)

                        drawSmoothCurvePath(deltaFitPts.map { it.second }, activeColor, 2.4f)

                        for ((idx, dv, pt) in deltaRealPts) {
                            if (idx == safeIndex) continue
                            val dotColor = if (dv > 0f) warnAccent else activeColor
                            drawOutlinedScatterPoint(pt, 2.0f, dotColor.copy(alpha = 0.70f), surfaceColor.copy(alpha = 0.85f), 0.7f)
                        }
                        deltaRealPts.firstOrNull { it.first == safeIndex }?.let { (_, dv, pt) ->
                            val dotColor = if (dv > 0f) warnAccent else activeColor
                            drawOutlinedScatterPoint(pt, 4.6f, dotColor, surfaceColor, 1.3f)
                        }
                    }
                }
            }

            val caption = when (effectiveMode) {
                CpuCurveMode.VF -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：电压 mV，越靠左电压越低）"
                CpuCurveMode.DELTA -> "平滑拟合曲线 + 实测散点 · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：基线差值 ΔmV，越靠左降压越深）"
                CpuCurveMode.LIMITS -> "含 pdp 固件硬件限位 [floor, ceil] · 点击频点行或 ▲▼ 查看详情（纵轴：MHz · 横轴：电压 mV）"
            }
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = onSurfaceVariant,
            )
        }
    }
}
