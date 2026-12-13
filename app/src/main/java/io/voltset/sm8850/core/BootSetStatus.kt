package io.voltset.sm8850.core

/** SDAM observations are tied to a boot session. Only the firmware can select the running rails. */
data class BootSetStatus(
    val firstSdamIndex: Int?,
    val previousTargetIndex: Int?,
    val stagedThisBootIndex: Int?,
    val firmwareIndex: Int?,
    val scmiInferredIndex: Int? = null,
    val scmiInferenceSummary: String? = null,
) {
    /** 本次开机应用内自动补写已把 SDAM 写回上次目标档（仅作来源标注）。 */
    val autoRestoredThisBoot: Boolean
        get() = stagedThisBootIndex != null && previousTargetIndex != null &&
            stagedThisBootIndex == previousTargetIndex

    /** 补写档与 SCMI 实测不一致：SDAM 写了，但固件可能没真正应用。 */
    val scmiConflictsWithRestored: Boolean
        get() = autoRestoredThisBoot && scmiInferredIndex != null &&
            stagedThisBootIndex != null && scmiInferredIndex != stagedThisBootIndex

    /** Firmware cleared SDAM2 to 0 on reboot right after the user explicitly restored Set 1. */
    val stockResetToZeroAfterSet1: Boolean
        get() = previousTargetIndex == 1 && firstSdamIndex == 0

    val rebootReadbackMismatch: Boolean
        get() = previousTargetIndex != null && firstSdamIndex != null &&
            previousTargetIndex != firstSdamIndex && !stockResetToZeroAfterSet1

    private val sdamConfirmedIndex: Int?
        get() = when {
            rebootReadbackMismatch -> null
            firstSdamIndex != null && firstSdamIndex in 1..7 -> firstSdamIndex
            stockResetToZeroAfterSet1 -> 1
            else -> null
        }

    /** True when SDAM alone could not confirm the running Set, so live SCMI verified it against baseline. */
    val inferredFromScmi: Boolean
        get() = firmwareIndex == null &&
            sdamConfirmedIndex == null &&
            scmiInferredIndex != null && scmiInferredIndex in 1..7

    /** True when SDAM kept an undervolt Set across reboot, yet live SCMI still matches stock Set 1. */
    val sdamUnappliedByFirmware: Boolean
        get() = firmwareIndex == null &&
            firstSdamIndex != null && firstSdamIndex in 2..7 && !rebootReadbackMismatch &&
            scmiInferredIndex == 1

    val runningIndex: Int?
        get() = firmwareIndex
            ?: stagedThisBootIndex?.takeIf { it in 1..7 && autoRestoredThisBoot }
            ?: sdamConfirmedIndex
            ?: scmiInferredIndex?.takeIf { it in 1..7 }

    /** Use the SCMI inference when it is the only evidence or differs from the SDAM-based Set. */
    internal val scmiSwitchReferenceIndex: Int?
        get() = scmiInferredIndex?.takeIf {
            firmwareIndex == null && it in 1..7 && (inferredFromScmi || it != runningIndex)
        }

    /**
     * True when CPU is verified running an undervolt Set (2..7) via SCMI,
     * yet SDAM2 was cleared/reset by firmware/system without the user staging another Set this boot.
     */
    fun isSdamResetAfterBoot(liveSdamIndex: Int?): Boolean {
        if (firmwareIndex != null || stagedThisBootIndex != null || !inferredFromScmi) return false
        val running = runningIndex?.takeIf { it in 2..7 } ?: return false
        return liveSdamIndex != null && liveSdamIndex != running
    }

    fun pendingIndex(liveSdamIndex: Int?): Int? {
        if (firmwareIndex != null || liveSdamIndex == null || liveSdamIndex !in 1..7) return null
        if (isSdamResetAfterBoot(liveSdamIndex)) return null
        val current = runningIndex
        return liveSdamIndex.takeIf { if (current != null) it != current else it == stagedThisBootIndex }
    }
}
