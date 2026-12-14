package io.voltset.sm8850.core

import kotlin.math.roundToInt

/** Live PMIC hardware voltage readback (`validMv=0` indicates the rail is power-collapsed). */
data class RailVoltage(
    val validMv: Int,
    val setMv: Int,
) {
    val isActive: Boolean get() = validMv > 0
    val activeMv: Int? get() = validMv.takeIf { it > 0 }
}

/** Live online and CPU utilization snapshot for a single CPU core (`0..7`). */
data class CpuCoreStatus(
    val coreId: Int,
    val online: Boolean,
    val loadPct: Int? = null,
)

/** Per-core real-time view combining core state/load with its shared PMIC closed-loop rail voltage. */
data class PerCoreVoltage(
    val coreId: Int,
    val domain: Int,
    val online: Boolean,
    val loadPct: Int?,
    val freqKhz: Int,
    val activeMv: Int?,
    val setMv: Int?,
    val onlineReported: Boolean = true,
) {
    val isPowered: Boolean get() = activeMv != null

    /** Core status and load come from CPU counters, not the shared PMIC rail. */
    fun loadLabel(): String = when {
        !onlineReported -> "未读到"
        !online -> "离线"
        loadPct != null -> "${loadPct}%"
        else -> "在线"
    }
}

/** Missing telemetry is distinct from an explicit power-collapsed rail. */
internal fun cpuRailVoltageLabel(rail: RailVoltage?): String = when {
    rail == null -> "未读到"
    !rail.isActive -> "簇休眠"
    else -> "${rail.validMv} mV"
}

/** Snapshot of SM8850 PMH0110 real-time closed-loop rail voltages. */
data class LiveRailVoltages(
    val apc0: RailVoltage? = null,
    val apc1: RailVoltage? = null,
    val amx0: RailVoltage? = null,
    val amx1: RailVoltage? = null,
    val gfx: RailVoltage? = null,
    val cx: RailVoltage? = null,
    val mx: RailVoltage? = null,
) {
    val hasAny: Boolean
        get() = apc0 != null || apc1 != null || amx0 != null || amx1 != null ||
            gfx != null || cx != null || mx != null
}

/** Raw cumulative energy snapshot (`uJ`) read from `/sys/class/powercap/qpt:0:*`. */
data class QptRawSample(
    val timestampNs: Long,
    val energyUjByRail: Map<String, Long>,
    val powerUwByRail: Map<String, Long> = emptyMap(),
    val cpu0FreqKhz: Int = 0,
    val cpu1FreqKhz: Int = 0,
    val gpuFreqHz: Long = 0L,
    val cpuTempC: Double? = null,
    val voltages: LiveRailVoltages? = null,
    val coreStatuses: List<CpuCoreStatus> = emptyList(),
)

/** Per-interval average hardware power (`mW`) computed between two QPT energy samples. */
data class QptInstantPower(
    val cpuMidMw: Double?,
    val cpuLargeMw: Double?,
    val gpuMw: Double?,
    val nspMw: Double?,
    val dtMs: Long,
    val cpu0FreqKhz: Int = 0,
    val cpu1FreqKhz: Int = 0,
    val gpuFreqHz: Long = 0L,
    val cpuTempC: Double? = null,
    val voltages: LiveRailVoltages? = null,
    val coreStatuses: List<CpuCoreStatus> = emptyList(),
) {
    val cpuTotalMw: Double?
        get() = if (cpuMidMw == null && cpuLargeMw == null) {
            null
        } else {
            (cpuMidMw ?: 0.0) + (cpuLargeMw ?: 0.0)
        }

    val socTotalMw: Double?
        get() = if (cpuMidMw == null && cpuLargeMw == null && gpuMw == null && nspMw == null) {
            null
        } else {
            (cpuMidMw ?: 0.0) + (cpuLargeMw ?: 0.0) + (gpuMw ?: 0.0) + (nspMw ?: 0.0)
        }
}

