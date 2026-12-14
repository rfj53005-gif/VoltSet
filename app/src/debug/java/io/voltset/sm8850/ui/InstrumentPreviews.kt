package io.voltset.sm8850.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.voltset.sm8850.VoltSetTab
import io.voltset.sm8850.VoltSetUiState
import io.voltset.sm8850.core.BaselineSource
import io.voltset.sm8850.core.BootSetStatus
import io.voltset.sm8850.core.CdtInspector
import io.voltset.sm8850.core.ClusterSetSummary
import io.voltset.sm8850.core.CompatibilityLevel
import io.voltset.sm8850.core.CompatibilityReport
import io.voltset.sm8850.core.CpuCoreStatus
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.PdpCdbData
import io.voltset.sm8850.core.QptInstantPower
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.RailVoltage
import io.voltset.sm8850.core.VoltageSetProfile

// IDE-only synthetic fixtures. No root, backend, or device access.
private fun demoSnapshot(): DeviceSnapshot {
    fun cluster(index: Int, offset: Int) =
        ClusterSetSummary(index, offset, 0, emptyList(), offset, offset, 0, 0)
    val sets = listOf(
        VoltageSetProfile(1, cluster(0, 0), cluster(1, 0)),
        VoltageSetProfile(5, cluster(0, -8), cluster(1, -4)),
        VoltageSetProfile(6, cluster(0, -20), cluster(1, -12)),
    )
    return DeviceSnapshot(
        bootId = "preview",
        socModel = "SM8850",
        deviceModel = "演示设备",
        deviceName = "preview",
        slotSuffix = "_a",
        kernelRelease = "preview",
        pageSizeBytes = 4096,
        isSm8850 = true,
        debugfsPath = null,
        adjAvailable = true,
        adjSetNodePresent = true,
        adjError = null,
        bootSet = BootSetStatus(5, 5, 6, null, scmiInferredIndex = 5),
        sdamCpussIndex = 6,
        sdamGlobalIndex = 1,
        reg7151Hex = "8e",
        pdpCdbPath = null,
        pdpCdb = PdpCdbData(null, emptyList(), emptyList(), sets),
        pdpCdbError = null,
        pdpFwPath = null,
        pdpHardwareLimits = null,
        pdpFwError = null,
        cdtPath = null,
        cdtStatus = CdtInspector.inspect(ByteArray(64)),
        scmiModuleAsset = null,
        scmiError = null,
        scmiPoints = emptyList(),
        qualityReport = null,
        baselineSource = BaselineSource.VOLTSET,
        baselinePoints = null,
        voltageDiffRows = emptyList(),
        setEstimates = emptyMap(),
        compatibility = CompatibilityReport(
            CompatibilityLevel.COMPATIBLE, "兼容", "仅为界面演示数据", emptyList(), 2, -20,
        ),
    )
}

@Composable
private fun SetsPreview(dark: Boolean) {
    val snapshot = demoSnapshot()
    VoltSetTheme(darkTheme = dark) {
        Scaffold(
            topBar = { VoltSetTopBar("SM8850 · 界面演示", busy = false, refreshEnabled = true, onRefresh = {}) },
            bottomBar = { VoltSetNavigation(VoltSetTab.SETS) {} },
        ) { padding ->
            SetsScreen(
                state = VoltSetUiState(snapshot = snapshot),
                snapshot = snapshot,
                onApplySet = {},
                onResetDefault = {},
                onReboot = {},
                onToggleExpanded = {},
                onUpdateAutoRestore = { _, _, _ -> },
                onOpenCompatTab = {},
                modifier = Modifier.padding(padding),
            )
        }
    }
}

@Preview(name = "Sets · light", locale = "zh-rCN", widthDp = 393, heightDp = 852, showBackground = true)
@Composable
private fun SetsLightPreview() = SetsPreview(dark = false)

@Preview(name = "Sets · dark · compact + larger text", locale = "zh-rCN", widthDp = 320, heightDp = 800, fontScale = 1.3f)
@Composable
private fun SetsDarkPreview() = SetsPreview(dark = true)

@Composable
private fun MonitorPreview(live: Boolean, dark: Boolean) {
    val snapshot = demoSnapshot()
    val volts = LiveRailVoltages(apc0 = RailVoltage(760, 760), apc1 = RailVoltage(828, 828))
    val intervals = listOf(
        QptInstantPower(450.0, 660.0, 130.0, null, 1000, voltages = volts),
        QptInstantPower(480.0, 690.0, 140.0, null, 1000, voltages = volts),
        QptInstantPower(420.0, null, 136.0, null, 1000, voltages = volts),
    )
    val state = VoltSetUiState(
        snapshot = snapshot,
        qptMonitoring = live,
        liveVoltages = volts.takeIf { live },
        liveCoreStatuses = if (live) listOf(CpuCoreStatus(0, true, 24), CpuCoreStatus(1, false)) else emptyList(),
        liveCpu0FreqKhz = if (live) 1_900_000 else 0,
        liveCpu1FreqKhz = if (live) 2_600_000 else 0,
        qptInstant = intervals.last().takeIf { live },
        qptSession = QptPowerParser.summarizeSession(intervals),
        qptHistory = intervals,
    )
    VoltSetTheme(darkTheme = dark) {
        Scaffold(
            topBar = { VoltSetTopBar("SM8850 · 界面演示", busy = false, refreshEnabled = true, onRefresh = {}) },
            bottomBar = { VoltSetNavigation(VoltSetTab.VOLTAGE) {} },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp)) {
                QptPowerCard(
                    state = state,
                    rows = emptyList(),
                    isSm8850 = snapshot.isSm8850,
                    bootSetId = state.powerRecordSetIndex,
                    onToggleMonitor = {},
                    onToggleOverlay = {},
                    onResetSession = {},
                    onSaveRecord = {},
                    onDeleteRecord = {},
                    onClearRecords = {},
                )
            }
        }
    }
}

@Preview(name = "Monitor · live", locale = "zh-rCN", widthDp = 393, heightDp = 852)
@Composable
private fun LiveMonitorPreview() = MonitorPreview(live = true, dark = true)

@Preview(name = "Monitor · stopped · compact", locale = "zh-rCN", widthDp = 320, heightDp = 800, fontScale = 1.3f)
@Composable
private fun StoppedMonitorPreview() = MonitorPreview(live = false, dark = false)
