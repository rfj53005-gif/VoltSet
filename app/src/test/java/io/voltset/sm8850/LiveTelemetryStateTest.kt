package io.voltset.sm8850

import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.QptSessionTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTelemetryStateTest {
    @Test
    fun counterResetDropsOldPowerAndPmicButPreservesLatestRawFieldsAndHistory() {
        val start = checkNotNull(QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:10\tQPT_RAIL=cpu-l:20",
        ))
        val good = checkNotNull(QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:1200010\tQPT_RAIL=cpu-l:800020\t" +
                "FREQ_CPU0_KHZ=2000000\tVOLT_APC0_MV=800:800\tTEMP_CPU_MC=41000\tCPU_CORES=44,on",
        ))
        val reset = checkNotNull(QptPowerParser.parseStreamFrame(
            "QPT_SAMPLE_NS=3000000000\tQPT_RAIL=cpu-m:0\tFREQ_CPU0_KHZ=900000\tCPU_CORES=?,off",
        ))
        val delta = checkNotNull(QptPowerParser.computeDelta(start, good))
        val stats = QptSessionTracker().add(delta)
        val live = LiveTelemetryState(running = true, inAppActive = true)
            .sampled(good, delta, stats, listOf(delta), false)
        assertEquals(800, live.activeVoltages?.apc0?.validMv)
        assertEquals(2000.0, checkNotNull(live.instant?.cpuTotalMw), 0.001)
        val next = live.sampled(reset, QptPowerParser.computeDelta(good, reset), stats, live.history, false)
        assertEquals(900_000, next.activeCpu0FreqKhz)
        assertNull(next.instant)
        assertNull(next.activeVoltages)
        assertNull(next.activeTempC)
        assertEquals(1, next.activeCoreStatuses.single().coreId)
        assertFalse(next.activeCoreStatuses.single().online)
        val stopped = live.stopped()
        assertFalse(stopped.running)
        assertNull(stopped.liveRaw)
        assertNull(stopped.instant)
        assertNull(stopped.activeVoltages)
        assertTrue(stopped.activeCoreStatuses.isEmpty())
        assertEquals(0, stopped.activeCpu0FreqKhz)
        assertEquals(stats, stopped.session)
        assertEquals(listOf(delta), stopped.history)
    }
}