/** Accumulated session average power (`mW`) weighted by each sample interval duration. */
data class QptSessionStats(
    val sampleCount: Int,
    val elapsedSec: Double,
    val avgCpuMidMw: Double?,
    val avgCpuLargeMw: Double?,
    val avgCpuTotalMw: Double?,
    val avgGpuMw: Double?,
    val avgNspMw: Double?,
    val avgCpu0Mhz: Int = 0,
    val avgCpu1Mhz: Int = 0,
    val avgCpuTempC: Double? = null,
    val avgApc0Mv: Int? = null,
    val avgApc1Mv: Int? = null,
    val avgGfxMv: Int? = null,
)

/** Saved hardware average power snapshot for a given OEM Set ID, used for Set-to-Set comparison. */
data class SavedSetPowerRecord(
    val setId: Int,
    val sampleCount: Int,
    val elapsedSec: Int,
    val avgCpuMidMw: Int,
    val avgCpuLargeMw: Int,
    val avgCpuTotalMw: Int,
    val avgGpuMw: Int,
    val avgNspMw: Int,
    val recordedAtMs: Long,
    val avgCpu0Mhz: Int = 0,
    val avgCpu1Mhz: Int = 0,
    val avgCpuTempC: Double? = null,
)

/**
 * Bounded (or unbounded when [maxSamples] <= 0) incremental accumulator for QPT session statistics.
 * Updates in O(1) per sample and periodically resyncs weighted sums on eviction to prevent drift.
 */
class QptSessionTracker(private val maxSamples: Int = 600) {
    private val samples = ArrayDeque<QptInstantPower>()
    private var sampleCount = 0
    private var totalMs = 0L
    private var evictionsSinceResync = 0
    private var zeroSocStreak = 0

    private val cpuMid = WeightedMetric()
    private val cpuLarge = WeightedMetric()
    private val cpuTotal = WeightedMetric()
    private val gpu = WeightedMetric()
    private val nsp = WeightedMetric()
    private val cpu0Mhz = WeightedMetric()
    private val cpu1Mhz = WeightedMetric()
    private val cpuTempC = WeightedMetric()
    private val apc0Mv = WeightedMetric()
    private val apc1Mv = WeightedMetric()
    private val gfxMv = WeightedMetric()

    val isFrozen: Boolean get() = zeroSocStreak >= 3

    fun add(sample: QptInstantPower): QptSessionStats {
        if (maxSamples > 0) {
            if (samples.size >= maxSamples) {
                val evicted = samples.removeFirst()
                subtractMetrics(evicted)
                evictionsSinceResync++
            }
            samples.addLast(sample)
        }
        addMetrics(sample)
        sampleCount = if (maxSamples > 0) samples.size else sampleCount + 1
        if (maxSamples > 0 && evictionsSinceResync >= maxSamples) {
            resync()
        }
        zeroSocStreak = if ((sample.socTotalMw ?: 0.0) <= 0.001) zeroSocStreak + 1 else 0
        return buildSnapshot()
    }

    fun snapshot(): QptSessionStats? = if (sampleCount == 0) null else buildSnapshot()

    fun recentHistory(limit: Int): List<QptInstantPower> {
        if (limit <= 0 || samples.isEmpty()) return emptyList()
        val start = (samples.size - limit).coerceAtLeast(0)
        val out = ArrayList<QptInstantPower>(samples.size - start)
        for (i in start until samples.size) {
            out.add(samples[i])
        }
        return out
    }

    fun clear() {
        samples.clear()
        sampleCount = 0
        totalMs = 0L
        evictionsSinceResync = 0
        zeroSocStreak = 0
        clearMetrics()
    }

