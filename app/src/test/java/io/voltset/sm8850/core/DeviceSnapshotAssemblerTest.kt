package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeviceSnapshotAssemblerTest {

    private fun makeBaselinePoints(): List<ScmiPoint> {
        val little = (0 until 6).map { i ->
            ScmiPoint(
                domain = 0,
                levelIndex = i,
                freqKhz = 518400L + i * 200000L,
                powerUw = 100000L + i * 50000L,
                voltageMv = 640 + i * 40,
                exactFormulaMatch = true,
            )
        }
        val big = (0 until 6).map { i ->
            ScmiPoint(
                domain = 1,
                levelIndex = i,
                freqKhz = 729600L + i * 300000L,
                powerUw = 150000L + i * 70000L,
                voltageMv = 680 + i * 48,
                exactFormulaMatch = true,
            )
        }
        return little + big
    }

    private fun makeSetProfile(
        setId: Int,
        littleDeltas: List<Int>,
        bigDeltas: List<Int>,
    ): VoltageSetProfile {
        fun cluster(id: Int, deltas: List<Int>): ClusterSetSummary {
            val entries = deltas.mapIndexed { idx, mv ->
                EffectiveAdjustment(
                    mode = AdjustMode.PSTATE,
                    value = idx.toLong(),
                    rawDeltaCxMv = mv,
                    rawDeltaMxMv = 0,
                    effectiveCxMv = mv,
                    effectiveMxMv = 0,
                )
            }
            return ClusterSetSummary(
                cluster = id,
                allCxMv = 0,
                allMxMv = 0,
                entries = entries,
                minCxMv = deltas.minOrNull() ?: 0,
                maxCxMv = deltas.maxOrNull() ?: 0,
                minMxMv = 0,
                maxMxMv = 0,
            )
        }
        return VoltageSetProfile(
            setId = setId,
            clus0 = cluster(0, littleDeltas),
            clus1 = cluster(1, bigDeltas),
        )
    }

    private fun makePdpCdb(sets: List<VoltageSetProfile>): PdpCdbData = PdpCdbData(
        overrideSetId = null,
        clus0Records = emptyList(),
        clus1Records = emptyList(),
        sets = sets,
    )

    private fun assemble(
        pdpCdb: PdpCdbData,
        scmiPoints: List<ScmiPoint>,
        baselinePoints: List<ScmiPoint>?,
        baselineSource: BaselineSource = if (baselinePoints != null) BaselineSource.VOLTSET else BaselineSource.NONE,
        firstSdamIndex: Int? = 2,
        previousTargetIndex: Int? = 2,
    ): DeviceSnapshot = DeviceSnapshotAssembler.buildSnapshot(
        bootId = "boot-test-1",
        socModel = "SM8850",
        deviceModel = "TestDevice",
        deviceName = "test",
        slotSuffix = "_a",
        kernelRelease = "6.6.0",
        pageSizeBytes = 4096,
        isSm8850 = true,
        debugfsPath = "/sys/kernel/debug",
        debugfsPrivateNs = true,
        adjBackend = AdjBackend.NVMEM,
        adjAvailable = true,
        adjSetNodePresent = true,
        adjError = null,
        firstSdamIndex = firstSdamIndex,
        previousTargetIndex = previousTargetIndex,
        stagedThisBootIndex = null,
        firmwareOverrideIndex = null,
        sdamCpussIndex = firstSdamIndex,
        sdamGlobalIndex = 1,
        reg7151Hex = "0x9a",
        pdpCdbPath = "/dev/block/by-name/pdp_cdb_a",
        pdpCdbSha256 = "0".repeat(64),
        pdpCdb = pdpCdb,
        pdpCdbError = null,
        pdpFwPath = null,
        pdpHardwareLimits = null,
        pdpFwError = null,
        cdtPath = "/dev/block/by-name/cdt",
        cdtStatus = CdtStatus(state = CdtState.STOCK, version = 1, key7Value = 0, keyPairs = emptyList(), detail = "stock"),
        scmiModuleAsset = null,
        scmiSource = ScmiDataSource.ENERGY_MODEL,
        scmiError = null,
        scmiPoints = scmiPoints,
        qualityReport = null,
        baselineSource = baselineSource,
        baselinePoints = baselinePoints,
        systemProbe = SystemProbeInfo(),
        adjDirPath = null,
        regmapNode = null,
    )

    @Test
    fun buildSnapshotRunsFullPipelineAndWithUpdatedBaselineRecomputesDerivedState() {
        val baseline = makeBaselinePoints()
        // Non-uniform undervolt on Set 2 so it is uniquely distinguishable from flat drift.
        val set1 = makeSetProfile(1, List(6) { 0 }, List(6) { 0 })
        val set2 = makeSetProfile(2, listOf(0, -4, -8, -12, -16, -20), listOf(0, -4, -12, -16, -20, -24))
        val pdp = makePdpCdb(listOf(set1, set2))
        val liveSet2 = baseline.map { pt ->
            val delta = if (pt.domain == 0) listOf(0, -4, -8, -12, -16, -20)[pt.levelIndex]
            else listOf(0, -4, -12, -16, -20, -24)[pt.levelIndex]
            pt.copy(voltageMv = pt.voltageMv + delta)
        }

        // First assemble without baseline: no estimates or SCMI inference yet.
        val withoutBaseline = assemble(pdp, liveSet2, baselinePoints = null, baselineSource = BaselineSource.NONE)
        assertNull(withoutBaseline.bootSet.scmiInferredIndex)
        assertTrue(withoutBaseline.setEstimates.isEmpty())
        assertEquals(BaselineSource.NONE, withoutBaseline.baselineSource)

        // Updating baseline via shared assembler must match fresh buildSnapshot output.
        val updated = DeviceSnapshotAssembler.withUpdatedBaseline(withoutBaseline, baseline)
        val fresh = assemble(pdp, liveSet2, baselinePoints = baseline, baselineSource = BaselineSource.VOLTSET)

        assertEquals(BaselineSource.VOLTSET, updated.baselineSource)
        assertEquals(2, updated.bootSet.scmiInferredIndex)
        assertFalse(updated.bootSet.scmiAmbiguousAcrossDriftModels)
        assertEquals(fresh.bootSet, updated.bootSet)
        assertEquals(fresh.setEstimates, updated.setEstimates)
        assertEquals(fresh.voltageDiffRows, updated.voltageDiffRows)
        assertEquals(fresh.compatibility, updated.compatibility)
        assertEquals(baseline.size, updated.voltageDiffRows.size)
        assertTrue(updated.voltageDiffRows.any { it.domain == 1 && it.deltaMv == -24 })
    }

    @Test
    fun buildSnapshotAndWithUpdatedBaselinePropagateAmbiguousDriftFlag() {
        val baseline = makeBaselinePoints()
        // Set 1 is 0 mV; Set 2 is a flat -4 mV across all points, which is indistinguishable from -4 mV CPRH drift on Set 1.
        val set1 = makeSetProfile(1, List(6) { 0 }, List(6) { 0 })
        val set2 = makeSetProfile(2, List(6) { -4 }, List(6) { -4 })
        val pdp = makePdpCdb(listOf(set1, set2))
        val flatShiftedLive = baseline.map { it.copy(voltageMv = it.voltageMv - 4) }

        val fresh = assemble(pdp, flatShiftedLive, baselinePoints = baseline, firstSdamIndex = 0, previousTargetIndex = 1)
        assertTrue(fresh.bootSet.scmiAmbiguousAcrossDriftModels)
        assertNull(fresh.bootSet.scmiInferredIndex)

        val withoutBaseline = assemble(pdp, flatShiftedLive, baselinePoints = null, firstSdamIndex = 0, previousTargetIndex = 1)
        val updated = DeviceSnapshotAssembler.withUpdatedBaseline(withoutBaseline, baseline)
        assertTrue(updated.bootSet.scmiAmbiguousAcrossDriftModels)
        assertNull(updated.bootSet.scmiInferredIndex)
        assertEquals(fresh.bootSet, updated.bootSet)
    }

    @Test
    fun withUpdatedBaselineRejectsIncompleteClusterPoints() {
        val baseline = makeBaselinePoints()
        val pdp = makePdpCdb(listOf(makeSetProfile(1, List(6) { 0 }, List(6) { 0 })))
        val snap = assemble(pdp, baseline, baselinePoints = null)
        try {
            DeviceSnapshotAssembler.withUpdatedBaseline(snap, baseline.filter { it.domain == 0 })
            fail("Expected IllegalStateException for missing domain 1 baseline points")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("原厂基线缺少完整的 CPU 集群数据"))
        }
    }
}
