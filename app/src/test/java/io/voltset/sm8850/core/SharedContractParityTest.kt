package io.voltset.sm8850.core

import io.voltset.sm8850.VoltSetUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Verifies exact parity between the Kotlin `io.voltset.sm8850.core` parsers/analyzers
 * and `ksu-module/webroot/core.js` against the shared `shared-fixtures/status-golden.txt`
 * and `shared-fixtures/expected-contract.json`.
 */
class SharedContractParityTest {

    @Test
    fun setSwitchCountsOnlyComparableFrequenciesInTheSameCluster() {
        val snapshot = parseGoldenSnapshotPureJvm(File(resolveFixturesDir(), "status-golden.txt").readText())
        val runningSet = snapshot.setEstimates.getValue(snapshot.bootCpussIndex!!)
        val running = runningSet.clus0!!
        val (a, b, c, d) = running.bins
        val target = running.copy(bins = listOf(
            d.copy(baselineMv = d.baselineMv + 4),
            c.copy(estimatedMv = c.estimatedMv + 8),
            b, a.copy(estimatedMv = a.estimatedMv - 4),
            a.copy(freqKhz = a.freqKhz + 1),
        ))
        assertEquals(ClusterVoltageStats(0, 3, 1, 1, 1, -4, 8), target.compareWith(running))
        assertNull(target.compareWith(runningSet.clus1))
        assertNull(target.compareWith(null))
        assertNull(target.compareWith(running.copy(bins = emptyList())))
    }

    @Test
    fun kotlinCoreMatchesSharedGoldenContract() {
        val fixturesDir = resolveFixturesDir()
        val rawStatus = File(fixturesDir, "status-golden.txt").readText()
        @Suppress("UNCHECKED_CAST")
        val contract = SimpleJson.parse(File(fixturesDir, "expected-contract.json").readText()) as Map<String, Any?>

        val snapshot = parseGoldenSnapshotPureJvm(rawStatus)

        assertEquals(contract["pdpCdbSha256"], snapshot.pdpCdbSha256)
        assertEquals(contract["bootId"], snapshot.bootId)
        assertEquals(contract["socModel"], snapshot.socModel)
        assertEquals(contract["deviceModel"], snapshot.deviceModel)
        assertEquals((contract["overrideSetId"] as Number?)?.toInt(), snapshot.pdpCdb?.overrideSetId)
        assertEquals((contract["activeSetId"] as Number?)?.toInt(), snapshot.bootCpussIndex)
        assertEquals(contract["cdtState"], snapshot.cdtStatus.state.name)
        assertEquals((contract["cdtVersion"] as Number?)?.toInt(), snapshot.cdtStatus.version)
        assertEquals(contract["cdtKey7Enabled"], snapshot.cdtStatus.key7Enabled)
        assertEquals(contract["compatibilityLevel"], snapshot.compatibility.level.name)
        assertEquals((contract["passedCount"] as Number).toInt(), snapshot.compatibility.passedCount)
        assertEquals((contract["totalCount"] as Number).toInt(), snapshot.compatibility.totalCount)
        assertEquals((contract["totalDcvsTablesFound"] as Number).toInt(), snapshot.pdpHardwareLimits?.totalDcvsTablesFound)
        assertEquals((contract["clus0FreqCount"] as Number).toInt(), snapshot.pdpHardwareLimits?.clus0?.limitsByFreqKhz?.size)
        assertEquals((contract["clus1FreqCount"] as Number).toInt(), snapshot.pdpHardwareLimits?.clus1?.limitsByFreqKhz?.size)
        assertEquals((contract["scmiPointsCount"] as Number).toInt(), snapshot.scmiPoints.size)
        assertEquals((contract["baselinePointsCount"] as Number).toInt(), snapshot.baselinePoints?.size)
        assertEquals((contract["qualityScore"] as Number?)?.toInt(), snapshot.qualityReport?.score)
        assertEquals(contract["bootReason"], snapshot.systemProbe.bootReason)
        assertEquals(contract["pstoreCrash"], snapshot.systemProbe.pstoreCrash)
        assertEquals(contract["isAbnormalBoot"], snapshot.systemProbe.isAbnormalBoot)
        assertEquals(contract["hasPstoreCrash"], snapshot.systemProbe.hasPstoreCrash)
        assertEquals((contract["qptRailsCount"] as Number).toInt(), snapshot.systemProbe.qptRails.size)

        @Suppress("UNCHECKED_CAST")
        val expectedSets = contract["sets"] as List<Map<String, Any?>>
        val actualSets = snapshot.pdpCdb!!.sets
        assertEquals(expectedSets.size, actualSets.size)
        for (expected in expectedSets) {
            val setId = (expected["setId"] as Number).toInt()
            val profile = actualSets.first { it.setId == setId }
            val estimate = snapshot.setEstimates[setId]
            assertNotNull("Missing estimate for Set $setId", estimate)
            assertEquals(expected["tag"], profile.tag.name)
            assertEquals(expected["isActive"], setId == snapshot.bootCpussIndex)
            assertEquals((expected["clus0MinDeltaMv"] as Number?)?.toInt(), estimate!!.clus0?.minDeltaMv)
            assertEquals((expected["clus0MaxDeltaMv"] as Number?)?.toInt(), estimate.clus0?.maxDeltaMv)
            assertEquals((expected["clus1MinDeltaMv"] as Number?)?.toInt(), estimate.clus1?.minDeltaMv)
            assertEquals((expected["clus1MaxDeltaMv"] as Number?)?.toInt(), estimate.clus1?.maxDeltaMv)
        }

        val report = CompatibilityChecker.formatTextReport(snapshot, "0.6.0")
        assertTrue(report.contains("[pdp 硬件限位与本机预计范围]"))
        assertTrue(report.contains("启动原因 (boot_reason): reboot,userrequested"))
        assertTrue(report.contains("内核崩溃记录 (pstore): none"))
    }

