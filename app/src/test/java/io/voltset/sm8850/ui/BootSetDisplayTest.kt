package io.voltset.sm8850.ui

import io.voltset.sm8850.core.BootSetStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BootSetDisplayTest {
    @Test
    fun readbackDoesNotBecomeRunningSetWhenAnotherSetIsStaged() {
        val boot = BootSetStatus(5, 5, 6, null, scmiInferredIndex = 5)
        assertEquals(5, boot.runningIndex)
        assertEquals(6, boot.pendingIndex(6))
        assertEquals("SCMI 已核对", boot.displayBootLabel())
    }

    @Test
    fun distinguishesInferredConflictingAndAmbiguousStates() {
        val sdam = BootSetStatus(5, null, null, null)
        assertEquals("首次 SDAM 读回推定", sdam.displayBootLabel())
        assertEquals("首次 SDAM 读回与 SCMI 不一致", sdam.copy(scmiInferredIndex = 1).displayBootLabel())
        assertEquals("SCMI 无法唯一核对", sdam.copy(scmiAmbiguousAcrossDriftModels = true).displayBootLabel())
        val hint = sdam.copy(firstSdamIndex = 0, scmiInferredIndex = 5, scmiUsedHint = true)
        assertEquals("SCMI 结合提示推定", hint.displayBootLabel())
        assertEquals("固件锁定", hint.copy(firmwareIndex = 7).displayBootLabel())
    }

    @Test
    fun unobservedAndStockResetHaveDifferentEvidenceLabels() {
        val unknown = BootSetStatus(null, null, null, null)
        assertNull(unknown.runningIndex)
        assertEquals("缺少开机档位证据", unknown.displayBootLabel())
        assertEquals("SDAM 初始索引 0", unknown.copy(firstSdamIndex = 0).displayBootLabel())
        assertEquals("还原 Set 1 后默认档", unknown.copy(firstSdamIndex = 0, previousTargetIndex = 1).displayBootLabel())
    }
}
