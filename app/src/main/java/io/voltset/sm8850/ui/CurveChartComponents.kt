package io.voltset.sm8850.ui

import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Endpoint-anchored Whittaker smoothing spline (second-difference penalty) that converts stepped
 * hardware voltage levels into a smooth monotonic trend curve across any number of frequency tiers.
 */
internal fun fitSmoothSeries(series: List<Pair<Int, Float>>): List<Pair<Int, Float>> {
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
internal fun buildMonotoneCubicSegments(points: List<Offset>): List<Triple<Offset, Offset, Offset>> {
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

internal fun DrawScope.drawSmoothCurvePath(
    points: List<Offset>,
    color: Color,
    widthDp: Float,
    effect: PathEffect? = null,
) {
    if (points.size < 2) return
    val segs = buildMonotoneCubicSegments(points)
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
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

internal fun DrawScope.drawSmoothBandBetween(
    firstCurve: List<Offset>,
    secondCurve: List<Offset>,
    color: Color,
) {
    if (firstCurve.size < 2 || secondCurve.size < 2) return
    val firstSegs = buildMonotoneCubicSegments(firstCurve)
    val secondSegs = buildMonotoneCubicSegments(secondCurve)
    val fillPath = Path().apply {
        moveTo(firstCurve.first().x, firstCurve.first().y)
        for ((c1, c2, pNext) in firstSegs) {
            cubicTo(c1.x, c1.y, c2.x, c2.y, pNext.x, pNext.y)
        }
        lineTo(secondCurve.last().x, secondCurve.last().y)
        for (k in secondSegs.lastIndex downTo 0) {
            val (c1, c2, _) = secondSegs[k]
            val pPrev = secondCurve[k]
            cubicTo(c2.x, c2.y, c1.x, c1.y, pPrev.x, pPrev.y)
        }
        close()
    }
    drawPath(fillPath, color = color)
}

@Composable
internal fun CurveStepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
            },
        )
    }
}