    @Test
    fun stockReadbackDoesNotHideRestoreWhenScmiStillMatchesUndervolt() {
        val original = parseGoldenSnapshotPureJvm(File(resolveFixturesDir(), "status-golden.txt").readText())
        val boot = BootSetStatus(1, null, null, null, scmiInferredIndex = 6)
        val stockReadback = original.copy(sdamCpussIndex = 1, sdamGlobalIndex = 1, bootSet = boot)
        assertEquals(1, stockReadback.bootCpussIndex) // First SDAM observation, not verification.
        assertTrue(stockReadback.needsStockRestage)
        assertTrue(stockReadback.canSelectSet(1))
        assertFalse(stockReadback.canSaveStockBaseline)
        assertNull(stockReadback.pendingSetIndex) // Before the explicit restore action.
        assertFalse(stockReadback.copy(adjSetNodePresent = false).canSelectSet(1))
        assertFalse(stockReadback.copy(bootSet = boot.copy(firmwareIndex = 1)).canSelectSet(1))
        assertFalse(stockReadback.copy(bootSet = boot.copy(scmiInferredIndex = null)).canSelectSet(1))
        assertFalse(stockReadback.copy(bootSet = boot.copy(scmiInferredIndex = 1)).canSelectSet(1))

        val staged = stockReadback.copy(bootSet = boot.copy(stagedThisBootIndex = 1))
        assertEquals(1, staged.pendingSetIndex)
        assertFalse(staged.canSelectSet(1))
        assertFalse(staged.canSaveStockBaseline)

        val afterReboot = stockReadback.copy(bootSet = BootSetStatus(1, 1, null, null, scmiInferredIndex = 1))
        assertNull(afterReboot.pendingSetIndex)
        assertFalse(afterReboot.needsStockRestage)
    }

    @Test
    fun ambiguousScmiNeverSavesStockBaselineEvenWithStockSdamReadback() {
        val original = parseGoldenSnapshotPureJvm(File(resolveFixturesDir(), "status-golden.txt").readText())
        for (first in listOf(0, 1)) {
            val clean = original.copy(
                sdamCpussIndex = first,
                bootSet = BootSetStatus(first, 1, null, null, scmiInferredIndex = 1),
                cdtStatus = original.cdtStatus.copy(state = CdtState.STOCK, key7Value = 0),
            )
            assertTrue("Valid stock control, first SDAM=$first", clean.canSaveStockBaseline)
            val ambiguous = clean.copy(bootSet = clean.bootSet.copy(
                scmiInferredIndex = null,
                scmiAmbiguousAcrossDriftModels = true,
            ))
            assertEquals(1, ambiguous.bootCpussIndex)
            assertFalse(ambiguous.canSaveStockBaseline)
            assertNull(ambiguous.pendingSetIndex)
            assertFalse(ambiguous.needsStockRestage)
        }
    }

