package io.voltset.sm8850.core

internal enum class RailCategory(val title: String) {
    MEMORY_BUS("内存与总线"),
    GPU("GPU 图形域"),
    MEDIA_AI("显示、媒体与 AI"),
    MODEM_LPI("基带与低功耗待机"),
}

internal data class CprCornerLevel(
    val index: Int,
    val cornerId: Int,
    val vlvl: Int,
    val stockHiMv: Int,
    val stockLoMv: Int,
    val key7HiMv: Int,
    val key7LoMv: Int,
    val sltMarginUv: Int,
) {
    val deltaHiMv: Int get() = key7HiMv - stockHiMv
    val deltaLoMv: Int get() = key7LoMv - stockLoMv

    fun hiMv(key7Active: Boolean): Int = if (key7Active) key7HiMv else stockHiMv
    fun loMv(key7Active: Boolean): Int = if (key7Active) key7LoMv else stockLoMv

    fun formatRangeMv(key7Active: Boolean, includeUnit: Boolean = true): String {
        val lo = loMv(key7Active)
        val hi = hiMv(key7Active)
        val suffix = if (includeUnit) " mV" else ""
        return if (lo == hi) "$hi$suffix" else "$lo–$hi$suffix"
    }

    fun formatDeltaHi(includeUnit: Boolean = true): String = when (deltaHiMv) {
        0 -> "—"
        else -> "${formatSignedInt(deltaHiMv)}${if (includeUnit) " mV" else ""}"
    }
}

internal data class CprRailTable(
    val id: Int,
    val rawName: String,
    val funcId: Int,
    val hasAgingSensor: Boolean,
    val stepUv: Int,
    val levels: List<CprCornerLevel>,
) {
    val isClosedLoop: Boolean get() = funcId == 2 || funcId == 4
    val affectedLevels: Int get() = levels.count { it.deltaHiMv != 0 }
    val hasVoltageIncrease: Boolean get() = levels.any { it.deltaHiMv > 0 }
    val minDeltaMv: Int get() = levels.filter { it.deltaHiMv != 0 }.minOfOrNull { it.deltaHiMv } ?: 0
    val maxDeltaMv: Int get() = levels.filter { it.deltaHiMv != 0 }.maxOfOrNull { it.deltaHiMv } ?: 0
    val minStockMv: Int get() = levels.minOfOrNull { it.stockHiMv } ?: 0
    val maxStockMv: Int get() = levels.maxOfOrNull { it.stockHiMv } ?: 0
    val minKey7Mv: Int get() = levels.minOfOrNull { it.key7HiMv } ?: 0
    val maxKey7Mv: Int get() = levels.maxOfOrNull { it.key7HiMv } ?: 0
    val hasStockFloorDifference: Boolean get() = levels.any { it.stockLoMv != it.stockHiMv }
    val hasFloorDifference: Boolean
        get() = levels.any { it.stockLoMv != it.stockHiMv || it.key7LoMv != it.key7HiMv }

    fun minRangeMv(key7Active: Boolean): Int = if (key7Active) minKey7Mv else minStockMv
    fun maxRangeMv(key7Active: Boolean): Int = if (key7Active) maxKey7Mv else maxStockMv

    /** Finds the matching CPR corner for an exact or KGSL-resolved GPU voltage level (`vlvl`). */
    fun resolveGfxCorner(requestedLevel: Long, corners: GpuVoltageCorners? = null): CprCornerLevel? {
        if (requestedLevel <= 0L || levels.isEmpty()) return null
        val effectiveVlvl = corners?.resolve(requestedLevel)?.level?.toLong() ?: requestedLevel
        return levels.firstOrNull { it.vlvl.toLong() == effectiveVlvl }
            ?: levels.firstOrNull { it.vlvl.toLong() >= effectiveVlvl }
    }

    fun formatDeltaSummary(includeUnit: Boolean = true): String {
        if (affectedLevels == 0) return "—"
        val lo = minDeltaMv
        val hi = maxDeltaMv
        val suffix = if (includeUnit) " mV" else ""
        return if (lo == hi) "${formatSignedInt(lo)} mV" else "${formatSignedInt(lo)} ~ ${formatSignedInt(hi)}$suffix"
    }
}

