package io.voltset.sm8850

import android.content.Context
import io.voltset.sm8850.core.QptSessionTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class CpuStressController(context: Context) {
    private val cpuStress = CpuStress(context)
    private var job: Job? = null

    val isRunning: Boolean
        get() = job?.isActive == true

    fun start(
        scope: CoroutineScope,
        mode: CpuStressMode,
        seconds: Int,
        autoStartQpt: Boolean,
        onStartQpt: () -> Unit,
        onStopQpt: () -> Unit,
        onUpdateState: ((VoltSetUiState) -> VoltSetUiState) -> Unit,
    ) {
        if (isRunning) return
        if (autoStartQpt) {
            onStartQpt()
        }
        val stressTracker = QptSessionTracker(maxSamples = 0)
        LiveTelemetryHub.attachStressTracker(stressTracker)
        onUpdateState {
            it.copy(
                cpuStressRunning = true,
                cpuStressStats = null,
                cpuStressMessage = null,
                cpuStressAvgPowerMw = null,
                cpuStressAvgCpu0Mhz = null,
                cpuStressAvgCpu1Mhz = null,
            )
        }
        job = scope.launch {
            try {
                val stats = cpuStress.run(mode, seconds) { progress ->
                    val window = LiveTelemetryHub.snapshotStressTracker(stressTracker)
                    onUpdateState {
                        it.copy(
                            cpuStressStats = progress,
                            cpuStressAvgPowerMw = window?.avgCpuTotalMw ?: it.cpuStressAvgPowerMw,
                            cpuStressAvgCpu0Mhz = window?.avgCpu0Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu0Mhz,
                            cpuStressAvgCpu1Mhz = window?.avgCpu1Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu1Mhz,
                        )
                    }
                }
                val window = LiveTelemetryHub.snapshotStressTracker(stressTracker)
                val msg = if (stats.stoppedForThermal) {
                    "设备热状态过高，已自动停止 CPU 压测"
                } else {
                    "CPU 压测完成：${stats.verifiedBlocks} 次校验全部通过"
                }
                onUpdateState {
                    it.copy(
                        cpuStressStats = stats,
                        cpuStressMessage = msg,
                        cpuStressAvgPowerMw = window?.avgCpuTotalMw ?: it.cpuStressAvgPowerMw,
                        cpuStressAvgCpu0Mhz = window?.avgCpu0Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu0Mhz,
                        cpuStressAvgCpu1Mhz = window?.avgCpu1Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu1Mhz,
                    )
                }
            } catch (cancelled: CancellationException) {
                onUpdateState { it.copy(cpuStressMessage = "CPU 压测已停止") }
                throw cancelled
            } catch (err: Exception) {
                onUpdateState { it.copy(cpuStressMessage = err.message ?: "CPU 压测失败") }
            } finally {
                LiveTelemetryHub.detachStressTracker(stressTracker)
                onUpdateState { it.copy(cpuStressRunning = false) }
                if (autoStartQpt) {
                    onStopQpt()
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
    }
}