    @Test
    fun actualPowerSaveGateRequiresConfirmedRunningSetAndCurrentState() {
        val original = parseGoldenSnapshotPureJvm(File(resolveFixturesDir(), "status-golden.txt").readText())
        val session = QptPowerParser.summarizeSession(List(3) { QptInstantPower(180.0, 120.0, null, null, 1_000) })!!
        fun state(boot: BootSetStatus) =
            VoltSetUiState(snapshot = original.copy(bootSet = boot), qptSession = session)

        for (boot in listOf(
            BootSetStatus(1, 1, null, null),
            BootSetStatus(1, 1, null, null, 6),
            BootSetStatus(6, 6, null, null, 1),
            BootSetStatus(1, 1, null, null, scmiAmbiguousAcrossDriftModels = true),
            BootSetStatus(6, 6, null, null, 6, scmiUsedHint = true),
            BootSetStatus(1, null, null, 4, 1),
            BootSetStatus(null, null, 6, null),
        )) {
            assertNull(state(boot).powerRecordSetIndex)
            assertNull(state(boot).currentPowerRecord(456))
        }
        val confirmed = state(BootSetStatus(6, 6, 1, null, 6))
        assertEquals(6, confirmed.currentPowerRecord(456)?.setId) // Pending Set 1 is not active.
        assertEquals(300, confirmed.currentPowerRecord(456)?.avgCpuTotalMw)
        assertEquals(1, state(BootSetStatus(0, 1, null, null, 1)).currentPowerRecord(456)?.setId)
        val key7 = original.copy(bootSet = confirmed.snapshot!!.bootSet, cdtStatus = original.cdtStatus.copy(key7Value = 1))
        assertNull(confirmed.copy(snapshot = key7).currentPowerRecord(456))
        assertEquals(6, key7.bootCpussIndex)
        assertNull(confirmed.copy(loading = true).currentPowerRecord(456))
        assertNull(confirmed.copy(error = "stale").currentPowerRecord(456))
        assertNull(confirmed.copy(qptSession = session.copy(sampleCount = 2)).currentPowerRecord(456))
    }

