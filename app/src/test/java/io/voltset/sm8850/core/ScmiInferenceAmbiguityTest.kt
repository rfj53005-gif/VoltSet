package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScmiInferenceAmbiguityTest {
    @Test
    fun differentSetWithEquallyGoodOrBetterBootDriftIsNotClaimedAsRunning() {
        val base = listOf(28, 29).flatMapIndexed { domain, count ->
            List(count) { levelIndex ->
                ScmiPoint(domain, levelIndex, 384_000L + levelIndex * 100_000L, 10_000, 600 + levelIndex * 16, true)
            }
        }
        fun offset(setId: Int, p: ScmiPoint): Int {
            val set5 = when {
                p.domain == 0 && p.levelIndex < 5 -> -4
                p.domain == 0 -> -8 - 4 * (p.levelIndex % 4)
                p.levelIndex == 0 -> -8
                else -> -12 - 4 * (p.levelIndex % 4)
            }
            return if (setId == 3 && p.levelIndex >= (if (p.domain == 0) 5 else 1)) set5 + 4 else set5
        }

        fun profile(setId: Int, domain: Int): ClusterSetSummary {
            val entries = base.filter { it.domain == domain }.map { p ->
                val cx = offset(setId, p)
                EffectiveAdjustment(AdjustMode.FREQ, p.freqKhz, cx, 0, cx, 0)
            }
            return ClusterSetSummary(
                domain, 0, 0, entries, entries.minOf { it.effectiveCxMv },
                entries.maxOf { it.effectiveCxMv }, 0, 0,
            )
        }

        fun limits(domain: Int) = ClusterHardwareLimits(domain, true, base.filter { it.domain == domain }
            .associate { it.freqKhz to FreqVoltageLimit(it.freqKhz, 400, 1200, 0, 400, 1200) })

        val sets = listOf(3, 5).map { id -> VoltageSetProfile(id, profile(id, 0), profile(id, 1)) }
        val estimates = VoltageSetEstimator.estimateAll(sets, base, PdpHardwareLimits(2, limits(0), limits(1)))
        val cdt = CdtStatus(CdtState.STOCK, 6, 0, emptyList(), "stock")

        for (est in listOf(estimates, emptyMap())) {
            fun infer(
                id: Int,
                drift: Int,
                hints: List<Int> = emptyList(),
                profiles: List<VoltageSetProfile> = sets,
            ) = VoltageSetEstimator.inferRunningSetDetailed(
                profiles, base.map { it.copy(voltageMv = it.voltageMv + offset(id, it) + drift) },
                base, est, cdt, hints,
            )

            assertEquals(3, infer(3, 0).setId)
            assertFalse(infer(3, 0).usedHint)
            val tied = infer(3, 0, listOf(3), listOf(sets[0], sets[0].copy(setId = 4)))
            assertEquals(3, tied.setId)
            assertTrue(tied.usedHint)
            assertEquals(5, infer(5, 0).setId)
            assertEquals(5, infer(5, 4, profiles = listOf(sets[1])).setId)
            for (hints in listOf(emptyList(), listOf(3), listOf(5))) {
                val result = infer(5, 4, hints)
                assertNull(result.setId)
                assertTrue(result.ambiguousAcrossDriftModels)
                assertEquals("SCMI无法区分(无漂移候选3, 漂移候选5[+4/+4mV])", result.summary)
            }
        }
    }

    @Test
    fun ambiguousScmiDoesNotCreateOnlyEvidenceOrARebootRequest() {
        val boot = BootSetStatus(
            firstSdamIndex = 0,
            previousTargetIndex = 5,
            stagedThisBootIndex = null,
            firmwareIndex = null,
            scmiAmbiguousAcrossDriftModels = true,
        )
        assertFalse(boot.inferredFromScmi)
        assertNull(boot.runningIndex)
        assertNull(boot.scmiSwitchReferenceIndex)
        assertNull(boot.pendingIndex(5))
        assertFalse(boot.isSdamResetAfterBoot(0))
        assertEquals(5, boot.copy(firstSdamIndex = 5).runningIndex) // Independent SDAM evidence.
        assertEquals(6, boot.copy(stagedThisBootIndex = 6).pendingIndex(6)) // Explicit user action.
    }
}
