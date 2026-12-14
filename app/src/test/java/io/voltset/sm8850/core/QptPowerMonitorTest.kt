package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QptPowerMonitorTest {
    @Test
    fun streamingFramesUseTheSamplersTimestamp() {
        val first = QptPowerParser.parseStreamFrame("QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:100")
        val last = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=3000000000\tQPT_RAIL=cpu-m:200100\tFREQ_CPU0_KHZ=1650000",
        )

        val delta = checkNotNull(QptPowerParser.computeDelta(checkNotNull(first), checkNotNull(last)))
        assertEquals(200.0, checkNotNull(delta.cpuMidMw), 0.01)
        assertEquals(1650000, delta.cpu0FreqKhz)
        assertNull(QptPowerParser.parseStreamFrame("QPT_SAMPLE_NS=2000000000\tFREQ_CPU0_KHZ=1650000"))
        assertNull(QptPowerParser.parseStreamFrame("QPT_SAMPLE_NS=invalid\tQPT_RAIL=cpu-m:100"))
    }

    @Test
    fun parseSampleSkipsDebugRailsAndParsesFrequencies() {
        val raw = """
            QPT_RAIL=cpu-m:503016512
            QPT_RAIL=cpu-l:27654080
            QPT_RAIL=gpu:115128192
            QPT_RAIL=nsp:0
            QPT_RAIL=debug-0:98602816
            FREQ_CPU0_KHZ=1900800
            FREQ_CPU1_KHZ=2841600
            FREQ_GPU_HZ=440000000
        """.trimIndent()

        val parsed = QptPowerParser.parseSample(raw, timestampNs = 1_000_000_000L)
        assertEquals(4, parsed.energyUjByRail.size)
        assertFalse("debug-0" in parsed.energyUjByRail)
        assertEquals(503016512L, parsed.energyUjByRail["cpu-m"])
        assertEquals(1900800, parsed.cpu0FreqKhz)
        assertEquals(2841600, parsed.cpu1FreqKhz)
        assertEquals(440000000L, parsed.gpuFreqHz)
    }

    @Test
    fun computeDeltaConvertsEnergyToMwAndGuardsCounterWrap() {
        val prev = QptRawSample(
            timestampNs = 1_000_000_000L,
            energyUjByRail = mapOf("cpu-m" to 1_000_000L, "cpu-l" to 2_000_000L, "gpu" to 500_000L, "nsp" to 10_000L),
        )
        val curr = QptRawSample(
            timestampNs = 2_000_000_000L,
            energyUjByRail = mapOf("cpu-m" to 1_600_000L, "cpu-l" to 2_900_000L, "gpu" to 300_000L, "nsp" to 10_000L),
            cpu0FreqKhz = 1200000,
        )

        val delta = QptPowerParser.computeDelta(prev, curr)
        assertNotNull(delta)
        assertEquals(600.0, delta!!.cpuMidMw!!, 0.01)
        assertEquals(900.0, delta.cpuLargeMw!!, 0.01)
        assertEquals(1500.0, delta.cpuTotalMw!!, 0.01)
        assertNull(delta.gpuMw)
        assertEquals(0.0, delta.nspMw!!, 0.01)
        assertEquals(1000L, delta.dtMs)

        // Too-short sampling interval returns null
        assertNull(QptPowerParser.computeDelta(prev, curr.copy(timestampNs = 1_010_000_000L)))
    }

    @Test
    fun summarizeSessionComputesDurationWeightedAverageAndRecordsRoundTrip() {
        val intervals = listOf(
            QptInstantPower(cpuMidMw = 400.0, cpuLargeMw = 600.0, gpuMw = 200.0, nspMw = 0.0, dtMs = 500L),
            QptInstantPower(cpuMidMw = 400.0, cpuLargeMw = 600.0, gpuMw = 200.0, nspMw = 0.0, dtMs = 500L),

            QptInstantPower(cpuMidMw = 700.0, cpuLargeMw = 900.0, gpuMw = 400.0, nspMw = 0.0, dtMs = 2000L),
        )
        val stats = QptPowerParser.summarizeSession(intervals)!!
        assertEquals(3, stats.sampleCount)
        assertEquals(3.0, stats.elapsedSec, 0.001)
        assertEquals(600.0, stats.avgCpuMidMw!!, 0.01)
        assertEquals(800.0, stats.avgCpuLargeMw!!, 0.01)
        assertEquals(1400.0, stats.avgCpuTotalMw!!, 0.01)
        assertEquals(333.33, stats.avgGpuMw!!, 0.1)

        val rec1 = QptPowerParser.buildSavedRecord(1, stats, 1700000000000L)!!
        val rec6 = rec1.copy(setId = 6, avgCpuTotalMw = 1260)
        val serialized = QptPowerParser.serializeRecords(mapOf(6 to rec6, 1 to rec1))
        val restored = QptPowerParser.deserializeRecords(serialized)

        assertEquals(2, restored.size)
        assertTrue(restored.containsKey(1))
        assertTrue(restored.containsKey(6))
        assertEquals(1400, restored[1]!!.avgCpuTotalMw)
        assertEquals(1260, restored[6]!!.avgCpuTotalMw)
    }

    @Test
    fun savedCpuPowerUsesThreeCompletePairedIntervalsOnly() {
        val a = QptInstantPower(1000.0, 2000.0, 100.0, null, 1000L, 1_200_000)
        val b = a.copy(cpuLargeMw = null, cpu0FreqKhz = 2_400_000)
        val c = a.copy(cpuMidMw = null, cpuLargeMw = 100.0)
        assertNull(b.cpuTotalMw)
        val tracker = QptSessionTracker(maxSamples = 5)
        tracker.add(a)
        tracker.add(b)
        val partial = tracker.add(b)
        assertEquals(3, partial.sampleCount)
        assertEquals(1, partial.completeCpuSamples)
        assertEquals(3000.0, checkNotNull(partial.avgCpuTotalMw), 0.001)
        assertNull(QptPowerParser.buildSavedRecord(1, partial, 0L))
        assertNull(QptPowerParser.summarizeSession(listOf(b, c))?.avgCpuMidMw)
        assertNull(QptPowerParser.buildSavedRecord(1, tracker.add(a), 0L))
        val stats = tracker.add(a.copy(dtMs = 2000L, cpuMidMw = 400.0, cpuLargeMw = 0.0))
        val saved = checkNotNull(QptPowerParser.buildSavedRecord(1, stats, 0L))
        assertEquals(3, saved.sampleCount)
        assertEquals(4, saved.elapsedSec)
        assertEquals(700, saved.avgCpuMidMw)
        assertEquals(1000, saved.avgCpuLargeMw)
        assertEquals(1700, saved.avgCpuTotalMw)
        assertEquals(1200, saved.avgCpu0Mhz)
        assertNull(QptPowerParser.buildSavedRecord(1, tracker.add(c), 0L))
        tracker.clear()
        assertEquals(0, tracker.add(c).completeCpuSamples)
    }

    @Test
    fun computeDeltaUsesPowerUwFallbackOnlyWhenEnergyDoesNotAdvance() {
        val rawPrev = """
            QPT_RAIL=cpu-m:500000000
            QPT_RAIL=gpu:100000000
            QPT_RAIL=debug-0:999
            QPT_POWER_UW=cpu-m:100000
            QPT_POWER_UW=gpu:50000
            QPT_POWER_UW=debug-0:12345
        """.trimIndent()
        val rawCurr = """
            QPT_RAIL=cpu-m:500250000
            QPT_RAIL=gpu:100000000
            QPT_POWER_UW=cpu-m:999000
            QPT_POWER_UW=gpu:42000
        """.trimIndent()

        val prev = QptPowerParser.parseSample(rawPrev, timestampNs = 1_000_000_000L)
        val curr = QptPowerParser.parseSample(rawCurr, timestampNs = 2_000_000_000L)
        assertFalse("debug-0" in prev.powerUwByRail)

        val delta = QptPowerParser.computeDelta(prev, curr)!!
        // cpu-m advanced by 250,000 uJ in 1s -> 250 mW takes precedence over QPT_POWER_UW=999 mW
        assertEquals(250.0, delta.cpuMidMw!!, 0.01)
        // gpu did not advance -> falls back to QPT_POWER_UW=42,000 uW -> 42 mW
        assertEquals(42.0, delta.gpuMw!!, 0.01)
    }

    @Test
    fun tempCpuMcAndTwelveColumnCsvPlusLegacyNineColumnBackwardCompatibility() {
        val first = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:100000\tQPT_RAIL=cpu-l:200000\tTEMP_CPU_MC=41500",
        )!!
        val second = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:500000\tQPT_RAIL=cpu-l:800000\tFREQ_CPU0_KHZ=1800000\tFREQ_CPU1_KHZ=2400000\tTEMP_CPU_MC=43250",
        )!!
        assertEquals(41.5, first.cpuTempC!!, 0.001)
        assertEquals(43.25, second.cpuTempC!!, 0.001)

        val delta = QptPowerParser.computeDelta(first, second)!!
        assertEquals(43.25, delta.cpuTempC!!, 0.001)

        val stats = QptPowerParser.summarizeSession(
            listOf(
                delta.copy(dtMs = 500L),
                delta.copy(dtMs = 500L),
                QptInstantPower(
                    cpuMidMw = 600.0,
                    cpuLargeMw = 800.0,
                    gpuMw = 120.0,
                    nspMw = 0.0,
                    cpu0FreqKhz = 2000000,
                    cpu1FreqKhz = 2800000,
                    cpuTempC = 45.25,
                    dtMs = 1000L,
                ),
            ),
        )!!
        assertEquals(1900, stats.avgCpu0Mhz)
        assertEquals(2600, stats.avgCpu1Mhz)
        assertEquals(44.25, stats.avgCpuTempC!!, 0.01)

        val rec3 = QptPowerParser.buildSavedRecord(3, stats, 1700000000123L)!!
        val serialized = QptPowerParser.serializeRecords(mapOf(3 to rec3))
        assertEquals(12, serialized.trim().split(',').size)

        val restored = QptPowerParser.deserializeRecords(serialized)
        assertEquals(1900, restored[3]!!.avgCpu0Mhz)
        assertEquals(2600, restored[3]!!.avgCpu1Mhz)
        assertEquals(44.3, restored[3]!!.avgCpuTempC!!, 0.01)

        val legacyNineCol = "1,3,3,500,700,1200,200,0,1700000000000\n"
        val legacyRestored = QptPowerParser.deserializeRecords(legacyNineCol)
        assertEquals(1, legacyRestored.size)
        assertEquals(1200, legacyRestored[1]!!.avgCpuTotalMw)
        assertEquals(0, legacyRestored[1]!!.avgCpu0Mhz)
        assertEquals(0, legacyRestored[1]!!.avgCpu1Mhz)
        assertNull(legacyRestored[1]!!.avgCpuTempC)
    }

    @Test
    fun sessionTrackerMatchesFullSummaryAcrossEvictionNullsResyncAndReset() {
        val tracker = QptSessionTracker(maxSamples = 4)
        val unbounded = QptSessionTracker(maxSamples = 0)
        assertNull(tracker.snapshot())
        assertFalse(tracker.isFrozen)

        val stream = listOf(
            QptInstantPower(100.0, 200.0, 50.0, 0.0, 1000L, 1200_000, 2000_000, 0L, 40.0),
            QptInstantPower(null, 300.0, null, 10.0, 2000L, 0, 2400_000, 0L, null),
            QptInstantPower(250.0, null, 80.0, null, 500L, 1800_000, 0, 0L, 44.5),
            QptInstantPower(0.0, 0.0, 0.0, 0.0, 1000L, 800_000, 1000_000, 0L, 41.0),
            QptInstantPower(0.0, 0.0, 0.0, 0.0, 1000L, 800_000, 1000_000, 0L, 41.0),
            QptInstantPower(0.0, 0.0, 0.0, 0.0, 1000L, 800_000, 1000_000, 0L, 41.0),
            QptInstantPower(400.0, 600.0, 120.0, 20.0, 1500L, 2200_000, 3200_000, 0L, 46.0),
            QptInstantPower(500.0, 700.0, 140.0, 30.0, 500L, 2400_000, 3400_000, 0L, 48.0),
            QptInstantPower(null, null, 90.0, null, 1000L, 0, 0, 0L, null),
        )

        val window = mutableListOf<QptInstantPower>()
        for ((idx, sample) in stream.withIndex()) {
            val inc = tracker.add(sample)
            val all = unbounded.add(sample)
            if (window.size >= 4) window.removeAt(0)
            window.add(sample)
            val ref = QptPowerParser.summarizeSession(window)!!
            val refAll = QptPowerParser.summarizeSession(stream.subList(0, idx + 1))!!

            assertEquals(ref.sampleCount, inc.sampleCount)
            assertEquals(window.count { it.hasCpuPair }, inc.completeCpuSamples)
            assertEquals(window.filter { it.hasCpuPair }.sumOf { it.dtMs } / 1000.0, inc.completeCpuSec, 1e-6)
            assertEquals(ref.elapsedSec, inc.elapsedSec, 1e-6)
            assertNullableEquals(ref.avgCpuMidMw, inc.avgCpuMidMw)
            assertNullableEquals(ref.avgCpuLargeMw, inc.avgCpuLargeMw)
            assertNullableEquals(ref.avgCpuTotalMw, inc.avgCpuTotalMw)
            assertNullableEquals(ref.avgGpuMw, inc.avgGpuMw)
            assertNullableEquals(ref.avgNspMw, inc.avgNspMw)
            assertEquals(ref.avgCpu0Mhz, inc.avgCpu0Mhz)
            assertEquals(ref.avgCpu1Mhz, inc.avgCpu1Mhz)
            assertNullableEquals(ref.avgCpuTempC, inc.avgCpuTempC)

            assertEquals(refAll.sampleCount, all.sampleCount)
            assertNullableEquals(refAll.avgCpuTotalMw, all.avgCpuTotalMw)
            assertEquals(window.takeLast(2), tracker.recentHistory(2))
            assertEquals(idx == 5, tracker.isFrozen)
        }

        tracker.clear()
        assertNull(tracker.snapshot())
        assertTrue(tracker.recentHistory(10).isEmpty())
        assertFalse(tracker.isFrozen)
    }

    @Test
    fun parsesPmicLiveVoltagesIgnoresCollapsedInSessionMeanAndMatchesScmi() {
        val frame1 = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:100000\tFREQ_CPU0_KHZ=1785600\tFREQ_CPU1_KHZ=883200\t" +
                "VOLT_APC0_MV=552:552\tVOLT_APC1_MV=0:516\tVOLT_AMX0_MV=736:736\tVOLT_AMX1_MV=0:664\t" +
                "VOLT_GFX_MV=0:464\tVOLT_CX_MV=608:608\tVOLT_MX_MV=736:736",
        )!!
        val frame2 = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:400000\tFREQ_CPU0_KHZ=1324800\tFREQ_CPU1_KHZ=2112000\t" +
                "VOLT_APC0_MV=504:504\tVOLT_APC1_MV=584:584\tVOLT_GFX_MV=464:464",
        )!!
        val frame3 = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=3000000000\tQPT_RAIL=cpu-m:700000\tFREQ_CPU0_KHZ=1324800\tFREQ_CPU1_KHZ=883200\t" +
                "VOLT_APC0_MV=496:496\tVOLT_APC1_MV=0:516\tVOLT_GFX_MV=0:464",
        )!!

        val v1 = checkNotNull(frame1.voltages)
        assertEquals(RailVoltage(552, 552), v1.apc0)
        assertEquals(RailVoltage(0, 516), v1.apc1)
        assertFalse(checkNotNull(v1.apc1).isActive)
        assertNull(checkNotNull(v1.apc1).activeMv)
        assertEquals(RailVoltage(608, 608), v1.cx)
        assertEquals(RailVoltage(736, 736), v1.mx)

        // Voltage-only frame (without QPT rails) still parses, while invalid values are rejected
        val voltOnly = QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=4000000000\tVOLT_APC0_MV=500:500\tVOLT_APC1_MV=99:500\tVOLT_GFX_MV=2000:2000",
        )!!
        assertEquals(RailVoltage(500, 500), voltOnly.voltages?.apc0)
        assertNull(voltOnly.voltages?.apc1)
        assertNull(voltOnly.voltages?.gfx)

        val d1 = QptPowerParser.computeDelta(frame1, frame2)!!
        val d2 = QptPowerParser.computeDelta(frame2, frame3)!!
        val tracker = QptSessionTracker(maxSamples = 10)
        tracker.add(d1)
        val stats = tracker.add(d2)
        // apc0 active in both (504, 496 -> avg 500), apc1 active only in d1 (584, collapsed in d2 -> avg 584)
        assertEquals(500, stats.avgApc0Mv)
        assertEquals(584, stats.avgApc1Mv)
        assertEquals(464, stats.avgGfxMv)
        val noEnergy = checkNotNull(QptPowerParser.computeDelta(frame3, voltOnly))
        assertNull(noEnergy.socTotalMw)
        repeat(3) { tracker.add(noEnergy) }
        assertFalse(tracker.isFrozen)

        val rows = listOf(
            VoltageDiffRow(0, 1324800L, 528, 556, -28, null),
            VoltageDiffRow(0, 1785600L, 576, 604, -28, null),
            VoltageDiffRow(1, 2112000L, 604, 624, -20, null),
        )
        assertEquals(576, QptPowerParser.matchScmiVoltageMv(rows, 0, 1785600))
        assertEquals(528, QptPowerParser.matchScmiVoltageMv(rows, 0, 1325000))
        assertEquals(604, QptPowerParser.matchScmiVoltageMv(rows, 1, 2112000))
        assertNull(QptPowerParser.matchScmiVoltageMv(rows, 1, 3800000))
        assertNull(QptPowerParser.matchScmiVoltageMv(rows, 0, 0))
    }

    @Test
    fun parsesCpuCoresTokensAndBuildsPerCoreVoltagesAcrossSharedRails() {
        val sample = checkNotNull(
            QptPowerParser.parseStreamFrame(
                "QPT_SAMPLE_NS=5000000000\tQPT_RAIL=cpu-m:500000\tFREQ_CPU0_KHZ=1785600\tFREQ_CPU1_KHZ=2438400\t" +
                    "VOLT_APC0_MV=552:552\tVOLT_APC1_MV=616:616\tCPU_CORES=12,on,35,off,bad,100,82,off",
            ),
        )
        assertEquals(7, sample.coreStatuses.size)
        assertEquals(CpuCoreStatus(0, true, 12), sample.coreStatuses[0])
        assertEquals(CpuCoreStatus(1, true, null), sample.coreStatuses[1])
        assertEquals(CpuCoreStatus(2, true, 35), sample.coreStatuses[2])
        assertEquals(CpuCoreStatus(3, false, null), sample.coreStatuses[3])
        assertEquals(CpuCoreStatus(5, true, 100), sample.coreStatuses[4])
        assertEquals(CpuCoreStatus(6, true, 82), sample.coreStatuses[5])
        assertEquals(CpuCoreStatus(7, false, null), sample.coreStatuses[6])

        val perCore = QptPowerParser.buildPerCoreVoltages(
            voltages = sample.voltages,
            coreStatuses = sample.coreStatuses,
            cpu0FreqKhz = sample.cpu0FreqKhz,
            cpu1FreqKhz = sample.cpu1FreqKhz,
        )
        assertEquals(8, perCore.size)
        // CPU 0..2 active on APC0 (552 mV), CPU 3 offline -> null activeMv with setMv preserved
        assertEquals(552, perCore[0].activeMv)
        assertEquals(12, perCore[0].loadPct)
        assertEquals(552, perCore[1].activeMv)
        assertNull(perCore[1].loadPct)
        assertEquals(552, perCore[2].activeMv)
        assertFalse(perCore[3].online)
        assertNull(perCore[3].activeMv)
        assertEquals(552, perCore[3].setMv)
        // A shared rail is not evidence that a particular unreported core is online.
        assertEquals("未读到", perCore[4].loadLabel())
        assertFalse(perCore[4].onlineReported)
        assertNull(perCore[4].activeMv)
        assertEquals(552, perCore[5].activeMv)
        assertEquals(100, perCore[5].loadPct)
        // CPU 6 active on APC1 (616 mV), CPU 7 offline
        assertEquals(616, perCore[6].activeMv)
        assertEquals(82, perCore[6].loadPct)
        assertEquals(1, perCore[6].domain)
        assertFalse(perCore[7].online)
        assertNull(perCore[7].activeMv)
        assertEquals(616, perCore[7].setMv)

        // Power-collapsed APC1 yields activeMv=null across online CPU 6..7 while keeping setMv
        val collapsed = QptPowerParser.buildPerCoreVoltages(
            voltages = LiveRailVoltages(apc0 = RailVoltage(484, 484), apc1 = RailVoltage(0, 516)),
            coreStatuses = listOf(CpuCoreStatus(0, true), CpuCoreStatus(6, true, 0), CpuCoreStatus(7, true, 0)),
            cpu0FreqKhz = 691200,
            cpu1FreqKhz = 883200,
        )
        assertEquals(484, collapsed[0].activeMv)
        assertNull(collapsed[6].activeMv)
        assertEquals(516, collapsed[6].setMv)
        assertEquals(0, collapsed[6].freqKhz)
    }

    @Test
    fun telemetryLabelsKeepMissingRailAndUnknownLoadSeparateFromSleep() {
        assertEquals("未读到", cpuRailVoltageLabel(null))
        assertEquals("簇休眠", cpuRailVoltageLabel(RailVoltage(0, 600)))
        assertEquals("616 mV", cpuRailVoltageLabel(RailVoltage(616, 620)))
        val cores = QptPowerParser.buildPerCoreVoltages(
            voltages = null,
            coreStatuses = listOf(CpuCoreStatus(0, true, 0), CpuCoreStatus(1, false), CpuCoreStatus(2, true)),
            cpu0FreqKhz = 0,
            cpu1FreqKhz = 0,
        )
        assertEquals(listOf("0%", "离线", "在线", "未读到"), cores.take(4).map { it.loadLabel() })
    }

    private fun assertNullableEquals(expected: Double?, actual: Double?) {
        if (expected == null) {
            assertNull(actual)
        } else {
            assertNotNull(actual)
            assertEquals(expected, actual!!, 1e-6)
        }
    }
}
