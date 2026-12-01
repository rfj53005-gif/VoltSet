package io.voltset.sm8850.core

import kotlin.math.abs

/** Per-frequency simulation result under the device's stock baseline and `pdp` hardware limits. */
data class BinVoltageEstimate(
    val freqKhz: Long,
    val baselineMv: Int,
    val estimatedMv: Int,
    val deltaMv: Int,
    val cdbOffsetMv: Int,
    val floorMv: Int,
    val ceilMv: Int,
    val clampedByFloor: Boolean,
    val clampedByMonotonicity: Boolean,
    val atStockCeiling: Boolean,
)

/** Cluster-wide simulated voltage delta summary for one Set profile on the current chip. */
data class ClusterSetEstimate(
    val domain: Int,
    val totalBins: Int,
    val loweredBins: Int,
    val minDeltaMv: Int,
    val maxDeltaMv: Int,
    val floorClampedBins: Int,
    val monotonicityClampedBins: Int,
    val ceilingRiskBins: Int,
    val hasRoundingVariance: Boolean,
    val bins: List<BinVoltageEstimate>,
) {
    /** Target minus running Set, using only matching frequencies from the same stock baseline. */
    fun compareWith(running: ClusterSetEstimate?): ClusterVoltageStats? {
        if (running == null || domain != running.domain) return null
        val runningByFreq = running.bins.associateBy { it.freqKhz }
        val deltas = bins.mapNotNull { target ->
            runningByFreq[target.freqKhz]?.takeIf { it.baselineMv == target.baselineMv }
                ?.let { target.estimatedMv - it.estimatedMv }
        }
        if (deltas.isEmpty()) return null
        return ScmiPlanParser.summarizeDeltas(domain, deltas.size, deltas)
    }
}

/** Full per-device predicted voltage deltas for one Set profile across PDP0 and PDP1. */
data class SetDeviceEstimate(
    val setId: Int,
    val clus0: ClusterSetEstimate?,
    val clus1: ClusterSetEstimate?,
) {
    fun forDomain(domain: Int): ClusterSetEstimate? = when (domain) {
        0 -> clus0
        1 -> clus1
        else -> null
    }
}

/**
 * Simulates SM8850 PDP voltage calculation (`0x20029b44`) from the device's own Set 1 SCMI baseline,
 * `pdp_cdb` OEM Set rules, and `pdp` firmware hardware `[floor, ceil]` limits:
 *
 *   1. Accumulate `ALL + FREQ + PSTATE` `cx_mv` for the bin;
 *   2. Add to stock Set 1 OLV and clamp to `[cxFloorMv, cxCeilMv]`;
 *   3. Round UP to 4 mV PMIC step;
 *   4. Enforce ascending monotonic voltage across frequency bins.
 */
object VoltageSetEstimator {
    fun estimateAll(
        sets: List<VoltageSetProfile>,
        baselinePoints: List<ScmiPoint>?,
        limits: PdpHardwareLimits?,
    ): Map<Int, SetDeviceEstimate> {
        if (baselinePoints.isNullOrEmpty() || limits == null || sets.isEmpty()) return emptyMap()
        val byDomain = baselinePoints.groupBy { it.domain }
        val stock0 = prepareBaseline(byDomain[0].orEmpty(), limits.clus0)
        val stock1 = prepareBaseline(byDomain[1].orEmpty(), limits.clus1)
        val out = LinkedHashMap<Int, SetDeviceEstimate>(sets.size)
        for (set in sets) {
            val est0 = estimatePreparedCluster(set.clus0, stock0)
            val est1 = estimatePreparedCluster(set.clus1, stock1)
            if (est0 != null || est1 != null) {
                out[set.setId] = SetDeviceEstimate(setId = set.setId, clus0 = est0, clus1 = est1)
            }
        }
        return out
    }

    fun estimateCluster(
        summary: ClusterSetSummary,
        baseline: List<ScmiPoint>,
        limits: ClusterHardwareLimits,
    ): ClusterSetEstimate? {
        if (summary.cluster != limits.domain) return null
        return estimatePreparedCluster(summary, prepareBaseline(baseline, limits))
    }

    private data class StockBin(val point: ScmiPoint, val limit: FreqVoltageLimit)

    private fun prepareBaseline(baseline: List<ScmiPoint>, limits: ClusterHardwareLimits?): List<StockBin> {
        if (limits == null) return emptyList()
        return baseline.sortedBy { it.freqKhz }.map { point ->
            if (point.domain != limits.domain || !point.exactFormulaMatch) return emptyList()
            StockBin(point, limits.limitsByFreqKhz[point.freqKhz] ?: return emptyList())
        }
    }