/**
 * Decomposes a GPU frequency point's GFX voltage delta relative to pure stock (`Key 7 = 0`)
 * into the DTB/KonaBess table shift and the additional CDT Key 7 rail reduction.
 */
internal data class GfxVoltageBreakdown(
    val pureStockHiMv: Int?,
    val sameKey7StockHiMv: Int?,
    val activeHiMv: Int?,
    val tableDeltaMv: Int?,
    val key7DeltaMv: Int,
    val totalDeltaMv: Int?,
) {
    val hasKey7Stacking: Boolean get() = key7DeltaMv != 0

    fun formatRowSuffix(rankDelta: Int): String = when {
        totalDeltaMv == null -> ""
        rankDelta == 0 && totalDeltaMv == 0 -> ""
        rankDelta == 0 -> " · Key7 ${formatSignedInt(totalDeltaMv)} mV"
        hasKey7Stacking && tableDeltaMv != null && tableDeltaMv != 0 ->
            " · 共 ${formatSignedInt(totalDeltaMv)} mV\n改表 ${formatSignedInt(tableDeltaMv)} mV + Key7 ${formatSignedInt(key7DeltaMv)} mV"
        hasKey7Stacking ->
            " · 共 ${formatSignedInt(totalDeltaMv)} mV"
        totalDeltaMv != 0 -> " (${formatSignedInt(totalDeltaMv)} mV)"
        else -> ""
    }

    fun formatCurveBadgeSuffix(rankDelta: Int?): String = when {
        totalDeltaMv == null -> ""
        rankDelta == 0 && totalDeltaMv == 0 -> ""
        rankDelta == 0 -> " · Key7 ${formatSignedInt(totalDeltaMv)} mV"
        hasKey7Stacking -> " · 共 ${formatSignedInt(totalDeltaMv)} mV"
        totalDeltaMv != 0 -> " (${formatSignedInt(totalDeltaMv)} mV)"
        else -> ""
    }

    fun formatRangeClause(): String? {
        if (!hasKey7Stacking) return null
        return if (totalDeltaMv != null && tableDeltaMv != null && tableDeltaMv != 0) {
            "改表 ${formatSignedInt(tableDeltaMv)} + Key7 ${formatSignedInt(key7DeltaMv)} = 总 ${formatSignedInt(totalDeltaMv)} mV"
        } else {
            val shown = totalDeltaMv ?: key7DeltaMv
            "Key7 ${formatSignedInt(shown)} mV"
        }
    }
}

internal fun decomposeGfxVoltage(
    stockCorner: CprCornerLevel?,
    activeCorner: CprCornerLevel?,
    key7Active: Boolean,
): GfxVoltageBreakdown? {
    if (activeCorner == null) return null
    val activeMv = activeCorner.hiMv(key7Active)
    val key7Delta = if (key7Active) activeCorner.deltaHiMv else 0
    val pureStockMv = stockCorner?.stockHiMv
    val sameKey7StockMv = stockCorner?.hiMv(key7Active)
    val tableDelta = if (stockCorner != null) activeCorner.stockHiMv - stockCorner.stockHiMv else null
    val totalDelta = if (pureStockMv != null) activeMv - pureStockMv else null
    return GfxVoltageBreakdown(
        pureStockHiMv = pureStockMv,
        sameKey7StockHiMv = sameKey7StockMv,
        activeHiMv = activeMv,
        tableDeltaMv = tableDelta,
        key7DeltaMv = key7Delta,
        totalDeltaMv = totalDelta,
    )
}

internal data class GfxAverageDeltaSummary(
    val matchedCount: Int,
    val avgTableDeltaMv: Double,
    val avgKey7DeltaMv: Double,
    val avgTotalDeltaMv: Double,
) {
    val hasKey7Contribution: Boolean get() = kotlin.math.abs(avgKey7DeltaMv) >= 0.05
}

