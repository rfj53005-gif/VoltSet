package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CprRailPlanTest {
    private val sampleOutput = """
        SLOT=_a
        SOC_MODEL=SM8850
        SOC_REV=2.0
        CDT_KEY7=1
        CPR_OK version=2 engine=v253 chip_ver=0x20000 cpr_rev=1 hash=552E44CBF4D549A99BA5B0C9F38B977A cpr_bin_entries=287 qfprom_regions=1 elapsed_us=35902
        RAIL id=0x104 name=VDDA func=1 aging=0 step_uv=4000 modes=3
        MODE id=0x104 idx=0 corner=1 vlvl=16 stock_hi=352 stock_lo=352 key7_hi=352 key7_lo=352 slt_uv=0
        MODE id=0x104 idx=1 corner=14 vlvl=128 stock_hi=628 stock_lo=628 key7_hi=604 key7_lo=604 slt_uv=-25000
        MODE id=0x104 idx=2 corner=18 vlvl=256 stock_hi=668 stock_lo=668 key7_hi=656 key7_lo=656 slt_uv=-25000
        RAIL id=0x103 name=GFX func=4 aging=1 step_uv=4000 modes=3
        MODE id=0x103 idx=0 corner=3 vlvl=50 stock_hi=500 stock_lo=476 key7_hi=488 key7_lo=464 slt_uv=-10000
        MODE id=0x103 idx=1 corner=18 vlvl=256 stock_hi=700 stock_lo=660 key7_hi=688 key7_lo=648 slt_uv=-10000
        MODE id=0x103 idx=2 corner=27 vlvl=452 stock_hi=1012 stock_lo=996 key7_hi=1000 key7_lo=984 slt_uv=-10000
        RAIL id=0x400 name=LPI_MX func=1 aging=0 step_uv=8000 modes=1
        MODE id=0x400 idx=0 corner=1 vlvl=16 stock_hi=552 stock_lo=552 key7_hi=552 key7_lo=552 slt_uv=0
        CPR_END elapsed_us=36530
    """.trimIndent()

    @Test
    fun parsesCprRailsAndMapsGfxCornersToMv() {
        val overview = CprRailParser.parse(sampleOutput)
        assertEquals("_a", overview.slot)
        assertEquals("SM8850", overview.socModel)
        assertEquals("v253", overview.engine)
        assertEquals(36530L, overview.elapsedUs)
        assertTrue(overview.key7Active)
        assertEquals(3, overview.rails.size)
        assertEquals(2, overview.affectedRailCount)

        val ebi = overview.ebiRail
        assertNotNull(ebi)
        assertEquals("-24 ~ -12 mV", ebi!!.formatDeltaSummary())
        assertTrue(descriptorForRail(ebi.id, ebi.rawName).highlightRisk)

        val gfx = overview.gfxRail
        assertNotNull(gfx)
        assertTrue(gfx!!.isClosedLoop)
        assertTrue(gfx.hasAgingSensor)
        assertEquals("-12 mV", gfx.formatDeltaSummary())

        val corners = checkNotNull(GpuVoltageCorners.fromLevels(listOf(50, 256, 452)))
        val peak = gfx.resolveGfxCorner(450L, corners)
        assertNotNull(peak)
        assertEquals(452, peak!!.vlvl)
        assertEquals("996–1012 mV", peak.formatRangeMv(key7Active = false))
        assertEquals("984–1000 mV", peak.formatRangeMv(key7Active = true))
        assertEquals(-12, peak.deltaHiMv)

        val lpiMx = overview.rails.last()
        assertFalse(lpiMx.isClosedLoop)
        assertEquals("—", lpiMx.formatDeltaSummary())
        assertNull(gfx.resolveGfxCorner(0L, corners))

        val midCorner = gfx.resolveGfxCorner(256L, corners)!!
        val stacked = decomposeGfxVoltage(peak, midCorner, key7Active = true)!!
        assertEquals(1012, stacked.pureStockHiMv)
        assertEquals(1000, stacked.sameKey7StockHiMv)
        assertEquals(688, stacked.activeHiMv)
        assertEquals(-312, stacked.tableDeltaMv)
        assertEquals(-12, stacked.key7DeltaMv)
        assertEquals(-324, stacked.totalDeltaMv)
        assertEquals(
            " · 共 -324 mV\n改表 -312 mV + Key7 -12 mV",
            stacked.formatRowSuffix(rankDelta = 1),
        )
        assertEquals(" · 共 -324 mV", stacked.formatCurveBadgeSuffix(rankDelta = 1))
        assertEquals("改表 -312 + Key7 -12 = 总 -324 mV", stacked.formatRangeClause())

        val lowCorner = gfx.resolveGfxCorner(50L, corners)!!
        val key7Only = decomposeGfxVoltage(lowCorner, lowCorner, key7Active = true)!!
        assertEquals(-12, key7Only.totalDeltaMv)
        assertEquals(" · Key7 -12 mV", key7Only.formatRowSuffix(rankDelta = 0))
        assertEquals(" · Key7 -12 mV", key7Only.formatCurveBadgeSuffix(rankDelta = 0))
        assertEquals("Key7 -12 mV", key7Only.formatRangeClause())

        val stockOnly = decomposeGfxVoltage(peak, midCorner, key7Active = false)!!
        assertEquals(0, stockOnly.key7DeltaMv)
        assertEquals(" (-312 mV)", stockOnly.formatRowSuffix(rankDelta = 1))
        assertEquals("", decomposeGfxVoltage(lowCorner, lowCorner, key7Active = false)!!.formatRowSuffix(rankDelta = 0))

        val gpuRows = listOf(
            GpuRow(GpuLevelKey(0, 0), GpuLevelValue(frequencyHz = 160_000_000L, voltageLevel = 50L)),
            GpuRow(GpuLevelKey(0, 1), GpuLevelValue(frequencyHz = 1_000_000_000L, voltageLevel = 256L)),
        )
        val stockLevels = mapOf(160_000_000L to 50L, 1_000_000_000L to 452L)
        val avgSummary = summarizeGfxAverageDelta(gpuRows, stockLevels, corners, gfx, key7Active = true)!!
        assertEquals(2, avgSummary.matchedCount)
        assertEquals(-156.0, avgSummary.avgTableDeltaMv, 0.01)
        assertEquals(-12.0, avgSummary.avgKey7DeltaMv, 0.01)
        assertEquals(-168.0, avgSummary.avgTotalDeltaMv, 0.01)

        assertEquals(0, findNearestGpuFreqIndex(listOf(160_000_000L, 1_000_000_000L), 160_000_000L))
        assertEquals(1, findNearestGpuFreqIndex(listOf(160_000_000L, 1_000_000_000L), 1_001_000_000L))
        assertNull(findNearestGpuFreqIndex(listOf(160_000_000L, 1_000_000_000L), 500_000_000L))
    }

    @Test
    fun respectsExplicitKey7HintOverBackendField() {
        val overview = CprRailParser.parse(sampleOutput, key7ActiveHint = false)
        assertFalse(overview.key7Active)
        assertEquals(1012, overview.gfxRail!!.maxRangeMv(key7Active = false))
        assertEquals(1000, overview.gfxRail!!.maxRangeMv(key7Active = true))
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsIncompleteRailLevels() {
        val broken = """
            CPR_OK version=2 engine=v253 chip_ver=0x20000 cpr_rev=1 hash=ABC cpr_bin_entries=1 qfprom_regions=1 elapsed_us=10
            RAIL id=0x103 name=GFX func=4 aging=1 step_uv=4000 modes=2
            MODE id=0x103 idx=0 corner=3 vlvl=50 stock_hi=500 stock_lo=476 key7_hi=488 key7_lo=464 slt_uv=-10000
            CPR_END elapsed_us=10
        """.trimIndent()
        CprRailParser.parse(broken)
    }
}
