package io.voltset.sm8850.core

import java.util.Locale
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

    /** Result of SCMI running-Set inference with a concise diagnostic summary for reports. */
    data class ScmiInferenceResult(
        val setId: Int?,
        val summary: String,
        val ambiguousAcrossDriftModels: Boolean = false,
        val usedHint: Boolean = false,
    )

    /**
     * Infers the actively running OEM Set (1..7) by comparing live SCMI voltages against the
     * device's Set 1 stock baseline and each Set's predicted CX profile.
     *
     * Uses two passes:
     * 1. Match against the baseline without compensating for drift.
     * 2. Check bounded single-step (±4 mV) per-cluster CPRH cold-boot drift with strict post-shift
     *    alignment. Keep the unshifted result unless a different Set with genuine drift fits at
     *    least as well on the same full set of bins; report that overlap as ambiguous.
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
    ): Int? = inferRunningSetDetailed(
        sets = sets,
        scmiPoints = scmiPoints,
        baselinePoints = baselinePoints,
        setEstimates = setEstimates,
        cdtStatus = cdtStatus,
        preferredHintSetIds = preferredHintSetIds,
    ).setId

    fun inferRunningSetDetailed(
        sets: List<VoltageSetProfile>,
        scmiPoints: List<ScmiPoint>,
        baselinePoints: List<ScmiPoint>?,
        setEstimates: Map<Int, SetDeviceEstimate>,
        cdtStatus: CdtStatus,
        preferredHintSetIds: List<Int> = emptyList(),
    ): ScmiInferenceResult {
        if (cdtStatus.key7Enabled) {
            return ScmiInferenceResult(null, "已跳过(CDT Key 7 已开启)")
        }
        if (cdtStatus.state != CdtState.EMPTY && cdtStatus.state != CdtState.STOCK) {
            return ScmiInferenceResult(null, "已跳过(CDT 状态未确认)")
        }
        if (baselinePoints.isNullOrEmpty()) return ScmiInferenceResult(null, "无原厂基线")
        if (scmiPoints.isEmpty()) return ScmiInferenceResult(null, "无 SCMI 数据")
        if (sets.isEmpty()) return ScmiInferenceResult(null, "无 pdp_cdb 档位表")

        val baseByKey = baselinePoints
            .filter { it.exactFormulaMatch }
            .associateBy { it.domain to it.freqKhz }
        val comparableLive = scmiPoints.filter { it.exactFormulaMatch && (it.domain to it.freqKhz) in baseByKey }
        if (comparableLive.size < MIN_SCMI_MATCH_BINS) {
            return ScmiInferenceResult(null, "可比频点不足(${comparableLive.size}<$MIN_SCMI_MATCH_BINS)")
        }

        data class ResidualPoint(val domain: Int, val residualMv: Int)
        data class PreparedCandidate(
            val profile: VoltageSetProfile,
            val useLimits: Boolean,
            val residuals: List<ResidualPoint>,
        )
        data class Candidate(
            val setId: Int,
            val isNoOp: Boolean,
            val meanErr: Double,
            val driftPenalty: Int,
            val maxErr: Int,
            val pointCount: Int,
            val driftLabel: String = "",
        )
        data class UnshiftedFit(val setId: Int, val meanErr: Double, val maxErr: Int)

        val prepared = mutableListOf<PreparedCandidate>()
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

            val residuals = ArrayList<ResidualPoint>(comparableLive.size)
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
                residuals += ResidualPoint(domain = point.domain, residualMv = point.voltageMv - pred)
            }
            if (residuals.size >= MIN_SCMI_MATCH_BINS) {
                prepared += PreparedCandidate(profile = profile, useLimits = useLimits, residuals = residuals)
            }
        }
        if (prepared.isEmpty()) return ScmiInferenceResult(null, "无可比档位")

        fun fmtErr(v: Double): String = String.format(Locale.US, "%.1f", v)

        fun resolveContenders(accepted: MutableList<Candidate>, pass2: Boolean): ScmiInferenceResult? {
            if (accepted.isEmpty()) return null
            accepted.sortWith(compareBy({ it.meanErr }, { it.driftPenalty }, { it.maxErr }, { it.setId }))
            val best = accepted.first()
            val contenders = accepted.filter { it.meanErr <= best.meanErr + 0.5 }
            val errStr = fmtErr(best.meanErr)
            val prefix = if (pass2) "Pass2漂移${best.driftLabel}" else "Pass1"
            if (contenders.size == 1) {
                return ScmiInferenceResult(best.setId, "$prefix(err=${errStr}mV)")
            }
            val ids = contenders.joinToString("/") { it.setId.toString() }
            if (contenders.all { it.isNoOp }) {
                return ScmiInferenceResult(null, "${prefix}无偏移候选无法区分(候选${ids}, err=${errStr}mV)")
            }
            for (hint in preferredHintSetIds) {
                if (contenders.any { it.setId == hint }) {
                    return ScmiInferenceResult(hint, "${prefix}提示消歧(候选${ids}, err=${errStr}mV)", usedHint = true)
                }
            }
            val tiePrefix = if (pass2) "Pass2平票" else "平票无法区分"
            return ScmiInferenceResult(null, "$tiePrefix(候选${ids}, err=${errStr}mV)")
        }

        // Pass 1: collect candidates that fit without a boot-time drift.
        val pass1Accepted = mutableListOf<Candidate>()
        var closestUnshifted: UnshiftedFit? = null
        for (item in prepared) {
            var absSum = 0L
            var maxErr = 0
            var maxBelow = 0
            var within4 = 0
            for (rp in item.residuals) {
                val err = abs(rp.residualMv)
                val below = -rp.residualMv
                absSum += err
                if (err > maxErr) maxErr = err
                if (below > maxBelow) maxBelow = below
                if (err <= 4) within4++
            }
            val count = item.residuals.size.toDouble()
            val meanErr = absSum.toDouble() / count
            val within4Ratio = within4.toDouble() / count
            val candidateFit = UnshiftedFit(item.profile.setId, meanErr, maxErr)
            if (closestUnshifted == null ||
                candidateFit.meanErr < closestUnshifted.meanErr ||
                (candidateFit.meanErr == closestUnshifted.meanErr &&
                    (candidateFit.maxErr < closestUnshifted.maxErr ||
                        (candidateFit.maxErr == closestUnshifted.maxErr && candidateFit.setId < closestUnshifted.setId)))
            ) {
                closestUnshifted = candidateFit
            }
            val ok = if (item.useLimits) {
                meanErr <= 2.5 && within4Ratio >= 0.85 && maxErr <= 8
            } else {
                meanErr <= 3.0 && within4Ratio >= 0.80 && maxBelow <= 8
            }
            if (ok) {
                pass1Accepted += Candidate(
                    setId = item.profile.setId,
                    isNoOp = item.profile.clus0.isNoOp && item.profile.clus1.isNoOp,
                    meanErr = meanErr,
                    driftPenalty = 0,
                    maxErr = maxErr,
                    pointCount = item.residuals.size,
                )
            }
        }
        val pass1Result = resolveContenders(pass1Accepted, pass2 = false)

        // Pass 2: bounded single-step (±4 mV) per-cluster CPRH cold-boot drift compensation.
        val pass2Accepted = mutableListOf<Candidate>()
        val driftOptions = intArrayOf(0, -4, 4)
        for (item in prepared) {
            val driftByDomain = HashMap<Int, Int>(4)
            var driftPenalty = 0
            for (domain in item.residuals.asSequence().map { it.domain }.distinct()) {
                var bestDrift = 0
                var bestScore = Long.MAX_VALUE
                for (d in driftOptions) {
                    var score = 0L
                    for (rp in item.residuals) {
                        if (rp.domain == domain) score += abs(rp.residualMv - d)
                    }
                    if (score < bestScore || (score == bestScore && abs(d) < abs(bestDrift))) {
                        bestScore = score
                        bestDrift = d
                    }
                }
                driftByDomain[domain] = bestDrift
                driftPenalty += abs(bestDrift)
            }

            var absSum = 0L
            var maxErr = 0
            var maxBelow = 0
            var within4 = 0
            for (rp in item.residuals) {
                val drift = driftByDomain.getValue(rp.domain)
                val err = abs(rp.residualMv - drift)
                val below = -rp.residualMv + drift
                absSum += err
                if (err > maxErr) maxErr = err
                if (below > maxBelow) maxBelow = below
                if (err <= 4) within4++
            }
            val count = item.residuals.size.toDouble()
            val shiftedMeanErr = absSum.toDouble() / count
            val shiftedWithin4Ratio = within4.toDouble() / count
            val ok = if (item.useLimits) {
                shiftedMeanErr <= 1.5 && shiftedWithin4Ratio >= 0.90 && maxErr <= 4
            } else {
                shiftedMeanErr <= 2.0 && shiftedWithin4Ratio >= 0.85 && maxBelow <= 4
            }
            if (ok) {
                val driftLabel = driftByDomain.keys.sorted().joinToString("/") { dom ->
                    val d = driftByDomain.getValue(dom)
                    if (d > 0) "+$d" else d.toString()
                } + "mV"
                pass2Accepted += Candidate(
                    setId = item.profile.setId,
                    isNoOp = item.profile.clus0.isNoOp && item.profile.clus1.isNoOp,
                    meanErr = shiftedMeanErr,
                    driftPenalty = driftPenalty,
                    maxErr = maxErr,
                    pointCount = item.residuals.size,
                    driftLabel = driftLabel,
                )
            }
        }
        if (pass1Result != null) {
            // Don't turn a competing physical explanation into a confirmed Set. A
            // partially covered profile is not comparable to a full live fingerprint.
            val bestUnshifted = pass1Accepted.first()
            val unshifted = pass1Accepted.filter { it.meanErr <= bestUnshifted.meanErr + 0.5 }
            if (unshifted.all { it.pointCount == comparableLive.size }) {
                val unshiftedIds = unshifted.map { it.setId }.toSet()
                val competingDrift = pass2Accepted.filter {
                    it.pointCount == comparableLive.size && it.driftPenalty > 0 &&
                        it.meanErr <= bestUnshifted.meanErr && it.setId !in unshiftedIds
                }.sortedBy { it.setId }
                if (competingDrift.isNotEmpty()) {
                    val shifted = competingDrift.joinToString("/") { "${it.setId}[${it.driftLabel}]" }
                    return ScmiInferenceResult(
                        null,
                        "SCMI无法区分(无漂移候选${unshiftedIds.joinToString("/")}, 漂移候选$shifted)",
                        ambiguousAcrossDriftModels = true,
                    )
                }
            }
            return pass1Result
        }

        resolveContenders(pass2Accepted, pass2 = true)?.let { return it }

        val closest = closestUnshifted!!
        return ScmiInferenceResult(
            null,
            "误差超限(最接近Set ${closest.setId} err=${fmtErr(closest.meanErr)}mV max=${closest.maxErr}mV)",
        )
    }

    private const val MIN_SCMI_MATCH_BINS = 8
}
