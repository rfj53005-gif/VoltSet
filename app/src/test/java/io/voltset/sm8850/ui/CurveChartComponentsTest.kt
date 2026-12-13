package io.voltset.sm8850.ui

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CurveChartComponentsTest {
    @Test
    fun fitSmoothSeriesPreservesMonotonicityAndBounds() {
        val raw = listOf(
            50f, 50f, 50f, 51f, 52f, 54f, 56f, 64f, 76f, 80f,
            128f, 128f, 144f, 192f, 256f, 384f, 384f, 416f,
        ).mapIndexed { i, v -> i to v }

        val fit = fitSmoothSeries(raw)
        assertEquals(raw.size, fit.size)
        for (i in fit.indices) {
            val v = fit[i].second
            assertTrue("Expected finite value at $i", v.isFinite())
            assertTrue("Value $v below lower bound 50f", v >= 50f - 1e-4f)
            assertTrue("Value $v above upper bound 416f", v <= 416f + 1e-4f)
            if (i > 0) {
                assertTrue("Monotonicity violated at $i: ${fit[i - 1].second} > $v", v >= fit[i - 1].second - 1e-4f)
            }
        }
    }

    @Test
    fun fitSmoothSeriesHandlesConstantShortAndDeltaSeries() {
        val twoPts = listOf(0 to 480f, 1 to 900f)
        assertEquals(twoPts, fitSmoothSeries(twoPts))

        val constant = List(10) { it to 512f }
        val fitConst = fitSmoothSeries(constant)
        assertTrue(fitConst.all { kotlin.math.abs(it.second - 512f) < 1e-3f })

        val delta = listOf(-4f, -4f, -4f, -20f, -32f, -32f, -28f, -32f, -28f, -32f)
            .mapIndexed { i, v -> i to v }
        val fitDelta = fitSmoothSeries(delta)
        assertEquals(delta.size, fitDelta.size)
        for ((_, v) in fitDelta) {
            assertTrue(v.isFinite())
            assertTrue(v in -32.01f..-3.99f)
        }
    }

    @Test
    fun monotoneCubicSegmentsStayBoundedAndFinite() {
        val pts = listOf(
            Offset(50f, 400f),
            Offset(50f, 350f),
            Offset(50f, 300f),
            Offset(80f, 250f),
            Offset(128f, 200f),
            Offset(128f, 150f),
            Offset(384f, 100f),
            Offset(416f, 50f),
        )
        val segs = buildMonotoneCubicSegments(pts)
        assertEquals(pts.size - 1, segs.size)
        for (i in segs.indices) {
            val (c1, c2, end) = segs[i]
            val p0 = pts[i]
            val p1 = pts[i + 1]
            assertEquals(p1, end)
            val loX = minOf(p0.x, p1.x) - 1e-3f
            val hiX = maxOf(p0.x, p1.x) + 1e-3f
            assertTrue("c1.x=${c1.x} out of [$loX, $hiX]", c1.x in loX..hiX)
            assertTrue("c2.x=${c2.x} out of [$loX, $hiX]", c2.x in loX..hiX)
            assertTrue(c1.y.isFinite() && c2.y.isFinite())
        }
    }
}