internal fun summarizeGfxAverageDelta(
    rows: List<GpuRow>,
    stockLevels: Map<Long, Long>?,
    corners: GpuVoltageCorners?,
    gfxRail: CprRailTable?,
    key7Active: Boolean,
): GfxAverageDeltaSummary? {
    if (stockLevels.isNullOrEmpty() || gfxRail == null) return null
    val activeRows = rows.map { it.value }.filter { it.frequencyHz > 0L }
    if (activeRows.isEmpty()) return null
    var sumTable = 0L
    var sumKey7 = 0L
    var sumTotal = 0L
    var count = 0
    for (row in activeRows) {
        val stockReq = stockLevels[row.frequencyHz] ?: continue
        val stockCorner = gfxRail.resolveGfxCorner(stockReq, corners) ?: continue
        val activeCorner = gfxRail.resolveGfxCorner(row.voltageLevel, corners) ?: continue
        val bd = decomposeGfxVoltage(stockCorner, activeCorner, key7Active) ?: continue
        val table = bd.tableDeltaMv ?: continue
        val total = bd.totalDeltaMv ?: continue
        sumTable += table
        sumKey7 += bd.key7DeltaMv
        sumTotal += total
        count++
    }
    if (count == 0) return null
    return GfxAverageDeltaSummary(
        matchedCount = count,
        avgTableDeltaMv = sumTable.toDouble() / count,
        avgKey7DeltaMv = sumKey7.toDouble() / count,
        avgTotalDeltaMv = sumTotal.toDouble() / count,
    )
}

internal fun findNearestGpuFreqIndex(
    frequenciesHz: List<Long>,
    liveFreqHz: Long,
    maxDiffHz: Long = 5_000_000L,
): Int? {
    if (liveFreqHz <= 0L || frequenciesHz.isEmpty()) return null
    var bestIdx = -1
    var bestDiff = Long.MAX_VALUE
    frequenciesHz.forEachIndexed { idx, hz ->
        val d = kotlin.math.abs(hz - liveFreqHz)
        if (d < bestDiff) {
            bestDiff = d
            bestIdx = idx
        }
    }
    return bestIdx.takeIf { it >= 0 && bestDiff <= maxDiffHz }
}

internal fun formatSignedInt(v: Int): String = if (v > 0) "+$v" else "$v"

internal data class CprRailOverview(
    val slot: String,
    val socModel: String,
    val socRev: String,
    val engine: String,
    val cprRev: Int,
    val cprHash: String,
    val cprBinEntries: Int,
    val qfpromRegions: Int,
    val elapsedUs: Long,
    val key7Active: Boolean,
    val rails: List<CprRailTable>,
) {
    val elapsedMs: Double get() = elapsedUs / 1000.0
    val affectedRailCount: Int get() = rails.count { it.affectedLevels > 0 }
    val exactRailCount: Int get() = rails.count { !it.hasAgingSensor }

    val ebiRail: CprRailTable? get() = rails.firstOrNull { it.id == RAIL_ID_EBI }
    val gfxRail: CprRailTable? get() = rails.firstOrNull { it.id == RAIL_ID_GFX }
    val cxRail: CprRailTable? get() = rails.firstOrNull { it.id == RAIL_ID_CX }
    val mxRail: CprRailTable? get() = rails.firstOrNull { it.id == RAIL_ID_MX }

    companion object {
        const val RAIL_ID_MX = 0x100
        const val RAIL_ID_CX = 0x101
        const val RAIL_ID_MSS = 0x102
        const val RAIL_ID_GFX = 0x103
        const val RAIL_ID_EBI = 0x104
        const val RAIL_ID_MMCX = 0x106
        const val RAIL_ID_MXC = 0x107
        const val RAIL_ID_NSP1 = 0x108
        const val RAIL_ID_NSP2 = 0x109
        const val RAIL_ID_MXG = 0x10a
        const val RAIL_ID_LMX = 0x400
        const val RAIL_ID_LCX = 0x401
    }
}

internal data class RailDescriptor(
    val code: String,
    val category: RailCategory,
    val title: String,
    val shortMeaning: String,
    val meaning: String,
    val detailNote: String? = null,
    val highlightRisk: Boolean = false,
)

