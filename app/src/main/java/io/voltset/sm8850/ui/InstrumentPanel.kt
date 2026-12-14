package io.voltset.sm8850.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal enum class InstrumentTone { NEUTRAL, ACCENT, GOOD, WARNING, DANGER }

/** Text always carries the state; color and the optional icon add a second cue. */
@Composable
internal fun InstrumentTag(
    text: String,
    modifier: Modifier = Modifier,
    tone: InstrumentTone = InstrumentTone.NEUTRAL,
    @DrawableRes icon: Int? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalVoltSetColors.current
    val (container, content) = when (tone) {
        InstrumentTone.NEUTRAL -> scheme.surfaceVariant to scheme.onSurfaceVariant
        InstrumentTone.ACCENT -> scheme.primaryContainer to scheme.onPrimaryContainer
        InstrumentTone.GOOD -> semantic.goodContainer to semantic.onGoodContainer
        InstrumentTone.WARNING -> semantic.warnContainer to semantic.onWarnContainer
        InstrumentTone.DANGER -> semantic.dangerContainer to semantic.onDangerContainer
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, content.copy(alpha = 0.15f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(14.dp))
            }
            Text(text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}