    private fun addMetrics(sample: QptInstantPower) {
        val w = sample.dtMs.coerceAtLeast(1L)
        totalMs += w
        cpuMid.add(sample.cpuMidMw, w)
        cpuLarge.add(sample.cpuLargeMw, w)
        cpuTotal.add(sample.cpuTotalMw, w)
        gpu.add(sample.gpuMw, w)
        nsp.add(sample.nspMw, w)
        cpu0Mhz.add(sample.cpu0FreqKhz.takeIf { it > 0 }?.div(1000.0), w)
        cpu1Mhz.add(sample.cpu1FreqKhz.takeIf { it > 0 }?.div(1000.0), w)
        cpuTempC.add(sample.cpuTempC, w)
        apc0Mv.add(sample.voltages?.apc0?.activeMv?.toDouble(), w)
        apc1Mv.add(sample.voltages?.apc1?.activeMv?.toDouble(), w)
        gfxMv.add(sample.voltages?.gfx?.activeMv?.toDouble(), w)
    }

    private fun subtractMetrics(sample: QptInstantPower) {
        val w = sample.dtMs.coerceAtLeast(1L)
        totalMs = (totalMs - w).coerceAtLeast(0L)
        cpuMid.remove(sample.cpuMidMw, w)
        cpuLarge.remove(sample.cpuLargeMw, w)
        cpuTotal.remove(sample.cpuTotalMw, w)
        gpu.remove(sample.gpuMw, w)
        nsp.remove(sample.nspMw, w)
        cpu0Mhz.remove(sample.cpu0FreqKhz.takeIf { it > 0 }?.div(1000.0), w)
        cpu1Mhz.remove(sample.cpu1FreqKhz.takeIf { it > 0 }?.div(1000.0), w)
        cpuTempC.remove(sample.cpuTempC, w)
        apc0Mv.remove(sample.voltages?.apc0?.activeMv?.toDouble(), w)
        apc1Mv.remove(sample.voltages?.apc1?.activeMv?.toDouble(), w)
        gfxMv.remove(sample.voltages?.gfx?.activeMv?.toDouble(), w)
    }

    private fun clearMetrics() {
        cpuMid.clear()
        cpuLarge.clear()
        cpuTotal.clear()
        gpu.clear()
        nsp.clear()
        cpu0Mhz.clear()
        cpu1Mhz.clear()
        cpuTempC.clear()
        apc0Mv.clear()
        apc1Mv.clear()
        gfxMv.clear()
    }

    private fun resync() {
        totalMs = 0L
        evictionsSinceResync = 0
        clearMetrics()
        for (sample in samples) {
            addMetrics(sample)
        }
    }

    private fun buildSnapshot(): QptSessionStats = QptSessionStats(
        sampleCount = sampleCount,
        elapsedSec = totalMs.toDouble() / 1000.0,
        avgCpuMidMw = cpuMid.mean(),
        avgCpuLargeMw = cpuLarge.mean(),
        avgCpuTotalMw = cpuTotal.mean(),
        avgGpuMw = gpu.mean(),
        avgNspMw = nsp.mean(),
        avgCpu0Mhz = cpu0Mhz.mean()?.roundToInt() ?: 0,
        avgCpu1Mhz = cpu1Mhz.mean()?.roundToInt() ?: 0,
        avgCpuTempC = cpuTempC.mean(),
        avgApc0Mv = apc0Mv.mean()?.roundToInt(),
        avgApc1Mv = apc1Mv.mean()?.roundToInt(),
        avgGfxMv = gfxMv.mean()?.roundToInt(),
    )

    private class WeightedMetric {
        private var weightedSum = 0.0
        private var weightMs = 0L

        fun add(value: Double?, weight: Long) {
            if (value == null) return
            weightedSum += value * weight
            weightMs += weight
        }

        fun remove(value: Double?, weight: Long) {
            if (value == null) return
            weightMs -= weight
            if (weightMs <= 0L) {
                weightMs = 0L
                weightedSum = 0.0
            } else {
                weightedSum = (weightedSum - value * weight).coerceAtLeast(0.0)
            }
        }