internal fun descriptorForRail(id: Int, rawName: String): RailDescriptor = when (id) {
    CprRailOverview.RAIL_ID_EBI -> RailDescriptor(
        code = "EBI",
        category = RailCategory.MEMORY_BUS,
        title = "内存接口",
        shortMeaning = "DDR 内存控制器与高速接口",
        meaning = "给 DDR 内存控制器 PHY 与高速内存接口供电，直接关系内存读写稳定性。",
        detailNote = "注：最低“休眠保持”档开机后由 AOP 覆写；DDR 实际工作在 LowSVS–Turbo 各档。",
        highlightRisk = true,
    )
    CprRailOverview.RAIL_ID_GFX -> RailDescriptor(
        code = "GFX",
        category = RailCategory.GPU,
        title = "GPU 图形核心",
        shortMeaning = "Adreno GPU 图形渲染核心",
        meaning = "给 Adreno GPU 渲染核心供电，直接决定游戏与图形渲染的功耗和发热。",
    )
    CprRailOverview.RAIL_ID_MXG -> RailDescriptor(
        code = rawName.ifBlank { "MXG" },
        category = RailCategory.GPU,
        title = "GPU 缓存存储",
        shortMeaning = "GPU 内部高速缓存与阵列",
        meaning = "给 GPU 内部高速缓存与 SRAM 存储阵列供电。",
    )
    CprRailOverview.RAIL_ID_CX -> RailDescriptor(
        code = "CX",
        category = RailCategory.MEMORY_BUS,
        title = "芯片数字核心",
        shortMeaning = "SoC 公共数字逻辑与总线",
        meaning = "给 SoC 公共数字逻辑、互连总线及外设控制器供电。",
    )
    CprRailOverview.RAIL_ID_MX -> RailDescriptor(
        code = "MX",
        category = RailCategory.MEMORY_BUS,
        title = "芯片内部存储",
        shortMeaning = "SoC 内部 SRAM 缓存阵列",
        meaning = "给 SoC 内部 SRAM 缓存与存储单元供电。",
    )
    CprRailOverview.RAIL_ID_MXC -> RailDescriptor(
        code = "MXC",
        category = RailCategory.MEMORY_BUS,
        title = "独立存储核心",
        shortMeaning = "独立高速缓存与存储核心",
        meaning = "给独立高速缓存与内存相关子系统逻辑供电。",
    )
    CprRailOverview.RAIL_ID_MMCX -> RailDescriptor(
        code = "MMCX",
        category = RailCategory.MEDIA_AI,
        title = "显示与多媒体",
        shortMeaning = "屏幕显示、相机 ISP 与编解码",
        meaning = "给屏幕显示合成（DPU）、相机 ISP 与视频编解码供电。",
    )
    CprRailOverview.RAIL_ID_NSP1 -> RailDescriptor(
        code = "NSP1",
        category = RailCategory.MEDIA_AI,
        title = "AI 引擎主域",
        shortMeaning = "Hexagon NPU 与 AI 算力主域",
        meaning = "给 Hexagon AI 处理器与相机夜景 / AI 算力供电。",
    )
    CprRailOverview.RAIL_ID_NSP2 -> RailDescriptor(
        code = "NSP2",
        category = RailCategory.MEDIA_AI,
        title = "AI 矩阵引擎",
        shortMeaning = "NPU 张量矩阵加速单元",
        meaning = "给 NPU 张量矩阵加速单元供电。",
    )
    CprRailOverview.RAIL_ID_MSS -> RailDescriptor(
        code = "MSS",
        category = RailCategory.MODEM_LPI,
        title = "蜂窝通信基带",
        shortMeaning = "5G / 4G 蜂窝通信基带",
        meaning = "给 5G / 4G 蜂窝基带处理器与数字射频逻辑供电。",
    )
    CprRailOverview.RAIL_ID_LCX -> RailDescriptor(
        code = "LCX",
        category = RailCategory.MODEM_LPI,
        title = "待机音频与传感",
        shortMeaning = "熄屏音频、计步与语音唤醒",
        meaning = "给熄屏待机时的音频 DSP、计步/抬手亮屏传感器与语音唤醒供电。",
    )
    CprRailOverview.RAIL_ID_LMX -> RailDescriptor(
        code = "LMX",
        category = RailCategory.MODEM_LPI,
        title = "待机音频/传感缓存",
        shortMeaning = "待机音频与传感专用缓存",
        meaning = "给熄屏待机时音频与传感器专用内部缓存（SRAM）供电的 LDO 电源轨。",
    )
    else -> RailDescriptor(
        code = rawName.ifBlank { "0x${id.toString(16)}" },
        category = RailCategory.MEMORY_BUS,
        title = "系统电源轨",
        shortMeaning = "从本机 XBL 固件表解析出的 SoC CPR 电源轨",
        meaning = "从本机 XBL 固件表与 QFPROM 熔丝解析出的 SoC CPR 电源轨。",
    )
}

