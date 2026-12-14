package io.voltset.sm8850.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdpCdbDiagnosticsTest {
    private val little = PdpCdbParser.HASH_CLUS0
    private val big = PdpCdbParser.HASH_CLUS1

    private fun record(set: Int = 1, mode: Byte = 3): ByteArray =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(set).put(mode).array()

    private fun cfdb(vararg blobs: Pair<UInt, ByteArray>): ByteArray {
        var pos = 16 + blobs.size * 16
        val b = ByteBuffer.allocate(pos + blobs.sumOf { it.second.size }).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, PdpCdbParser.CFDB_MAGIC.toInt())
        b.putInt(4, blobs.size)
        blobs.forEachIndexed { i, (hash, v) ->
            val start = 16 + i * 16
            b.putInt(start, hash.toInt())
            b.putInt(start + 4, pos)
            b.putInt(start + 8, (v.size shl 8) or 2)
            v.copyInto(b.array(), pos)
            pos += v.size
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
        assertBad(cfdb(little to record(), big to ByteArray(13)), "表为空")
        assertBad(cfdb(little to record(), big to record(), big to record()), "布局未识别")
        assertBad(cfdb(little to record(), big to (record() + byteArrayOf(1))), "记录尾部")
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
