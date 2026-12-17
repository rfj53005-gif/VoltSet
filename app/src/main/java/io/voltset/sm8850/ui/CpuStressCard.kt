package io.voltset.sm8850.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.CpuStressMode
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.cpuRailVoltageLabel
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun CpuStressCard(
    state: VoltSetUiState,
    hasQpt: Boolean,
    onStart: (CpuStressMode, Int) -> Unit,
    onStop: () -> Unit,
) {
    val semantic = LocalVoltSetColors.current
    var mode by rememberSaveable { mutableStateOf(CpuStressMode.ALL_CORES) }
    var seconds by rememberSaveable { mutableIntStateOf(30) }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (state.cpuStressRunning) 1.5.dp else 1.dp,
            color = if (state.cpuStressRunning) MaterialTheme.colorScheme.primary else semantic.subtleBorder,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "CPU 稳定性压测",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (hasQpt) {
                            "${mode.summary}（压测时自动联动 QPT 记录均功耗）"
                        } else {
                            mode.summary
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (state.cpuStressRunning) {
                    OutlinedButton(onClick = onStop) { Text("停止压测") }
                } else {
                    Button(
                        onClick = { onStart(mode, seconds) },
                        enabled = !state.busy,
                    ) { Text("开始压测") }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (option in CpuStressMode.entries) {
                    FilterChip(
                        selected = mode == option,
                        onClick = { mode = option },
                        enabled = !state.cpuStressRunning,
                        label = { Text(option.label) },
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (duration in listOf(15, 30, 60, 120)) {
                    FilterChip(
                        selected = seconds == duration,
                        onClick = { seconds = duration },
                        enabled = !state.cpuStressRunning,
                        label = { Text("${duration} 秒") },
                    )
                }
            }

            state.cpuStressStats?.let { stats ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${stats.mode.label} · ${stats.elapsedSeconds}s / ${stats.threads} 线程 · 校验 ${stats.verifiedBlocks} 块 (${String.format(Locale.US, "%.2f", stats.opsPerSec / 1_000_000.0)} M ops/s)",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            fontWeight = FontWeight.Medium,
                        )
                        val qptLine = buildList {
                            state.cpuStressAvgPowerMw?.let { add("CPU 均功耗 ${it.roundToInt()} mW") }
                            if ((state.cpuStressAvgCpu0Mhz ?: 0) > 0 || (state.cpuStressAvgCpu1Mhz ?: 0) > 0) {
                                add("均频 ${state.cpuStressAvgCpu0Mhz ?: 0}/${state.cpuStressAvgCpu1Mhz ?: 0} MHz")
                            }
                            if (state.cpuStressRunning && state.liveVoltages != null) {
                                val v0 = cpuRailVoltageLabel(state.liveVoltages.apc0)
                                val v1 = cpuRailVoltageLabel(state.liveVoltages.apc1)
                                add("APC0 $v0 / APC1 $v1")
                            }
                        }.joinToString(" · ")
                        if (qptLine.isNotEmpty()) {
                            Text(
                                text = qptLine,
                                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                color = semantic.goodAccent,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            state.cpuStressMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if ("不一致" in msg || "失败" in msg) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}