    private fun estimatePreparedCluster(summary: ClusterSetSummary, stock: List<StockBin>): ClusterSetEstimate? {
        if (stock.isEmpty()) return null
        var prevMv = 0
        var hasRoundingVariance = false
        var floorClampedBins = 0
        var monotonicityClampedBins = 0
        var ceilingRiskBins = 0
        var loweredBins = 0
        val bins = ArrayList<BinVoltageEstimate>(stock.size)

        for ((point, lim) in stock) {
            val offset = summary.predictedCxOffsetForBin(point.freqKhz, point.levelIndex)
            if (offset % 4 != 0) hasRoundingVariance = true

            val atStockCeiling = point.voltageMv >= lim.cxCeilMv && offset < 0
            if (atStockCeiling) ceilingRiskBins++

            val raw = point.voltageMv + offset
            val clampedByFloor = raw < lim.cxFloorMv
            if (clampedByFloor) floorClampedBins++

            val clamped = raw.coerceIn(lim.cxFloorMv, lim.cxCeilMv)
            val rem = clamped and 3
            val aligned = if (rem != 0) clamped + 4 - rem else clamped

            val clampedByMonotonicity = prevMv > 0 && aligned < prevMv
            if (clampedByMonotonicity) monotonicityClampedBins++
            val finalMv = if (clampedByMonotonicity) prevMv else aligned
            prevMv = finalMv

            val delta = finalMv - point.voltageMv
            if (delta < 0) loweredBins++

            bins += BinVoltageEstimate(
                freqKhz = point.freqKhz,
                baselineMv = point.voltageMv,
                estimatedMv = finalMv,
                deltaMv = delta,
                cdbOffsetMv = offset,
                floorMv = lim.cxFloorMv,
                ceilMv = lim.cxCeilMv,
                clampedByFloor = clampedByFloor,
                clampedByMonotonicity = clampedByMonotonicity,
                atStockCeiling = atStockCeiling,
            )
        }

        return ClusterSetEstimate(
            domain = summary.cluster,
            totalBins = bins.size,
            loweredBins = loweredBins,
            minDeltaMv = bins.minOf { it.deltaMv },
            maxDeltaMv = bins.maxOf { it.deltaMv },
            floorClampedBins = floorClampedBins,
            monotonicityClampedBins = monotonicityClampedBins,
            ceilingRiskBins = ceilingRiskBins,
            hasRoundingVariance = hasRoundingVariance,
            bins = bins,
        )
    }

    /**
     * Infers the actively running OEM Set (1..7) by comparing live SCMI voltages against the
     * device's Set 1 stock baseline and each Set's predicted CX profile.
     *
     * Safety boundaries:
     * - Refuses inference when CDT Key 7 is active or CDT status is unverified (CDT shifts SCMI).
     * - Requires at least 8 exact-formula comparable frequency bins.
     * - Breaks identical-CX ties (e.g. Sets differing only in MX) using [preferredHintSetIds],
     *   or canonical Set 1 if all tied candidates are no-op; otherwise returns null rather than guessing.
     */
    fun inferRunningSetFromScmi(
        sets: List<VoltageSetProfile>,
        scmiPoints: List<ScmiPoint>,
        baselinePoints: List<ScmiPoint>?,
        setEstimates: Map<Int, SetDeviceEstimate>,
        cdtStatus: CdtStatus,
        preferredHintSetIds: List<Int> = emptyList(),
    ): Int? {
        if (cdtStatus.key7Enabled || (cdtStatus.state != CdtState.EMPTY && cdtStatus.state != CdtState.STOCK)) {
            return null
        }
        if (sets.isEmpty() || scmiPoints.isEmpty() || baselinePoints.isNullOrEmpty()) return null

        val baseByKey = baselinePoints
            .filter { it.exactFormulaMatch }
            .associateBy { it.domain to it.freqKhz }
        val comparableLive = scmiPoints.filter { it.exactFormulaMatch && (it.domain to it.freqKhz) in baseByKey }
        if (comparableLive.size < MIN_SCMI_MATCH_BINS) return null

        data class Candidate(
            val setId: Int,
            val isNoOp: Boolean,
            val meanErr: Double,
            val maxErr: Int,
        )

        val accepted = mutableListOf<Candidate>()
        for (profile in sets) {
            if (profile.setId !in 1..7) continue
            val est = setEstimates[profile.setId]
            val estByKey = if (est != null) {
                buildMap {
                    est.clus0?.bins?.forEach { put(0 to it.freqKhz, it.estimatedMv) }
                    est.clus1?.bins?.forEach { put(1 to it.freqKhz, it.estimatedMv) }
                }
            } else {
                emptyMap()
            }
            val useLimits = estByKey.isNotEmpty() && comparableLive.all { (it.domain to it.freqKhz) in estByKey }

            var absSum = 0L
            var maxErr = 0
            var maxBelow = 0
            var within4 = 0
            var count = 0
            for (point in comparableLive) {
                val key = point.domain to point.freqKhz
                val pred = if (useLimits) {
                    estByKey.getValue(key)
                } else {
                    val base = baseByKey.getValue(key)
                    val offset = profile.predictedCxOffsetForBin(point.domain, point.freqKhz, point.levelIndex)
                        ?: continue
                    val raw = base.voltageMv + offset
                    val rem = raw and 3
                    if (rem != 0) raw + 4 - rem else raw
                }
                val err = abs(point.voltageMv - pred)
                val below = pred - point.voltageMv
                absSum += err
                if (err > maxErr) maxErr = err
                if (below > maxBelow) maxBelow = below
                if (err <= 4) within4++
                count++
            }
            if (count < MIN_SCMI_MATCH_BINS) continue
            val meanErr = absSum.toDouble() / count.toDouble()
            val within4Ratio = within4.toDouble() / count.toDouble()
            val ok = if (useLimits) {
                meanErr <= 2.5 && within4Ratio >= 0.85 && maxErr <= 8
            } else {
                meanErr <= 3.0 && within4Ratio >= 0.80 && maxBelow <= 8
            }
            if (ok) {
                accepted += Candidate(
                    setId = profile.setId,
                    isNoOp = profile.clus0.isNoOp && profile.clus1.isNoOp,
                    meanErr = meanErr,
                    maxErr = maxErr,
                )
            }
        }
        if (accepted.isEmpty()) return null
        accepted.sortWith(compareBy({ it.meanErr }, { it.maxErr }, { it.setId }))
        val best = accepted.first()
        val contenders = accepted.filter { it.meanErr <= best.meanErr + 0.5 }
        if (contenders.size == 1) return best.setId
        for (hint in preferredHintSetIds) {
            if (contenders.any { it.setId == hint }) return hint
        }
        if (contenders.all { it.isNoOp } && contenders.any { it.setId == 1 }) return 1
        return null
    }

    private const val MIN_SCMI_MATCH_BINS = 8
}
