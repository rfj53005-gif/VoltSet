package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootSetStatusTest {
    @Test
    fun stagedSetBecomesFirstReadAfterSuccessfulReboot() {
        val beforeReboot = BootSetStatus(2, null, 6, null)
        assertEquals(2, beforeReboot.runningIndex)
        assertEquals(6, beforeReboot.pendingIndex(6))

        val afterReboot = BootSetStatus(6, 6, null, null)
        assertEquals(6, afterReboot.runningIndex)
        assertNull(afterReboot.copy(scmiInferredIndex = 6).scmiSwitchReferenceIndex)
        assertFalse(afterReboot.rebootReadbackMismatch)
        assertNull(afterReboot.pendingIndex(6))
    }

    @Test
    fun mismatchedReadbackDoesNotBecomeTheRunningSet() {
        val afterReboot = BootSetStatus(1, 6, null, null)
        assertTrue(afterReboot.rebootReadbackMismatch)
        assertNull(afterReboot.runningIndex)
        assertNull(afterReboot.pendingIndex(1))

        val stagedAgain = afterReboot.copy(stagedThisBootIndex = 3)
        assertNull(stagedAgain.runningIndex)
        assertEquals(3, stagedAgain.pendingIndex(3))
        assertNull(stagedAgain.pendingIndex(4))
    }

    @Test
    fun firmwareLockTakesPrecedenceAndZeroIsNotASet() {
        val unlocked = BootSetStatus(0, null, null, null)
        assertNull(unlocked.runningIndex)
        assertNull(unlocked.pendingIndex(0))

        val locked = BootSetStatus(2, 6, null, 4, scmiInferredIndex = 1)
        assertEquals(4, locked.runningIndex)
        assertNull(locked.scmiSwitchReferenceIndex)
        assertNull(locked.pendingIndex(2))
    }

    @Test
    fun scmiVerificationResolvesSdamResetWithoutBogusPendingReboot() {
        // SDAM2 reset to Set 1 (or 0) after boot, while SCMI proves Set 6 is active on hardware.
        val resetToSet1 = BootSetStatus(
            firstSdamIndex = 1,
            previousTargetIndex = 6,
            stagedThisBootIndex = null,
            firmwareIndex = null,
            scmiInferredIndex = 6,
        )
        assertTrue(resetToSet1.rebootReadbackMismatch)
        assertTrue(resetToSet1.inferredFromScmi)
        assertFalse(resetToSet1.sdamUnappliedByFirmware)
        assertEquals(6, resetToSet1.runningIndex)
        assertEquals(6, resetToSet1.scmiSwitchReferenceIndex)
        assertTrue(resetToSet1.isSdamResetAfterBoot(1))
        assertTrue(resetToSet1.isSdamResetAfterBoot(0))
        // Must not tell the user "Set 1 is staged pending reboot" when SDAM2 was cleared by system.
        assertNull(resetToSet1.pendingIndex(1))

        // After user/auto-restore re-arms SDAM2 to Set 6, reset warning clears and no reboot is needed.
        val rearmed = resetToSet1.copy(stagedThisBootIndex = 6)
        assertEquals(6, rearmed.runningIndex)
        assertFalse(rearmed.isSdamResetAfterBoot(6))
        assertNull(rearmed.pendingIndex(6))

        // If the user explicitly stages Set 1 back, pendingIndex must report Set 1.
        val explicitStock = resetToSet1.copy(stagedThisBootIndex = 1)
        assertFalse(explicitStock.isSdamResetAfterBoot(1))
        assertEquals(1, explicitStock.pendingIndex(1))
    }

    @Test
    fun detectsDroppedToStockAndSdamUnappliedByFirmware() {
        // Actual drop to Set 1 across reboot: SCMI matches Set 1, SDAM was reset to 0/1.
        val dropped = BootSetStatus(
            firstSdamIndex = 0,
            previousTargetIndex = 6,
            stagedThisBootIndex = null,
            firmwareIndex = null,
            scmiInferredIndex = 1,
        )
        assertTrue(dropped.inferredFromScmi)
        assertEquals(1, dropped.runningIndex)
        assertFalse(dropped.isSdamResetAfterBoot(0))
        assertNull(dropped.pendingIndex(0))

        // SDAM preserved Set 6 across reboot, yet live SCMI still matches stock Set 1.
        val unapplied = BootSetStatus(
            firstSdamIndex = 6,
            previousTargetIndex = 6,
            stagedThisBootIndex = null,
            firmwareIndex = null,
            scmiInferredIndex = 1,
        )
        assertFalse(unapplied.inferredFromScmi)
        assertTrue(unapplied.sdamUnappliedByFirmware)
        assertEquals(6, unapplied.runningIndex)
        assertEquals(1, unapplied.scmiSwitchReferenceIndex)
        assertFalse(unapplied.isSdamResetAfterBoot(6))
    }
}
