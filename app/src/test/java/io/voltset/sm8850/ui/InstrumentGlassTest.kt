package io.voltset.sm8850.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentGlassTest {
    @Test
    fun lightReadoutsStayLegibleAcrossTheirCompositedBacking() {
        assertLegible(LightInstrumentGlass.chrome, listOf(LightScheme.onSurface, LightScheme.onSurfaceVariant))
        assertLegible(LightInstrumentGlass.bootReadout, listOf(LightScheme.onPrimaryContainer))
        assertLegible(LightInstrumentGlass.monitorHeader, listOf(LightScheme.onSurface, LightScheme.onSurfaceVariant))
    }

    @Test
    fun darkReadoutsStayLegibleAcrossTheirCompositedBacking() {
        assertLegible(DarkInstrumentGlass.chrome, listOf(DarkScheme.onSurface, DarkScheme.onSurfaceVariant))
        assertLegible(DarkInstrumentGlass.bootReadout, listOf(DarkScheme.onPrimaryContainer))
        assertLegible(DarkInstrumentGlass.monitorHeader, listOf(DarkScheme.onSurface, DarkScheme.onSurfaceVariant))
    }

    private fun assertLegible(finish: GlassFinish, foregrounds: List<Color>) {
        val stops = listOf(finish.near, finish.center, finish.far)
        assertTrue(stops.distinct().size == 3)
        for (color in stops) assertEquals(1f, color.alpha, 0f)
        val samples = stops.zipWithNext().flatMap { (start, end) ->
            (0..64).map { lerp(start, end, it / 64f) }
        }
        for (fg in foregrounds) {
            val worst = samples.minOf { bg ->
                val hi = maxOf(fg.luminance(), bg.luminance())
                val lo = minOf(fg.luminance(), bg.luminance())
                (hi + 0.05f) / (lo + 0.05f)
            }
            assertTrue("Lowest contrast for $fg is $worst", worst >= 4.5f)
        }
    }
}