        fun mean(): Double? = if (weightMs > 0L) weightedSum / weightMs.toDouble() else null

        fun clear() {
            weightedSum = 0.0
            weightMs = 0L
        }
    }
}

/** Parser and calculator for Qualcomm QPT hardware powercap energy counters. */
object QptPowerParser {
    private const val RAIL_CPU_MID = "cpu-m"
    private const val RAIL_CPU_LARGE = "cpu-l"
    private const val RAIL_GPU = "gpu"
    private const val RAIL_NSP = "nsp"
    private const val MIN_DT_NS = 50_000_000L
    private const val SAMPLE_PREFIX = "QPT_SAMPLE_NS="

    fun parseStreamFrame(line: String): QptRawSample? {
        if (!line.startsWith(SAMPLE_PREFIX)) return null
        val separator = line.indexOf('\t')
        if (separator <= SAMPLE_PREFIX.length) return null
        val timestampNs = line.substring(SAMPLE_PREFIX.length, separator).toLongOrNull()
            ?.takeIf { it > 0 } ?: return null
        return parseSample(line.substring(separator + 1).replace('\t', '\n'), timestampNs)
            .takeIf { it.energyUjByRail.isNotEmpty() || it.voltages?.hasAny == true }
    }

    private fun parseRailVoltage(value: String): RailVoltage? {
        val colon = value.indexOf(':')
        if (colon <= 0) return null
        val valid = value.substring(0, colon).trim().toIntOrNull() ?: return null
        val set = value.substring(colon + 1).trim().toIntOrNull() ?: return null
        if (set !in 300..1500) return null
        if (valid != 0 && valid !in 300..1500) return null
        return RailVoltage(validMv = valid, setMv = set)
    }

    fun matchScmiVoltageMv(rows: List<VoltageDiffRow>, domain: Int, freqKhz: Int): Int? {
        if (freqKhz <= 0 || rows.isEmpty()) return null
        val target = freqKhz.toLong()
        var bestRow: VoltageDiffRow? = null
        var bestDiff = Long.MAX_VALUE
        for (row in rows) {
            if (row.domain != domain) continue
            val diff = kotlin.math.abs(row.freqKhz - target)
            if (diff == 0L) return row.currentMv
            if (diff < bestDiff) {
                bestDiff = diff
                bestRow = row
            }
        }
        return if (bestDiff <= 15_000L) bestRow?.currentMv else null
    }

    private fun parseCoreStatuses(value: String): List<CpuCoreStatus> {
        if (value.isBlank()) return emptyList()
        val tokens = value.split(',')
        val out = ArrayList<CpuCoreStatus>(minOf(tokens.size, 8))
        for (i in tokens.indices) {
            if (i >= 8) break
            val tok = tokens[i].trim().lowercase()
            when (tok) {
                "off" -> out += CpuCoreStatus(coreId = i, online = false, loadPct = null)
                "on" -> out += CpuCoreStatus(coreId = i, online = true, loadPct = null)
                else -> {
                    val pct = tok.toIntOrNull()?.takeIf { it in 0..100 }
                    if (pct != null) {
                        out += CpuCoreStatus(coreId = i, online = true, loadPct = pct)
                    }
                }
            }
        }
        return out
    }

    fun buildPerCoreVoltages(
        voltages: LiveRailVoltages?,
        coreStatuses: List<CpuCoreStatus>,
        cpu0FreqKhz: Int,
        cpu1FreqKhz: Int,
    ): List<PerCoreVoltage> {
        val statusById = coreStatuses.associateBy { it.coreId }
        val out = ArrayList<PerCoreVoltage>(8)
        for (id in 0 until 8) {
            val domain = if (id < 6) 0 else 1
            val rail = if (domain == 0) voltages?.apc0 else voltages?.apc1
            val freq = if (domain == 0) cpu0FreqKhz else cpu1FreqKhz
            val status = statusById[id]
            val online = status?.online ?: if (domain == 0) true else (rail?.isActive == true || freq > 0)
            val powered = online && rail?.isActive == true
            out += PerCoreVoltage(
                coreId = id,
                domain = domain,
                online = online,
                loadPct = if (online) status?.loadPct else null,
                freqKhz = if (powered) freq else 0,
                activeMv = if (online) rail?.activeMv else null,
                setMv = rail?.setMv,
                onlineReported = status != null,
            )
        }
        return out
    }

