package io.voltset.sm8850.ui

import io.voltset.sm8850.core.GfxVoltageBreakdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuCurveMathTest {

    @Test
    fun plotAreaMapsIndicesValuesAndHitTesting() {
        val plot = CurvePlotArea(
            padLeftPx = 40f,
            padRightPx = 20f,
            padTopPx = 10f,
            padBottomPx = 30f,
            widthPx = 260f,
            heightPx = 240f,
        )
        assertEquals(200f, plot.chartWidth, 1e-4f)
        assertEquals(200f, plot.chartHeight, 1e-4f)
        assertEquals(210f, plot.axisY, 1e-4f)
        assertEquals(210f, plot.yOfIndex(0, 5), 1e-4f)
        assertEquals(110f, plot.yOfIndex(2, 5), 1e-4f)
        assertEquals(10f, plot.yOfIndex(4, 5), 1e-4f)

        assertEquals(40f, plot.xOfValue(500f, 500f, 900f), 1e-4f)
        assertEquals(140f, plot.xOfValue(700f, 500f, 900f), 1e-4f)
        assertEquals(240f, plot.xOfValue(900f, 500f, 900f), 1e-4f)

        assertEquals(0, plot.pickNearestRowIndex(250f, 5))
        assertEquals(2, plot.pickNearestRowIndex(112f, 5))
        assertEquals(4, plot.pickNearestRowIndex(0f, 5))
    }

    @Test
    fun computeCurveXRangeSupportsPaddingAndSymmetricZeroSpan() {
        val range = computeCurveXRange(listOf(600f, 800f), minSpan = 1f, padLowRatio = 0.05f, padHighRatio = 0.06f)
        assertEquals(600f, range.rawMin, 1e-4f)
        assertEquals(800f, range.rawMax, 1e-4f)
        assertEquals(200f, range.span, 1e-4f)
        assertEquals(590f, range.min, 1e-4f)
        assertEquals(812f, range.max, 1e-4f)

        val flatDelta = computeCurveXRange(listOf(0f, 0f), minSpan = 8f, symmetricZeroSpan = 8f)
        assertEquals(-4f, flatDelta.min, 1e-4f)
        assertEquals(4f, flatDelta.max, 1e-4f)
    }

    @Test
    fun clampFittedSeriesToBaselinePreventsFalseCrossing() {
        val rawBase = listOf(0 to 600f, 1 to 700f, 2 to 800f)
        val rawActive = listOf(0 to 580f, 1 to 700f, 2 to 760f)
        val fitBase = listOf(0 to 600f, 1 to 695f, 2 to 800f)
        val fitActiveOvershoot = listOf(0 to 585f, 1 to 702f, 2 to 760f)

        val clamped = clampFittedSeriesToBaseline(rawBase, rawActive, fitBase, fitActiveOvershoot)
        assertEquals(585f, clamped[0].second, 1e-4f)
        assertEquals(695f, clamped[1].second, 1e-4f)
        assertEquals(760f, clamped[2].second, 1e-4f)
    }

    @Test
    fun computeNiceMvBoundsRoundsToStepAndGuaranteesSpan() {
        val bounds = computeNiceMvBounds(listOf(612, 835), step = 50)
        assertEquals(600, bounds.lowMv)
        assertEquals(725, bounds.midMv)
        assertEquals(850, bounds.highMv)

        val flat = computeNiceMvBounds(listOf(700, 700), step = 50)
        assertEquals(700, flat.lowMv)
        assertEquals(750, flat.highMv)
    }

    @Test
    fun buildGpuFittedCurveSeriesPreservesOrderAndNeverCrossesBaseline() {
        val points = listOf(
            samplePoint(300_000_000L, stockMv = 600, activeMv = 570, pureStockMv = 620, stockRank = 2, activeRank = 1),
            samplePoint(600_000_000L, stockMv = 700, activeMv = 680, pureStockMv = 720, stockRank = 4, activeRank = 3),
            samplePoint(900_000_000L, stockMv = 820, activeMv = 770, pureStockMv = 840, stockRank = 6, activeRank = 5),
            samplePoint(1_100_000_000L, stockMv = 900, activeMv = 840, pureStockMv = 920, stockRank = 8, activeRank = 7),
        )

        val series = buildGpuFittedCurveSeries(
            points = points,
            effectiveMode = GpuCurveMode.MV,
            hasStockCurve = true,
            hasDraftChanges = false,
            showPureStockOnChart = true,
        )

        assertEquals(4, series.fitActive.size)
        assertEquals(4, series.fitBase.size)
        assertEquals(4, series.fitPureStock.size)
        assertTrue(series.fitSource.isEmpty())
        for (i in points.indices) {
            assertTrue(series.fitActive[i].second <= series.fitBase[i].second)
        }
    }

    @Test
    fun buildGpuCurveXTicksFormatsModesCleanly() {
        val mvTicks = buildGpuCurveXTicks(
            effectiveMode = GpuCurveMode.MV,
            xRange = computeCurveXRange(listOf(550f, 850f)),
            availableLevels = null,
        )
        assertEquals("550mV", mvTicks.first().second)
        assertEquals("850mV", mvTicks.last().second)

        val rankTicks = buildGpuCurveXTicks(
            effectiveMode = GpuCurveMode.RANK,
            xRange = computeCurveXRange(listOf(1f, 6f)),
            availableLevels = listOf(48, 64, 80, 96, 112, 128),
        )
        assertEquals("L1(48)", rankTicks.first().second)
        assertEquals("L6(128)", rankTicks.last().second)
    }

    private fun samplePoint(
        freqHz: Long,
        stockMv: Int,
        activeMv: Int,
        pureStockMv: Int,
        stockRank: Int,
        activeRank: Int,
    ): CurveChartPoint = CurveChartPoint(
        freqHz = freqHz,
        labelMhz = (freqHz / 1_000_000L).toString(),
        stockReq = (stockRank * 16).toLong(),
        stockEff = stockRank * 16,
        stockRank = stockRank,
        stockHiMv = stockMv,
        stockLoMv = stockMv - 20,
        sourceReq = (activeRank * 16).toLong(),
        sourceEff = activeRank * 16,
        sourceRank = activeRank,
        sourceHiMv = activeMv,
        activeReq = (activeRank * 16).toLong(),
        activeEff = activeRank * 16,
        activeRank = activeRank,
        activeHiMv = activeMv,
        activeLoMv = activeMv - 20,
        breakdown = GfxVoltageBreakdown(
            pureStockHiMv = pureStockMv,
            sameKey7StockHiMv = stockMv,
            activeHiMv = activeMv,
            tableDeltaMv = activeMv - stockMv,
            key7DeltaMv = stockMv - pureStockMv,
            totalDeltaMv = activeMv - pureStockMv,
        ),
    )
}