    @Test
    fun kotlinCprRailsMatchesSharedGoldenContract() {
        val fixturesDir = resolveFixturesDir()
        val rawCpr = File(fixturesDir, "cpr-rails-golden.txt").readText()
        @Suppress("UNCHECKED_CAST")
        val expected = SimpleJson.parse(File(fixturesDir, "cpr-rails-expected.json").readText()) as Map<String, Any?>

        val parsed = CprRailParser.parse(rawCpr)
        assertEquals(expected["slot"], parsed.slot)
        assertEquals(expected["socModel"], parsed.socModel)
        assertEquals(expected["socRev"], parsed.socRev)
        assertEquals(expected["engine"], parsed.engine)
        assertEquals((expected["cprRev"] as Number).toInt(), parsed.cprRev)
        assertEquals(expected["cprHash"], parsed.cprHash)
        assertEquals((expected["cprBinEntries"] as Number).toInt(), parsed.cprBinEntries)
        assertEquals((expected["qfpromRegions"] as Number).toInt(), parsed.qfpromRegions)
        assertEquals((expected["elapsedUs"] as Number).toLong(), parsed.elapsedUs)
        assertEquals(expected["key7Active"], parsed.key7Active)
        assertEquals((expected["affectedRailCount"] as Number).toInt(), parsed.affectedRailCount)
        assertFalse(CprRailParser.parse(rawCpr, false).key7Active)

        @Suppress("UNCHECKED_CAST")
        val expectedRails = expected["rails"] as List<Map<String, Any?>>
        assertEquals(expectedRails.size, parsed.rails.size)
        expectedRails.forEachIndexed { idx, expRail ->
            val actual = parsed.rails[idx]
            assertEquals((expRail["id"] as Number).toInt(), actual.id)
            assertEquals(expRail["rawName"], actual.rawName)
            assertEquals(expRail["code"], descriptorForRail(actual.id, actual.rawName).code)
            assertEquals((expRail["funcId"] as Number).toInt(), actual.funcId)
            assertEquals(expRail["isClosedLoop"], actual.isClosedLoop)
            assertEquals(expRail["hasAgingSensor"], actual.hasAgingSensor)
            assertEquals((expRail["stepUv"] as Number).toInt(), actual.stepUv)
            assertEquals((expRail["affectedLevels"] as Number).toInt(), actual.affectedLevels)
            assertEquals((expRail["minDeltaMv"] as Number).toInt(), actual.minDeltaMv)
            assertEquals((expRail["maxDeltaMv"] as Number).toInt(), actual.maxDeltaMv)
            assertEquals((expRail["minStockMv"] as Number).toInt(), actual.minStockMv)
            assertEquals((expRail["maxStockMv"] as Number).toInt(), actual.maxStockMv)
            assertEquals((expRail["minKey7Mv"] as Number).toInt(), actual.minKey7Mv)
            assertEquals((expRail["maxKey7Mv"] as Number).toInt(), actual.maxKey7Mv)

            @Suppress("UNCHECKED_CAST")
            val expLevels = expRail["levels"] as List<Map<String, Any?>>
            assertEquals(expLevels.size, actual.levels.size)
            expLevels.forEachIndexed { lIdx, expLevel ->
                val lvl = actual.levels[lIdx]
                assertEquals((expLevel["index"] as Number).toInt(), lvl.index)
                assertEquals((expLevel["cornerId"] as Number).toInt(), lvl.cornerId)
                assertEquals((expLevel["vlvl"] as Number).toInt(), lvl.vlvl)
                assertEquals((expLevel["stockHiMv"] as Number).toInt(), lvl.stockHiMv)
                assertEquals((expLevel["stockLoMv"] as Number).toInt(), lvl.stockLoMv)
                assertEquals((expLevel["key7HiMv"] as Number).toInt(), lvl.key7HiMv)
                assertEquals((expLevel["key7LoMv"] as Number).toInt(), lvl.key7LoMv)
                assertEquals((expLevel["sltMarginUv"] as Number).toInt(), lvl.sltMarginUv)
                assertEquals((expLevel["deltaHiMv"] as Number).toInt(), lvl.deltaHiMv)
            }
        }
    }

    private fun resolveFixturesDir(): File {
        val candidates = listOf(
            File("shared-fixtures"),
            File("../shared-fixtures"),
            File("../../shared-fixtures"),
        )
        return candidates.firstOrNull { File(it, "status-golden.txt").isFile }
            ?: error("Unable to locate shared-fixtures/status-golden.txt from ${File(".").absolutePath}")
    }

    private fun parseGoldenSnapshotPureJvm(output: String): DeviceSnapshot {
        val values = mutableMapOf<String, String>()
        val blocks = mutableMapOf<String, MutableList<String>>()
        var currentBlock: String? = null
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (currentBlock != null) {
                if (line == "${currentBlock}_END") {
                    currentBlock = null
                } else {
                    blocks.getValue(currentBlock) += line
                }
                continue
            }
            if (line.endsWith("_BEGIN")) {
                val blockName = line.removeSuffix("_BEGIN")
                currentBlock = blockName
                blocks[blockName] = mutableListOf()
                continue
            }
            val eq = line.indexOf('=')
            if (eq > 0) {
                values[line.substring(0, eq)] = line.substring(eq + 1)
            }
        }