@Composable
internal fun CurveModePill(text: String, selected: Boolean, onClick: () -> Unit) {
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
internal fun CurveLegendItem(
    color: Color,
    label: String,
    dashed: Boolean = false,
    band: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Canvas(Modifier.width(14.dp).height(8.dp)) {
            if (band) {
                drawRect(color = color)
            } else {
                drawLine(
                    color = color,
                    start = Offset(0f, size.height / 2f),
                    end = Offset(size.width, size.height / 2f),
                    strokeWidth = 2.2.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())) else null,
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal data class CurvePlotArea(
    val padLeftPx: Float,
    val padRightPx: Float,
    val padTopPx: Float,
    val padBottomPx: Float,
    val widthPx: Float,
    val heightPx: Float,
) {
    val chartWidth: Float get() = (widthPx - padLeftPx - padRightPx).coerceAtLeast(1f)
    val chartHeight: Float get() = (heightPx - padTopPx - padBottomPx).coerceAtLeast(1f)
    val axisY: Float get() = padTopPx + chartHeight
    val rightX: Float get() = widthPx - padRightPx

    fun yOfIndex(index: Int, count: Int): Float {
        if (count <= 1) return padTopPx + chartHeight / 2f
        return padTopPx + chartHeight - (index.toFloat() / (count - 1)) * chartHeight
    }

    fun xOfValue(value: Float, minX: Float, maxX: Float): Float {
        val span = (maxX - minX).let { if (it == 0f) 1f else it }
        return padLeftPx + ((value - minX) / span) * chartWidth
    }

    fun pickNearestRowIndex(touchY: Float, count: Int): Int {
        if (count <= 1) return 0
        val raw = ((padTopPx + chartHeight - touchY) / chartHeight) * (count - 1)
        return raw.roundToInt().coerceIn(0, count - 1)
    }
}

internal data class CurveAxisRange(
    val rawMin: Float,
    val rawMax: Float,
    val span: Float,
    val min: Float,
    val max: Float,
)

internal fun computeCurveXRange(
    values: List<Float>,
    minSpan: Float = 1f,
    padLowRatio: Float = 0.05f,
    padHighRatio: Float = 0.06f,
    symmetricZeroSpan: Float? = null,
): CurveAxisRange {
    val rawMin = values.minOrNull() ?: 0f
    val rawMax = values.maxOrNull() ?: 1f
    val span = (rawMax - rawMin).coerceAtLeast(minSpan)
    val (min, max) = if (symmetricZeroSpan != null && rawMax == rawMin) {
        val half = symmetricZeroSpan / 2f
        (rawMin - half) to (rawMax + half)
    } else {
        (rawMin - span * padLowRatio) to (rawMax + span * padHighRatio)
    }
    return CurveAxisRange(
        rawMin = rawMin,
        rawMax = rawMax,
        span = span,
        min = min,
        max = max,
    )
}

/**
 * Keeps a fitted active curve from falsely crossing the fitted baseline when every shared raw
 * point lies strictly on one side (<= or >=) of the raw baseline.
 */
internal fun clampFittedSeriesToBaseline(
    rawBase: List<Pair<Int, Float>>,
    rawActive: List<Pair<Int, Float>>,
    fitBase: List<Pair<Int, Float>>,
    fitActive: List<Pair<Int, Float>>,
): List<Pair<Int, Float>> {
    val rawBaseMap = rawBase.toMap()
    val rawActMap = rawActive.toMap()
    val fitBaseMap = fitBase.toMap()
    val shared = rawActMap.keys.filter { it in rawBaseMap && it in fitBaseMap }
    if (shared.isEmpty()) return fitActive
    val allLe = shared.all { rawActMap.getValue(it) <= rawBaseMap.getValue(it) }
    val allGe = shared.all { rawActMap.getValue(it) >= rawBaseMap.getValue(it) }
    return when {
        allLe -> fitActive.map { (idx, v) ->
            val bv = fitBaseMap[idx]
            idx to if (bv != null) minOf(v, bv) else v
        }
        allGe -> fitActive.map { (idx, v) ->
            val bv = fitBaseMap[idx]
            idx to if (bv != null) maxOf(v, bv) else v
        }
        else -> fitActive
    }
}

internal data class NiceMvBounds(
    val lowMv: Int,
    val midMv: Int,
    val highMv: Int,
)

internal fun computeNiceMvBounds(values: List<Int>, step: Int = 50): NiceMvBounds {
    val safeStep = step.coerceAtLeast(1)
    val minVal = values.minOrNull() ?: 0
    val maxVal = values.maxOrNull() ?: 0
    val low = (minVal / safeStep) * safeStep
    val high = (((maxVal + safeStep - 1) / safeStep) * safeStep).coerceAtLeast(low + safeStep)
    return NiceMvBounds(lowMv = low, midMv = (low + high) / 2, highMv = high)
}

internal fun createChartTextPaint(
    color: Color,
    textSizePx: Float,
    align: AndroidPaint.Align,
    bold: Boolean = false,
): AndroidPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
    this.color = color.toArgb()
    this.textSize = textSizePx
    this.textAlign = align
    this.typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
}

internal fun DrawScope.drawHorizontalGridLines(
    inset: Float,
    width: Float,
    height: Float,
    divisions: Int,
    color: Color,
    strokeWidthDp: Float = 1f,
) {
    val steps = divisions.coerceAtLeast(1)
    for (g in 0..steps) {
        val y = inset + height * g / steps.toFloat()
        drawLine(color, Offset(inset, y), Offset(inset + width, y), strokeWidthDp.dp.toPx())
    }
}

internal fun DrawScope.drawCurveAxesAndGrid(
    plot: CurvePlotArea,
    xRange: CurveAxisRange,
    xTicks: List<Pair<Float, String>>,
    yLabels: List<String>,
    selectedIndex: Int,
    gridColor: Color,
    tickColor: Color,
    xLabelPaint: AndroidPaint,
    yLabelPaintNormal: AndroidPaint,
    yLabelPaintActive: AndroidPaint,
    rotateXLabels: Boolean = false,
    horizontalGuideAlpha: Float = 0.28f,
    horizontalGuideWidthDp: Float = 1f,
    yTickAlpha: Float = 0.55f,
    yTickWidthDp: Float = 1f,
) {
    val dashedGrid = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))

    for ((xv, label) in xTicks) {
        val x = plot.xOfValue(xv, xRange.min, xRange.max)
        drawLine(
            color = gridColor.copy(alpha = 0.55f),
            start = Offset(x, plot.padTopPx),
            end = Offset(x, plot.axisY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = dashedGrid,
        )
        drawLine(
            color = tickColor.copy(alpha = 0.55f),
            start = Offset(x, plot.axisY),
            end = Offset(x, plot.axisY + 3.dp.toPx()),
            strokeWidth = 1.dp.toPx(),
        )
        if (rotateXLabels) {
            val labelY = plot.axisY + 12.dp.toPx()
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
                plot.axisY + 15.dp.toPx(),
                xLabelPaint,
            )
        }
    }

    drawLine(
        color = gridColor,
        start = Offset(plot.padLeftPx, plot.padTopPx),
        end = Offset(plot.padLeftPx, plot.axisY),
        strokeWidth = 1.dp.toPx(),
    )
    drawLine(
        color = gridColor,
        start = Offset(plot.padLeftPx, plot.axisY),
        end = Offset(plot.rightX, plot.axisY),
        strokeWidth = 1.dp.toPx(),
    )

    yLabels.forEachIndexed { i, label ->
        val y = plot.yOfIndex(i, yLabels.size)
        drawLine(
            color = gridColor.copy(alpha = horizontalGuideAlpha),
            start = Offset(plot.padLeftPx, y),
            end = Offset(plot.rightX, y),
            strokeWidth = horizontalGuideWidthDp.dp.toPx(),
        )
        drawLine(
            color = tickColor.copy(alpha = yTickAlpha),
            start = Offset(plot.padLeftPx - 3.dp.toPx(), y),
            end = Offset(plot.padLeftPx, y),
            strokeWidth = yTickWidthDp.dp.toPx(),
        )
        val paint = if (i == selectedIndex) yLabelPaintActive else yLabelPaintNormal
        drawContext.canvas.nativeCanvas.drawText(
            label,
            plot.padLeftPx - 6.dp.toPx(),
            y + paint.textSize * 0.35f,
            paint,
        )
    }
}

internal fun DrawScope.drawHorizontalCrosshair(
    plot: CurvePlotArea,
    y: Float,
    color: Color,
) {
    drawLine(
        color = color.copy(alpha = 0.65f),
        start = Offset(plot.padLeftPx, y),
        end = Offset(plot.rightX, y),
        strokeWidth = 1.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
    )
}

internal fun DrawScope.drawOutlinedScatterPoint(
    center: Offset,
    radiusDp: Float,
    fillColor: Color,
    haloColor: Color,
    haloExtraDp: Float = 0.8f,
) {
    val r = radiusDp.dp.toPx()
    drawCircle(color = haloColor, radius = r + haloExtraDp.dp.toPx(), center = center)
    drawCircle(color = fillColor, radius = r, center = center)
}