internal fun cornerTag(cornerId: Int, vlvl: Int): String = when (vlvl) {
    16 -> "RET"
    48 -> "MinSVS"
    50 -> "MinSVS D2"
    51 -> "MinSVS D1.5"
    52 -> "MinSVS D1"
    54 -> "LowSVS D3"
    56 -> "LowSVS D2"
    60 -> "LowSVS D1"
    64 -> "LowSVS"
    72 -> "LowSVS L0"
    76 -> "LowSVS L0.5"
    80 -> "LowSVS L1"
    96 -> "LowSVS L2"
    128 -> "SVS"
    144 -> "SVS L0"
    192 -> "SVS L1"
    224 -> "SVS L2"
    256 -> "NOM"
    288 -> "NOM L0"
    320 -> "NOM L1"
    336 -> "NOM L2"
    384 -> "Turbo"
    400 -> "Turbo L0"
    416 -> "Turbo L1"
    432 -> "Turbo L2"
    448 -> "Turbo L3"
    452 -> "Turbo L4"
    456 -> "Turbo L5"
    464 -> "Turbo L6"
    480 -> "SuperTurbo"
    else -> "C$cornerId"
}

internal fun cornerMeaning(vlvl: Int): String = when (vlvl) {
    16 -> "休眠保持"
    48, 50, 51, 52 -> "极低负载"
    54, 56, 60, 64, 72, 76, 80, 96 -> "低频节能"
    128, 144 -> "中低负载"
    192, 224 -> "中等负载"
    256, 288, 320, 336 -> "标准负载"
    384, 400, 416, 432 -> "高频性能"
    448, 452, 456, 464, 480 -> "满载峰值"
    else -> "工作档"
}

