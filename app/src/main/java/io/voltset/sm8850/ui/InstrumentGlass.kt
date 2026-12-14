package io.voltset.sm8850.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp

@Immutable
internal data class GlassFinish(
    val near: Color,
    val center: Color,
    val far: Color,
    val rimLight: Color,
    val rimShade: Color,
)

@Immutable
internal data class InstrumentGlassPalette(
    val chrome: GlassFinish,
    val bootReadout: GlassFinish,
    val monitorHeader: GlassFinish,
)

/**
 * Composite a translucent tint over a fixed backdrop, rather than displaying or blurring
 * anything behind the card. The final opaque stops bound text contrast on every screen.
 */
private fun frost(
    near: Color,
    center: Color,
    far: Color,
    veil: Color,
    rimLight: Color,
    rimShade: Color,
) = GlassFinish(
    veil.compositeOver(near),
    veil.compositeOver(center),
    veil.compositeOver(far),
    rimLight,
    rimShade,
)

internal val LightInstrumentGlass = InstrumentGlassPalette(
    chrome = frost(
        Color(0xFFD2EAEB), Color(0xFFE6EFF9), Color(0xFFCFEBE3), Color(0xA6FFFFFF),
        Color(0xE5FFFFFF), Color(0xFFB7D0D6),
    ),
    bootReadout = frost(
        Color(0xFF99D8CA), Color(0xFFD0E5F6), Color(0xFFA4DBD4), Color(0x68ECFCF9),
        Color(0xEEFFFFFF), Color(0xFF8BBEB5),
    ),
    monitorHeader = frost(
        Color(0xFFC9E7E8), Color(0xFFE7EFFC), Color(0xFFCEE5E8), Color(0x8CFFFFFF),
        Color(0xF2FFFFFF), Color(0xFFABC8CE),
    ),
)

internal val DarkInstrumentGlass = InstrumentGlassPalette(
    chrome = frost(
        Color(0xFF2C4857), Color(0xFF283A53), Color(0xFF20353F), Color(0x9614232A),
        Color(0xFF557680), Color(0xFF2D444E),
    ),
    bootReadout = frost(
        Color(0xFF2C7067), Color(0xFF36566F), Color(0xFF184449), Color(0x85112B2D),
        Color(0xFF679F98), Color(0xFF365D62),
    ),
    monitorHeader = frost(
        Color(0xFF2D4D54), Color(0xFF2D435F), Color(0xFF1C3440), Color(0x8C15232A),
        Color(0xFF4D6D7B), Color(0xFF2B4854),
    ),
)

internal val LocalInstrumentGlass = staticCompositionLocalOf { LightInstrumentGlass }

/** Static, shape-bounded fill and one highlight rim. No blur, animation or per-sample drawing. */
@Composable
internal fun Modifier.instrumentGlass(finish: GlassFinish, shape: Shape = RectangleShape): Modifier {
    val fill = remember(finish) { Brush.linearGradient(listOf(finish.near, finish.center, finish.far)) }
    val rim = remember(finish) { Brush.linearGradient(listOf(finish.rimLight, finish.rimShade)) }
    return background(fill, shape).border(1.dp, rim, shape)
}