        fun decodeBlock(gzKey: String, b64Key: String): ByteArray? {
            val gzText = blocks[gzKey]?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() }
            if (gzText != null) {
                val compressed = Base64.getDecoder().decode(gzText)
                return GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
            }
            val b64Text = blocks[b64Key]?.joinToString("")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return Base64.getDecoder().decode(b64Text)
        }

        val socModel = values["SOC_MODEL"].orEmpty()
        val isSm8850 = socModel.equals("SM8850", ignoreCase = true)
        val pdpCdbBytes = decodeBlock("PDP_CDB_GZB64", "PDP_CDB_B64")!!
        val computedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(pdpCdbBytes)
            .joinToString("") { "%02x".format(it) }
        val reportedSha = AutoRestoreParser.parsePdpCdbFingerprint(values["PDP_CDB_SHA256"]) ?: computedSha256
        val pdpCdb = PdpCdbParser.parse(pdpCdbBytes)
        val cdtBytes = decodeBlock("CDT_GZB64", "CDT_B64")
        val cdtStatus = CdtInspector.inspect(cdtBytes)

        val firstSdam = values["FIRST_SDAM_IDX"]?.toIntOrNull()?.takeIf { it in 0..7 }
        val prevTarget = values["PREVIOUS_TARGET_IDX"]?.toIntOrNull()?.takeIf { it in 1..7 }
        val stagedThis = values["STAGED_THIS_BOOT_IDX"]?.toIntOrNull()?.takeIf { it in 1..7 }
        val firmwareOverride = pdpCdb.overrideSetId?.takeIf { it in 1..7 }

        val initialScmi = ScmiPlanParser.parseCsv(blocks["SCMI"]?.joinToString("\n").orEmpty(), isSm8850)
        val recheckScmi = blocks["SCMI_RECHECK"]?.joinToString("\n")?.let { ScmiPlanParser.parseCsv(it, isSm8850) }
        val qualityReport = recheckScmi?.let { ScmiQualityReport.evaluate(initialScmi, it) }
        val scmiPoints = qualityReport?.points ?: initialScmi

        val baselineCsv = blocks["BASELINE"]?.joinToString("\n").orEmpty()
        val baselinePoints = ScmiPlanParser.parseCsv(
            csv = baselineCsv,
            isSm8850 = isSm8850,
            coefficients = qualityReport?.coefficients.orEmpty(),
        ).takeIf { it.isNotEmpty() }

        val pdpFwBytes = decodeBlock("PDP_FW_GZB64", "PDP_FW_B64")!!
        val limits = PdpFirmwareParser.matchDeviceLimits(
            tables = PdpFirmwareParser.parse(pdpFwBytes),
            baselinePoints = baselinePoints,
            livePoints = scmiPoints,
        )

        val adjDir = values["ADJ_DIR"]
        val regmapNode = values["REGMAP_NODE"]
        val systemProbe = SystemProbeParser.parse(
            probeBlock = blocks["PROBE"]?.joinToString("\n").orEmpty(),
            adjDirPath = adjDir,
            regmapNode = regmapNode,
        )
        val adjBackend = when (values["ADJ_BACKEND"]) {
            "debugfs" -> AdjBackend.DEBUGFS
            "nvmem" -> AdjBackend.NVMEM
            else -> AdjBackend.NONE
        }
        val scmiSource = when (values["SCMI_SOURCE"]) {
            "energy_model" -> ScmiDataSource.ENERGY_MODEL
            "module" -> ScmiDataSource.KERNEL_MODULE
            else -> ScmiDataSource.NONE
        }
        val compatibility = CompatibilityChecker.evaluate(
            CompatibilityInput(
                socModel = socModel,
                isSm8850 = isSm8850,
                pageSizeBytes = values["PAGE_SIZE"]?.toIntOrNull(),
                debugfsPath = values["DEBUGFS"],
                debugfsPrivateNs = values["DEBUGFS_PRIVATE_NS"] == "1",
                adjBackend = adjBackend,
                adjAvailable = values["ADJ_AVAILABLE"] == "1",
                adjSetNodePresent = values["ADJ_SET_NODE"] == "1",
                adjError = values["ADJ_ERROR"],
                sdamCpussIndex = values["SDAM_CPUSS_IDX"]?.toIntOrNull(),
                sdamGlobalIndex = values["SDAM_GLOBAL_IDX"]?.toIntOrNull(),
                reg7151Hex = values["REG_7151"],
                pdpCdbPath = values["PDP_CDB_PATH"],
                pdpCdb = pdpCdb,
                pdpCdbError = null,
                pdpFwPath = values["PDP_FW_PATH"],
                pdpHardwareLimits = limits,
                pdpFwError = null,
                cdtStatus = cdtStatus,
                scmiModuleAsset = values["SCMI_MODULE_ASSET"],
                scmiSource = scmiSource,
                scmiError = null,
                scmiPoints = scmiPoints,
                adjDirPath = adjDir,
                regmapNode = regmapNode,
            ),
        )
        val setEstimates = VoltageSetEstimator.estimateAll(pdpCdb.sets, baselinePoints, limits)
        val scmiHints = listOfNotNull(
            prevTarget,
            firstSdam?.let { if (it == 0) 1 else it.takeIf { idx -> idx in 1..7 } },
        ).distinct()
        val scmiInference = VoltageSetEstimator.inferRunningSetDetailed(
            sets = pdpCdb.sets,
            scmiPoints = scmiPoints,
            baselinePoints = baselinePoints,
            setEstimates = setEstimates,
            cdtStatus = cdtStatus,
            preferredHintSetIds = scmiHints,
        )
        val bootSet = BootSetStatus(
            firstSdamIndex = firstSdam,
            previousTargetIndex = prevTarget,
            stagedThisBootIndex = stagedThis,
            firmwareIndex = firmwareOverride,
            scmiInferredIndex = scmiInference.setId,
            scmiInferenceSummary = scmiInference.summary,
            scmiAmbiguousAcrossDriftModels = scmiInference.ambiguousAcrossDriftModels,
            scmiUsedHint = scmiInference.usedHint,
        )
        val activeSet = bootSet.runningIndex?.let { id -> pdpCdb.sets.firstOrNull { it.setId == id } }
        val diffRows = ScmiPlanParser.diff(scmiPoints, baselinePoints, activeSet)

        assertNull(values["ADJ_ERROR"])
        assertFalse(systemProbe.isAbnormalBoot)

        return DeviceSnapshot(
            bootId = values.getValue("BOOT_ID"),
            socModel = socModel,
            deviceModel = values.getValue("DEVICE_MODEL"),
            deviceName = values.getValue("DEVICE_NAME"),
            slotSuffix = values.getValue("SLOT"),
            kernelRelease = values.getValue("KERNEL"),
            pageSizeBytes = values["PAGE_SIZE"]?.toIntOrNull(),
            isSm8850 = isSm8850,
            debugfsPath = values["DEBUGFS"],
            debugfsPrivateNs = values["DEBUGFS_PRIVATE_NS"] == "1",
            adjBackend = adjBackend,
            adjAvailable = values["ADJ_AVAILABLE"] == "1",
            adjSetNodePresent = values["ADJ_SET_NODE"] == "1",
            adjError = values["ADJ_ERROR"],
            bootSet = bootSet,
            sdamCpussIndex = values["SDAM_CPUSS_IDX"]?.toIntOrNull(),
            sdamGlobalIndex = values["SDAM_GLOBAL_IDX"]?.toIntOrNull(),
            reg7151Hex = values["REG_7151"],
            pdpCdbPath = values["PDP_CDB_PATH"],
            pdpCdbSha256 = reportedSha,
            pdpCdb = pdpCdb,
            pdpCdbError = null,
            pdpFwPath = values["PDP_FW_PATH"],
            pdpHardwareLimits = limits,
            pdpFwError = null,
            cdtPath = values["CDT_PATH"],
            cdtStatus = cdtStatus,
            scmiModuleAsset = values["SCMI_MODULE_ASSET"],
            scmiSource = scmiSource,
            scmiError = null,
            scmiPoints = scmiPoints,
            qualityReport = qualityReport,
            baselineSource = BaselineSource.VOLTSET,
            baselinePoints = baselinePoints,
            voltageDiffRows = diffRows,
            setEstimates = setEstimates,
            systemProbe = systemProbe,
            compatibility = compatibility,
        )
    }

    /** Minimal pure-JVM JSON parser to avoid Android framework `org.json` stubs. */
    private class SimpleJson private constructor(private val src: String) {
        private var pos = 0

        companion object {
            fun parse(src: String): Any? = SimpleJson(src).readValue()
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun readValue(): Any? {
            skipWs()
            return when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> {
                    pos += 4
                    null
                }
                else -> readNumber()
            }
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = readString()
                skipWs()
                pos++ // ':'
                val value = readValue()
                map[key] = value
                skipWs()
                if (src[pos] == ',') {
                    pos++
                } else {
                    pos++ // '}'
                    break
                }
            }
            return map
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWs()
            if (src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += readValue()
                skipWs()
                if (src[pos] == ',') {
                    pos++
                } else {
                    pos++ // ']'
                    break
                }
            }
            return list
        }

        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') break
                if (c == '\\') {
                    val esc = src[pos++]
                    sb.append(
                        when (esc) {
                            '"', '\\', '/' -> esc
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            else -> esc
                        },
                    )
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun readBoolean(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4
                true
            } else {
                pos += 5
                false
            }
        }

        private fun readNumber(): Long {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            return src.substring(start, pos).toLong()
        }
    }
}