internal object CprRailParser {
    fun parse(raw: String, key7ActiveHint: Boolean? = null): CprRailOverview {
        var slot = ""
        var socModel = ""
        var socRev = ""
        var engine = ""
        var cprRev = -1
        var cprHash = ""
        var cprBinEntries = 0
        var qfpromRegions = 0
        var elapsedUs = 0L
        var sawOk = false
        var parsedKey7Active: Boolean? = null

        data class MutableRail(
            val id: Int,
            val rawName: String,
            val funcId: Int,
            val hasAging: Boolean,
            val stepUv: Int,
            val expectedModes: Int,
            val levels: MutableList<CprCornerLevel> = mutableListOf(),
        )

        val railsById = LinkedHashMap<Int, MutableRail>()

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            when {
                trimmed.startsWith("SLOT=") -> slot = trimmed.removePrefix("SLOT=").trim()
                trimmed.startsWith("SLOT ") -> slot = trimmed.removePrefix("SLOT ").trim()
                trimmed.startsWith("SOC_MODEL=") -> socModel = trimmed.removePrefix("SOC_MODEL=").trim()
                trimmed.startsWith("SOC_MODEL ") -> socModel = trimmed.removePrefix("SOC_MODEL ").trim()
                trimmed.startsWith("SOC_REV=") -> socRev = trimmed.removePrefix("SOC_REV=").trim()
                trimmed.startsWith("SOC_REV ") -> socRev = trimmed.removePrefix("SOC_REV ").trim()
                trimmed.startsWith("CDT_KEY7=") -> {
                    val v = trimmed.removePrefix("CDT_KEY7=").trim()
                    parsedKey7Active = when {
                        v == "off" || v == "0" -> false
                        v.toIntOrNull()?.let { it != 0 } == true -> true
                        else -> null
                    }
                }
                trimmed.startsWith("CPR_OK ") -> {
                    val kv = parseKeyValues(trimmed.removePrefix("CPR_OK "))
                    engine = kv["engine"].orEmpty()
                    cprRev = kv["cpr_rev"]?.toIntOrNull() ?: error("Invalid cpr_rev")
                    cprHash = kv["hash"].orEmpty()
                    cprBinEntries = kv["cpr_bin_entries"]?.toIntOrNull() ?: 0
                    qfpromRegions = kv["qfprom_regions"]?.toIntOrNull() ?: 0
                    elapsedUs = kv["elapsed_us"]?.toLongOrNull() ?: 0L
                    sawOk = true
                }
                trimmed.startsWith("RAIL ") -> {
                    val kv = parseKeyValues(trimmed.removePrefix("RAIL "))
                    val id = parseHexOrInt(kv["id"]) ?: error("Invalid rail id")
                    val name = kv["name"] ?: error("Missing rail name")
                    val func = kv["func"]?.toIntOrNull() ?: 0
                    val aging = (kv["aging"]?.toIntOrNull() ?: 0) != 0
                    val step = kv["step_uv"]?.toIntOrNull() ?: 4000
                    val modes = kv["modes"]?.toIntOrNull() ?: 0
                    railsById[id] = MutableRail(id, name, func, aging, step, modes)
                }
                trimmed.startsWith("MODE ") -> {
                    val kv = parseKeyValues(trimmed.removePrefix("MODE "))
                    val id = parseHexOrInt(kv["id"]) ?: error("Invalid mode rail id")
                    val rail = railsById[id] ?: error("Mode before rail 0x${id.toString(16)}")
                    val corner = kv["corner"]?.toIntOrNull() ?: error("Missing corner")
                    val vlvl = kv["vlvl"]?.toIntOrNull() ?: error("Missing vlvl")
                    rail.levels += CprCornerLevel(
                        index = kv["idx"]?.toIntOrNull() ?: rail.levels.size,
                        cornerId = corner,
                        vlvl = vlvl,
                        stockHiMv = kv["stock_hi"]?.toIntOrNull() ?: error("Missing stock_hi"),
                        stockLoMv = kv["stock_lo"]?.toIntOrNull() ?: error("Missing stock_lo"),
                        key7HiMv = kv["key7_hi"]?.toIntOrNull() ?: error("Missing key7_hi"),
                        key7LoMv = kv["key7_lo"]?.toIntOrNull() ?: error("Missing key7_lo"),
                        sltMarginUv = kv["slt_uv"]?.toIntOrNull() ?: 0,
                    )
                }
                trimmed.startsWith("CPR_END ") -> {
                    val kv = parseKeyValues(trimmed.removePrefix("CPR_END "))
                    kv["elapsed_us"]?.toLongOrNull()?.let { elapsedUs = it }
                }
            }
        }

        check(sawOk && railsById.isNotEmpty()) { "未解析到有效的系统电源轨电压表" }
        val rails = railsById.values.map { rail ->
            check(rail.levels.size == rail.expectedModes && rail.levels.isNotEmpty()) {
                "电源轨 ${rail.rawName} 档位数量不完整"
            }
            CprRailTable(
                id = rail.id,
                rawName = rail.rawName,
                funcId = rail.funcId,
                hasAgingSensor = rail.hasAging,
                stepUv = rail.stepUv,
                levels = rail.levels.sortedBy { it.index },
            )
        }
        return CprRailOverview(
            slot = slot.takeUnless { it == "none" }.orEmpty(),
            socModel = socModel,
            socRev = socRev,
            engine = engine,
            cprRev = cprRev,
            cprHash = cprHash,
            cprBinEntries = cprBinEntries,
            qfpromRegions = qfpromRegions,
            elapsedUs = elapsedUs,
            key7Active = key7ActiveHint ?: parsedKey7Active ?: false,
            rails = rails,
        )
    }

    private fun parseKeyValues(s: String): Map<String, String> = buildMap {
        for (token in s.split(' ')) {
            val eq = token.indexOf('=')
            if (eq > 0) put(token.substring(0, eq), token.substring(eq + 1))
        }
    }

    private fun parseHexOrInt(s: String?): Int? {
        if (s == null) return null
        return if (s.startsWith("0x") || s.startsWith("0X")) {
            s.substring(2).toIntOrNull(16)
        } else {
            s.toIntOrNull()
        }
    }
}
