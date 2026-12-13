package io.voltset.sm8850.ui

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs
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
