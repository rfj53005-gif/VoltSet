package io.voltset.sm8850

import android.content.Context
import io.voltset.sm8850.core.GpuBin
import io.voltset.sm8850.core.GpuDraft
import io.voltset.sm8850.core.GpuVendorBoot
import io.voltset.sm8850.core.GpuVoltageCorners
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

// The DTB parser enforces unique table indices, but speed-bin is optional and may repeat.
internal val GpuBin.baselineKey: String get() = "$index:${speedBin ?: "none"}"

internal fun GpuVendorBoot.baselineTables(): Map<String, Map<Long, Long>> =
    bins.associate { bin ->
        bin.baselineKey to rows(GpuDraft(), bin.index)
            .map { it.value }
            .filter { it.frequencyHz > 0L }
            .associate { it.frequencyHz to it.voltageLevel }
    }.filterValues { it.isNotEmpty() }

internal fun matchLegacyGpuTables(
    bins: List<GpuBin>,
    legacy: Map<String, Map<Long, Long>>,
): Map<String, Map<Long, Long>> = buildMap {
    for (bin in bins) {
        // Old files keyed only by speed-bin silently overwrote duplicates. "default" could
        // also be a copy of the active bin, so only trust it for a sole unnamed table.
        if (bins.count { it.speedBin == bin.speedBin } != 1) continue
        if (bin.speedBin == null && (bins.size != 1 || legacy.size != 1)) continue
        legacy[bin.speedBin?.toString() ?: "default"]?.let { put(bin.baselineKey, it) }
    }
}

/**
 * Stores per-device/DTB stock GPU voltage tables and `gfx.lvl` corners locally so users can
 * continue comparing against their own unmodified stock table after flashing a patched `vendor_boot`.
 */
internal class GpuBaselineStore(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    fun load(snapshot: GpuSnapshot): GpuVoltageReference? = runCatching {
        val device = snapshot.source.device
        val dtbIndex = snapshot.source.dtbIndex
        if (!file.isFile) return null
        val root = JSONObject(file.readText())
        val entry = root.optJSONObject(key(device, dtbIndex)) ?: return null
        val model = entry.optString("model").ifBlank { "$device (本机备份)" }
        val build = entry.optString("build").ifBlank { "未知版本" }
        val cornersArray = entry.optJSONArray("corners") ?: return null
        val cornerLevels = (0 until cornersArray.length()).map { cornersArray.getInt(it) }
        val corners = GpuVoltageCorners.fromLevels(cornerLevels) ?: return null
        val legacy = !entry.has("tables")
        val binsObj = entry.optJSONObject(if (legacy) "voltages" else "tables") ?: return null
        val tables = linkedMapOf<String, Map<Long, Long>>()
        for (binKey in binsObj.keys()) {
            val freqObj = binsObj.getJSONObject(binKey)
            val freqMap = linkedMapOf<Long, Long>()
            for (hzKey in freqObj.keys()) {
                val hz = hzKey.toLongOrNull() ?: continue
                freqMap[hz] = freqObj.getLong(hzKey)
            }
            if (freqMap.isNotEmpty()) {
                tables[binKey] = freqMap
            }
        }
        if (tables.isEmpty()) return null
        GpuVoltageReference(
            model = model, build = build, voltages = emptyMap(), corners = corners,
            localTables = if (legacy) matchLegacyGpuTables(snapshot.image.bins, tables) else tables,
        )
    }.getOrNull()

    fun save(snapshot: GpuSnapshot): GpuVoltageReference {
        val corners = checkNotNull(snapshot.voltageCorners) { "未读取到本机 GFX 电压档位表，无法保存原厂基线" }
        val tables = snapshot.image.baselineTables()
        check(tables.isNotEmpty()) { "GPU 频压表为空，无法保存基线" }
        val reference = GpuVoltageReference(
            model = "${snapshot.source.device} (本机原厂)",
            build = snapshot.source.build,
            voltages = emptyMap(),
            localTables = tables,
            corners = corners,
        )

        val root = runCatching {
            if (file.isFile) JSONObject(file.readText()) else JSONObject()
        }.getOrElse { JSONObject() }

        val entry = JSONObject()
            .put("model", reference.model)
            .put("build", reference.build)
            .put("corners", JSONArray(corners.availableLevels))
        val binsObj = JSONObject()
        for ((tableKey, freqMap) in tables) {
            val freqObj = JSONObject()
            for ((hz, level) in freqMap) {
                freqObj.put(hz.toString(), level)
            }
            binsObj.put(tableKey, freqObj)
        }
        entry.put("tables", binsObj)
        root.put(key(snapshot.source.device, snapshot.source.dtbIndex), entry)

        writeAtomically(root, "无法保存本机 GPU 基线")
        return reference
    }

    fun clear(device: String, dtbIndex: Int) {
        if (!file.isFile) return
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        if (root.remove(key(device, dtbIndex)) != null) {
            writeAtomically(root, "无法清理本机 GPU 基线")
        }
    }

    private fun writeAtomically(root: JSONObject, errorMessage: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(root.toString(2))
            check(tmp.renameTo(file)) { errorMessage }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        private const val FILE_NAME = "gpu-stock-baselines.json"
        private fun key(device: String, dtbIndex: Int): String = "$device#dtb$dtbIndex"
    }
}