    fun parseSample(output: String, timestampNs: Long): QptRawSample {
        val energyByRail = linkedMapOf<String, Long>()
        val powerByRail = linkedMapOf<String, Long>()
        var cpu0Freq = 0
        var cpu1Freq = 0
        var gpuFreq = 0L
        var cpuTempC: Double? = null
        var apc0: RailVoltage? = null
        var apc1: RailVoltage? = null
        var amx0: RailVoltage? = null
        var amx1: RailVoltage? = null
        var gfx: RailVoltage? = null
        var cx: RailVoltage? = null
        var mx: RailVoltage? = null
        var coreStatuses: List<CpuCoreStatus> = emptyList()

        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "QPT_RAIL" -> {
                    val colon = value.indexOf(':')
                    if (colon > 0) {
                        val rail = value.substring(0, colon).trim()
                        val uj = value.substring(colon + 1).trim().toLongOrNull()
                        if (rail.isNotEmpty() && !rail.startsWith("debug-") && uj != null && uj >= 0L) {
                            energyByRail[rail] = uj
                        }
                    }
                }
                "QPT_POWER_UW" -> {
                    val colon = value.indexOf(':')
                    if (colon > 0) {
                        val rail = value.substring(0, colon).trim()
                        val uw = value.substring(colon + 1).trim().toLongOrNull()
                        if (rail.isNotEmpty() && !rail.startsWith("debug-") && uw != null && uw >= 0L) {
                            powerByRail[rail] = uw
                        }
                    }
                }
                "FREQ_CPU0_KHZ" -> cpu0Freq = value.toIntOrNull()?.coerceAtLeast(0) ?: 0
                "FREQ_CPU1_KHZ" -> cpu1Freq = value.toIntOrNull()?.coerceAtLeast(0) ?: 0
                "FREQ_GPU_HZ" -> gpuFreq = value.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                "TEMP_CPU_MC" -> cpuTempC = value.toDoubleOrNull()?.takeIf { it in 1000.0..130000.0 }?.div(1000.0)
                "VOLT_APC0_MV" -> apc0 = parseRailVoltage(value)
                "VOLT_APC1_MV" -> apc1 = parseRailVoltage(value)
                "VOLT_AMX0_MV" -> amx0 = parseRailVoltage(value)
                "VOLT_AMX1_MV" -> amx1 = parseRailVoltage(value)
                "VOLT_GFX_MV" -> gfx = parseRailVoltage(value)
                "VOLT_CX_MV" -> cx = parseRailVoltage(value)
                "VOLT_MX_MV" -> mx = parseRailVoltage(value)
                "CPU_CORES" -> coreStatuses = parseCoreStatuses(value)
            }
        }

        val voltages = LiveRailVoltages(
            apc0 = apc0,
            apc1 = apc1,
            amx0 = amx0,
            amx1 = amx1,
            gfx = gfx,
            cx = cx,
            mx = mx,
        ).takeIf { it.hasAny }

        return QptRawSample(
            timestampNs = timestampNs,
            energyUjByRail = energyByRail,
            powerUwByRail = powerByRail,
            cpu0FreqKhz = cpu0Freq,
            cpu1FreqKhz = cpu1Freq,
            gpuFreqHz = gpuFreq,
            cpuTempC = cpuTempC,
            voltages = voltages,
            coreStatuses = coreStatuses,
        )
    }

    fun computeDelta(prev: QptRawSample, curr: QptRawSample): QptInstantPower? {
        val dtNs = curr.timestampNs - prev.timestampNs
        if (dtNs < MIN_DT_NS) return null

        fun railPowerMw(name: String): Double? {
            val e1 = prev.energyUjByRail[name] ?: return null
            val e2 = curr.energyUjByRail[name] ?: return null
            if (e2 < e1) return null
            if (e2 == e1) {
                val fallbackUw = curr.powerUwByRail[name]
                if (fallbackUw != null && fallbackUw > 0L) {
                    return fallbackUw.toDouble() / 1000.0
                }
            }
            return (e2 - e1).toDouble() * 1_000_000.0 / dtNs.toDouble()
        }

        val mid = railPowerMw(RAIL_CPU_MID)
        val large = railPowerMw(RAIL_CPU_LARGE)
        val gpu = railPowerMw(RAIL_GPU)
        val nsp = railPowerMw(RAIL_NSP)
        if (mid == null && large == null && gpu == null && nsp == null && curr.voltages?.hasAny != true) return null

        return QptInstantPower(
            cpuMidMw = mid,
            cpuLargeMw = large,
            gpuMw = gpu,
            nspMw = nsp,
            dtMs = dtNs / 1_000_000L,
            cpu0FreqKhz = curr.cpu0FreqKhz,
            cpu1FreqKhz = curr.cpu1FreqKhz,
            gpuFreqHz = curr.gpuFreqHz,
            cpuTempC = curr.cpuTempC,
            voltages = curr.voltages,
            coreStatuses = curr.coreStatuses,
        )
    }

    fun summarizeSession(samples: List<QptInstantPower>): QptSessionStats? {
        if (samples.isEmpty()) return null
        val totalMs = samples.sumOf { it.dtMs.coerceAtLeast(1L) }

        fun weightedMean(selector: (QptInstantPower) -> Double?): Double? {
            var weightedSum = 0.0
            var weightMs = 0L
            for (s in samples) {
                val v = selector(s) ?: continue
                val w = s.dtMs.coerceAtLeast(1L)
                weightedSum += v * w
                weightMs += w
            }
            return if (weightMs > 0L) weightedSum / weightMs.toDouble() else null
        }

        val mid = weightedMean { it.cpuMidMw }
        val large = weightedMean { it.cpuLargeMw }
        val cpuTotal = weightedMean { it.cpuTotalMw }
        val gpu = weightedMean { it.gpuMw }
        val nsp = weightedMean { it.nspMw }
        val cpu0Mhz = weightedMean { it.cpu0FreqKhz.takeIf { f -> f > 0 }?.div(1000.0) }?.roundToInt() ?: 0
        val cpu1Mhz = weightedMean { it.cpu1FreqKhz.takeIf { f -> f > 0 }?.div(1000.0) }?.roundToInt() ?: 0
        val tempC = weightedMean { it.cpuTempC }
        val avgApc0 = weightedMean { it.voltages?.apc0?.activeMv?.toDouble() }?.roundToInt()
        val avgApc1 = weightedMean { it.voltages?.apc1?.activeMv?.toDouble() }?.roundToInt()
        val avgGfx = weightedMean { it.voltages?.gfx?.activeMv?.toDouble() }?.roundToInt()

        return QptSessionStats(
            sampleCount = samples.size,
            elapsedSec = totalMs.toDouble() / 1000.0,
            avgCpuMidMw = mid,
            avgCpuLargeMw = large,
            avgCpuTotalMw = cpuTotal,
            avgGpuMw = gpu,
            avgNspMw = nsp,
            avgCpu0Mhz = cpu0Mhz,
            avgCpu1Mhz = cpu1Mhz,
            avgCpuTempC = tempC,
            avgApc0Mv = avgApc0,
            avgApc1Mv = avgApc1,
            avgGfxMv = avgGfx,
        )
    }

    fun buildSavedRecord(
        setId: Int,
        stats: QptSessionStats,
        recordedAtMs: Long,
    ): SavedSetPowerRecord? {
        val total = stats.avgCpuTotalMw ?: return null
        return SavedSetPowerRecord(
            setId = setId,
            sampleCount = stats.sampleCount,
            elapsedSec = stats.elapsedSec.roundToInt().coerceAtLeast(1),
            avgCpuMidMw = (stats.avgCpuMidMw ?: 0.0).roundToInt(),
            avgCpuLargeMw = (stats.avgCpuLargeMw ?: 0.0).roundToInt(),
            avgCpuTotalMw = total.roundToInt(),
            avgGpuMw = (stats.avgGpuMw ?: 0.0).roundToInt(),
            avgNspMw = (stats.avgNspMw ?: 0.0).roundToInt(),
            recordedAtMs = recordedAtMs,
            avgCpu0Mhz = stats.avgCpu0Mhz,
            avgCpu1Mhz = stats.avgCpu1Mhz,
            avgCpuTempC = stats.avgCpuTempC,
        )
    }

    fun serializeRecords(records: Map<Int, SavedSetPowerRecord>): String =
        records.values
            .sortedBy { it.setId }
            .joinToString("\n") { r ->
                val tempDeci = r.avgCpuTempC?.let { (it * 10.0).roundToInt() } ?: -1
                listOf(
                    r.setId,
                    r.sampleCount,
                    r.elapsedSec,
                    r.avgCpuMidMw,
                    r.avgCpuLargeMw,
                    r.avgCpuTotalMw,
                    r.avgGpuMw,
                    r.avgNspMw,
                    r.recordedAtMs,
                    r.avgCpu0Mhz,
                    r.avgCpu1Mhz,
                    tempDeci,
                ).joinToString(",")
            }

    fun deserializeRecords(raw: String?): Map<Int, SavedSetPowerRecord> {
        if (raw.isNullOrBlank()) return emptyMap()
        val map = linkedMapOf<Int, SavedSetPowerRecord>()
        for (line in raw.lineSequence()) {
            val cols = line.trim().split(',')
            if (cols.size < 9) continue
            val setId = cols[0].toIntOrNull()?.takeIf { it in 1..7 } ?: continue
            val sampleCount = cols[1].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val elapsedSec = cols[2].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val mid = cols[3].toIntOrNull()?.coerceAtLeast(0) ?: continue
            val large = cols[4].toIntOrNull()?.coerceAtLeast(0) ?: continue
            val total = cols[5].toIntOrNull()?.coerceAtLeast(0) ?: continue
            val gpu = cols[6].toIntOrNull()?.coerceAtLeast(0) ?: continue
            val nsp = cols[7].toIntOrNull()?.coerceAtLeast(0) ?: continue
            val ts = cols[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val cpu0Mhz = if (cols.size >= 12) cols[9].toIntOrNull()?.coerceAtLeast(0) ?: 0 else 0
            val cpu1Mhz = if (cols.size >= 12) cols[10].toIntOrNull()?.coerceAtLeast(0) ?: 0 else 0
            val tempC = if (cols.size >= 12) {
                cols[11].toIntOrNull()?.takeIf { it >= 0 }?.div(10.0)
            } else null
            map[setId] = SavedSetPowerRecord(
                setId = setId,
                sampleCount = sampleCount,
                elapsedSec = elapsedSec,
                avgCpuMidMw = mid,
                avgCpuLargeMw = large,
                avgCpuTotalMw = total,
                avgGpuMw = gpu,
                avgNspMw = nsp,
                recordedAtMs = ts,
                avgCpu0Mhz = cpu0Mhz,
                avgCpu1Mhz = cpu1Mhz,
                avgCpuTempC = tempC,
            )
        }
        return map
    }
}
