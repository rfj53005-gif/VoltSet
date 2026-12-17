package io.voltset.sm8850

import android.content.Context
import android.net.Uri
import io.voltset.sm8850.core.AutoRestoreSnapshot
import io.voltset.sm8850.core.CompatibilityChecker
import io.voltset.sm8850.core.CprRailOverview
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.ScmiPoint
import io.voltset.sm8850.core.descriptorForRail
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal object DiagnosticExporter {
    suspend fun exportZip(
        context: Context,
        snapshot: DeviceSnapshot,
        autoRestore: AutoRestoreSnapshot?,
        cprRails: CprRailOverview?,
        appVersion: String,
        uri: Uri,
    ) = withContext(Dispatchers.IO) {
        val output = context.contentResolver.openOutputStream(uri, "w") ?: error("无法创建诊断压缩包")
        output.use { stream ->
            ZipOutputStream(stream).use { zip ->
                writeTextEntry(zip, "report.txt", CompatibilityChecker.formatTextReport(snapshot, appVersion))
                if (snapshot.scmiPoints.isNotEmpty()) {
                    writeTextEntry(zip, "scmi-live.csv", formatScmiCsv(snapshot.scmiPoints))
                }
                snapshot.baselinePoints?.takeIf { it.isNotEmpty() }?.let { baseline ->
                    writeTextEntry(zip, "scmi-baseline.csv", formatScmiCsv(baseline))
                }
                writeTextEntry(zip, "pdp-cdb-summary.json", formatPdpCdbJson(snapshot))
                writeTextEntry(zip, "pdp-limits-summary.json", formatPdpLimitsJson(snapshot))
                if (cprRails != null) {
                    writeTextEntry(zip, "cpr-rails-summary.json", formatCprRailsJson(cprRails))
                }
                writeTextEntry(zip, "system-probe.txt", formatProbeText(snapshot, autoRestore))
            }
        }
    }

    private fun writeTextEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun formatScmiCsv(points: List<ScmiPoint>): String = buildString {
        appendLine("domain,level_index,freq_khz,power_uw,voltage_mv,exact_formula_match")
        for (p in points) {
            appendLine("${p.domain},${p.levelIndex},${p.freqKhz},${p.powerUw},${p.voltageMv},${p.exactFormulaMatch}")
        }
    }

    private fun formatPdpCdbJson(snapshot: DeviceSnapshot): String {
        val root = JSONObject()
            .put("path", snapshot.pdpCdbPath ?: JSONObject.NULL)
            .put("sha256", snapshot.pdpCdbSha256 ?: JSONObject.NULL)
            .put("error", snapshot.pdpCdbError ?: JSONObject.NULL)
            .put("overrideSetId", snapshot.pdpCdb?.overrideSetId ?: JSONObject.NULL)
        val setsArr = JSONArray()
        for (set in snapshot.pdpCdb?.sets.orEmpty()) {
            setsArr.put(
                JSONObject()
                    .put("setId", set.setId)
                    .put("tag", set.tag.name)
                    .put("clus0AllCxMv", set.clus0.allCxMv)
                    .put("clus0AllMxMv", set.clus0.allMxMv)
                    .put("clus0RangeCxMv", "${set.clus0.minCxMv}..${set.clus0.maxCxMv}")
                    .put("clus1AllCxMv", set.clus1.allCxMv)
                    .put("clus1AllMxMv", set.clus1.allMxMv)
                    .put("clus1RangeCxMv", "${set.clus1.minCxMv}..${set.clus1.maxCxMv}"),
            )
        }
        root.put("sets", setsArr)
        return root.toString(2)
    }

    private fun formatPdpLimitsJson(snapshot: DeviceSnapshot): String {
        val limits = snapshot.pdpHardwareLimits
        val root = JSONObject()
            .put("path", snapshot.pdpFwPath ?: JSONObject.NULL)
            .put("error", snapshot.pdpFwError ?: JSONObject.NULL)
            .put("totalDcvsTablesFound", limits?.totalDcvsTablesFound ?: 0)
        fun clusterArray(domain: Int): JSONArray {
            val arr = JSONArray()
            val cluster = limits?.forDomain(domain) ?: return arr
            for (lim in cluster.limitsByFreqKhz.values.sortedBy { it.freqKhz }) {
                arr.put(
                    JSONObject()
                        .put("freqKhz", lim.freqKhz)
                        .put("cxFloorMv", lim.cxFloorMv)
                        .put("cxCeilMv", lim.cxCeilMv)
                        .put("olvAcdMarginMv", lim.olvAcdMarginMv)
                        .put("mxFloorMv", lim.mxFloorMv)
                        .put("mxCeilMv", lim.mxCeilMv),
                )
            }
            return arr
        }
        root.put("clus0", clusterArray(0))
        root.put("clus1", clusterArray(1))
        return root.toString(2)
    }

    private fun formatCprRailsJson(overview: CprRailOverview): String {
        val root = JSONObject()
            .put("slot", overview.slot)
            .put("socModel", overview.socModel)
            .put("socRev", overview.socRev)
            .put("engine", overview.engine)
            .put("cprRev", overview.cprRev)
            .put("cprHash", overview.cprHash)
            .put("cprBinEntries", overview.cprBinEntries)
            .put("qfpromRegions", overview.qfpromRegions)
            .put("key7Active", overview.key7Active)
            .put("elapsedUs", overview.elapsedUs)
        val railsArr = JSONArray()
        for (rail in overview.rails) {
            val desc = descriptorForRail(rail.id, rail.rawName)
            val levelsArr = JSONArray()
            for (lvl in rail.levels) {
                levelsArr.put(
                    JSONObject()
                        .put("index", lvl.index)
                        .put("cornerId", lvl.cornerId)
                        .put("vlvl", lvl.vlvl)
                        .put("stockLoMv", lvl.stockLoMv)
                        .put("stockHiMv", lvl.stockHiMv)
                        .put("key7LoMv", lvl.key7LoMv)
                        .put("key7HiMv", lvl.key7HiMv)
                        .put("sltMarginUv", lvl.sltMarginUv),
                )
            }
            railsArr.put(
                JSONObject()
                    .put("id", "0x${rail.id.toString(16)}")
                    .put("code", desc.code)
                    .put("rawName", rail.rawName)
                    .put("funcId", rail.funcId)
                    .put("hasAgingSensor", rail.hasAgingSensor)
                    .put("stepUv", rail.stepUv)
                    .put("levels", levelsArr),
            )
        }
        root.put("rails", railsArr)
        return root.toString(2)
    }

    private fun formatProbeText(snapshot: DeviceSnapshot, autoRestore: AutoRestoreSnapshot?): String = buildString {
        val probe = snapshot.systemProbe
        appendLine("device=${snapshot.deviceModel} (${snapshot.deviceName})")
        appendLine("soc=${snapshot.socModel}")
        appendLine("kernel=${snapshot.kernelRelease}")
        appendLine("pageSizeBytes=${snapshot.pageSizeBytes ?: -1}")
        appendLine("slot=${snapshot.slotSuffix}")
        appendLine("bootReason=${probe.bootReason ?: "none"}")
        appendLine("isAbnormalBoot=${probe.isAbnormalBoot}")
        appendLine("pstoreCrash=${probe.pstoreCrash ?: "none"}")
        appendLine("adjBackend=${snapshot.adjBackend}")
        appendLine("adjDirPath=${probe.adjDirPath ?: "none"}")
        appendLine("regmapNode=${probe.regmapNode ?: "none"}")
        appendLine("sdam2NvmemPath=${probe.sdam2NvmemPath ?: "none"}")
        appendLine("sdam2Pmic=${probe.sdam2Pmic ?: "none"}")
        appendLine("socInfo=${probe.socInfo ?: "none"}")
        appendLine("qfpromAging=${probe.qfpromAging?.formatRawHex() ?: "none"}")
        appendLine("qptRails=${probe.qptRails.joinToString(",")}")
        appendLine("cpufreqPolicies=${probe.cpufreqPolicies.joinToString(",")}")
        appendLine("energyModelDomains=${probe.energyModelDomains.joinToString(",")}")
        if (autoRestore != null) {
            appendLine("ksuModuleInstalled=${autoRestore.moduleInstalled}")
            appendLine("autoRestoreEnabled=${autoRestore.config.enabled}")
            appendLine("autoRestoreTarget=${autoRestore.config.targetSet ?: "none"}")
            appendLine("autoRestoreStatus=${autoRestore.status?.action ?: "none"} (${autoRestore.status?.detail ?: ""})")
        }
    }
}
