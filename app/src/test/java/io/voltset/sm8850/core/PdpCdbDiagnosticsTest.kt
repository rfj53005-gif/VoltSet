package io.voltset.sm8850.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdpCdbDiagnosticsTest {
    private val little = PdpCdbParser.HASH_CLUS0
    private val big = PdpCdbParser.HASH_CLUS1
    private val overrideHash = PdpCdbParser.HASH_OVERRIDE

    private fun record(set: Int = 1, mode: Byte = 3): ByteArray =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(set).put(mode).array()

    private fun cfdb(vararg blobs: Pair<UInt, ByteArray>): ByteArray =
        cfdbEntries(
            blobs.map { (hash, v) -> Triple(hash, 2, v) },
        )

    private fun cfdbEntries(entries: List<Triple<UInt, Int, ByteArray>>): ByteArray {
        val blobSize = entries.filter { it.second == 2 }.sumOf { it.third.size }
        var pos = 16 + entries.size * 16
        val b = ByteBuffer.allocate(pos + blobSize).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, PdpCdbParser.CFDB_MAGIC.toInt())
        b.putInt(4, entries.size)
        entries.forEachIndexed { i, (hash, type, v) ->
            val start = 16 + i * 16
            b.putInt(start, hash.toInt())
            if (type == 0) {
                val scalar = if (v.isNotEmpty()) ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).int else 0
                b.putInt(start + 4, scalar)
                b.putInt(start + 8, (4 shl 8) or 0)
            } else {
                b.putInt(start + 4, pos)
                b.putInt(start + 8, (v.size shl 8) or type)
                v.copyInto(b.array(), pos)
                pos += v.size
            }
        }
        return b.array()
    }

    @Test
    fun distinguishesRecognizedZeroProfilesFromUnrecognizedTables() {
        val p = PdpCdbParser.parse(cfdb(little to record(), big to record()))
        assertTrue(p.sets.all { it.clus0.isNoOp && it.clus1.isNoOp })
        fun assertBad(input: ByteArray, expected: String) {
            val error = runCatching { PdpCdbParser.parse(input) }.exceptionOrNull()
            assertTrue("Actual error: $error", error is IllegalArgumentException && error.message.orEmpty().contains(expected))
        }
        assertBad(cfdb(little to record()), "布局未识别")
        assertBad(cfdb(little to record(), big to record(mode = 99)), "模式无法识别")
        assertBad(cfdb(little to record(), big to ByteArray(0)), "表为空")
        assertBad(cfdb(little to record(), big to ByteArray(5)), "表为空")
        assertBad(cfdb(little to record(), big to ByteArray(14)), "记录尾部")
        assertBad(cfdb(little to record(), big to record(), big to record()), "布局未识别")
        assertBad(cfdb(little to record(), big to (record() + byteArrayOf(1))), "记录尾部")
    }

    @Test
    fun parsesStockEmptyZeroTerminatedTableAndReportsAccurateCompatibility() {
        val emptyTable = PdpCdbParser.parse(
            cfdbEntries(
                listOf(
                    Triple(little, 2, ByteArray(13)),
                    Triple(big, 2, ByteArray(13)),
                    Triple(overrideHash, 0, ByteArray(4)),
                ),
            ),
        )
        assertEquals(0, emptyTable.overrideSetId)
        assertTrue(emptyTable.clus0Records.isEmpty())
        assertTrue(emptyTable.clus1Records.isEmpty())
        assertTrue(emptyTable.sets.all { it.clus0.isNoOp && it.clus1.isNoOp })

        val base = List(12) { i ->
            ScmiPoint(i / 6, i % 6, 384_000L + i * 100_000L, 10_000, 800, true)
        }
        val cdt = CdtStatus(CdtState.STOCK, 6, 0, emptyList(), "stock")
        val inferred = VoltageSetEstimator.inferRunningSetDetailed(emptyTable.sets, base, base, emptyMap(), cdt, listOf(1))
        assertNull(inferred.setId)
        assertTrue(inferred.summary.contains("无偏移候选无法区分"))

        val report = CompatibilityChecker.evaluate(
            CompatibilityInput(
                socModel = "SM8850",
                isSm8850 = true,
                pageSizeBytes = 4096,
                debugfsPath = "/sys/kernel/debug",
                debugfsPrivateNs = false,
                adjBackend = AdjBackend.DEBUGFS,
                adjAvailable = true,
                adjSetNodePresent = true,
                adjError = null,
                sdamCpussIndex = 1,
                sdamGlobalIndex = 1,
                reg7151Hex = "99",
                pdpCdbPath = "/dev/block/by-name/pdp_cdb_b",
                pdpCdb = emptyTable,
                pdpCdbError = null,
                pdpFwPath = null,
                pdpHardwareLimits = null,
                pdpFwError = null,
                cdtStatus = cdt,
                scmiModuleAsset = null,
                scmiSource = ScmiDataSource.ENERGY_MODEL,
                scmiError = null,
                scmiPoints = base,
            ),
        )
        assertEquals(CompatibilityLevel.UNSUPPORTED, report.level)
        val cdbItem = report.items.first { it.id == "pdp_cdb" }
        assertEquals(CheckStatus.FAIL, cdbItem.status)
        assertTrue(cdbItem.summary.contains("原厂固件未配置任何 OEM 调压条目（空表）"))
        val lockItem = report.items.first { it.id == "override_lock" }
        assertEquals(CheckStatus.PASS, lockItem.status)
        assertTrue(lockItem.summary.contains("未锁定（0）"))
    }

    @Test
    fun hintsCannotConfirmRunningSetWhenAllOffsetsAreIdenticalZeros() {
        val p = PdpCdbParser.parse(cfdb(little to record(), big to record()))
        val base = List(12) { i ->
            ScmiPoint(i / 6, i % 6, 384_000L + i * 100_000L, 10_000, 800, true)
        }
        val cdt = CdtStatus(CdtState.STOCK, 6, 0, emptyList(), "stock")
        for (hints in listOf(emptyList(), listOf(1), listOf(7))) {
            val result = VoltageSetEstimator.inferRunningSetDetailed(p.sets, base, base, emptyMap(), cdt, hints)
            assertNull(result.setId)
            assertTrue(result.summary.contains("无偏移候选无法区分"))
        }
    }
}
