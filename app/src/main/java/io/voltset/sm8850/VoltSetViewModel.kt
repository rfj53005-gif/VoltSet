package io.voltset.sm8850

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.voltset.sm8850.core.AutoRestoreSnapshot
import io.voltset.sm8850.core.BaselineSource
import io.voltset.sm8850.core.ClusterSetSummary
import io.voltset.sm8850.core.CompatibilityChecker
import io.voltset.sm8850.core.CprRailOverview
import io.voltset.sm8850.core.CpuCoreStatus
import io.voltset.sm8850.core.DeviceSnapshot
import io.voltset.sm8850.core.LiveRailVoltages
import io.voltset.sm8850.core.QptInstantPower
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.QptSessionStats
import io.voltset.sm8850.core.QptSessionTracker
import io.voltset.sm8850.core.SavedSetPowerRecord
import io.voltset.sm8850.core.ScmiPlanParser
import io.voltset.sm8850.core.VoltageSetEstimator
import io.voltset.sm8850.core.VoltageSetProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class VoltSetTab {
    SETS,
    VOLTAGE,
    GPU,
    COMPAT,
}

internal data class VoltSetUiState(
    val loading: Boolean = false,
    val busyAction: String? = null,
    val error: String? = null,
    val snapshot: DeviceSnapshot? = null,
    val snackbarMessage: String? = null,
    val selectedTab: VoltSetTab = VoltSetTab.SETS,
    val selectedClusterFilter: Int? = null,
    val expandedSetIds: Set<Int> = emptySet(),
    val pendingConfirmSet: VoltageSetProfile? = null,
    val showRebootConfirm: Boolean = false,
    val qptMonitoring: Boolean = false,
    val overlayMonitoring: Boolean = false,
    val liveVoltages: LiveRailVoltages? = null,
    val liveCoreStatuses: List<CpuCoreStatus> = emptyList(),
    val liveCpu0FreqKhz: Int = 0,
    val liveCpu1FreqKhz: Int = 0,
    val liveGpuFreqHz: Long = 0L,
    val liveTempC: Double? = null,
    val qptInstant: QptInstantPower? = null,
    val qptSession: QptSessionStats? = null,
    val qptHistory: List<QptInstantPower> = emptyList(),
    val qptError: String? = null,
    val savedPowerRecords: Map<Int, SavedSetPowerRecord> = emptyMap(),
    val autoRestore: AutoRestoreSnapshot? = null,
    val cprRails: CprRailOverview? = null,
    val cprRailsError: String? = null,
    val cpuStressRunning: Boolean = false,
    val cpuStressStats: CpuStressStats? = null,
    val cpuStressMessage: String? = null,
    val cpuStressAvgPowerMw: Double? = null,
    val cpuStressAvgCpu0Mhz: Int? = null,
    val cpuStressAvgCpu1Mhz: Int? = null,
) {
    val busy: Boolean get() = loading || busyAction != null
    val controlsEnabled: Boolean get() = snapshot != null && !busy && error == null

    val powerRecordSetIndex: Int?
        get() = if (controlsEnabled && snapshot?.cdtStatus?.key7Enabled == false) {
            snapshot.bootSet.powerRecordSetIndex
        } else null

    val powerRecordHint: String
        get() = when {
            !controlsEnabled -> "设备状态未确认，请刷新后再记录"
            snapshot?.cdtStatus?.key7Enabled == true -> "CDT Key 7 已开启，SCMI 无法核对档位，仅显示功耗"
            powerRecordSetIndex == null -> "SCMI 未唯一确认当前档位，仅显示功耗，不写入历史"
            else -> "至少需要 3 个中核和大核功耗都有效的采样区间"
        }

    /** Shared by the button and the actual save handler; each click rechecks current state. */
    fun currentPowerRecord(recordedAtMs: Long): SavedSetPowerRecord? {
        val id = powerRecordSetIndex ?: return null
        val stats = qptSession?.takeIf { it.sampleCount >= 3 } ?: return null
        return QptPowerParser.buildSavedRecord(id, stats, recordedAtMs)
    }

    fun canRefreshOnResume(lastSuccessfulRefreshMs: Long?, nowMs: Long): Boolean =
        !busy && !cpuStressRunning && !qptMonitoring &&
            selectedTab != VoltSetTab.GPU && pendingConfirmSet == null && !showRebootConfirm &&
            (lastSuccessfulRefreshMs == null || nowMs - lastSuccessfulRefreshMs >= 5000L)
}

internal class VoltSetViewModel(application: Application) : AndroidViewModel(application) {
    private val backend = RootBackend(application.applicationContext)
    private val cpuStress = CpuStress(application.applicationContext)
    private val powerPrefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(VoltSetUiState())
    val state: StateFlow<VoltSetUiState> = _state.asStateFlow()

    private var lastSuccessfulRefreshMs: Long? = null
    private var cpuStressJob: Job? = null
    private val powerRecordsMutex = Mutex()

    init {
        val loaded = QptPowerParser.deserializeRecords(powerPrefs.getString(KEY_RECORDS, null))
        if (loaded.isNotEmpty()) {
            _state.update { it.copy(savedPowerRecords = loaded) }
        }
        viewModelScope.launch {
            LiveTelemetryHub.state.collect { telemetry ->
                _state.update { current ->
                    current.copy(
                        qptMonitoring = telemetry.running,
                        overlayMonitoring = telemetry.overlayActive,
                        liveVoltages = telemetry.activeVoltages,
                        liveCoreStatuses = telemetry.activeCoreStatuses,
                        liveCpu0FreqKhz = telemetry.activeCpu0FreqKhz,
                        liveCpu1FreqKhz = telemetry.activeCpu1FreqKhz,
                        liveGpuFreqHz = telemetry.activeGpuFreqHz,
                        liveTempC = telemetry.activeTempC,
                        qptInstant = telemetry.instant,
                        qptSession = telemetry.session,
                        qptHistory = telemetry.history,
                        qptError = telemetry.error,
                    )
                }
            }
        }
    }

    fun refreshOnResume() {
        val current = _state.value
        if (current.canRefreshOnResume(lastSuccessfulRefreshMs, SystemClock.elapsedRealtime())) {
            refresh(reuse = current.snapshot.takeIf { current.error == null })
        }
    }

    fun refresh() = refresh(reuse = null)

    private data class RefreshBundle(
        val snapshot: DeviceSnapshot,
        val sharedPower: Map<Int, SavedSetPowerRecord>?,
        val autoRestore: AutoRestoreSnapshot?,
        val cprRailsResult: Result<CprRailOverview>,
    )

    private fun refresh(reuse: DeviceSnapshot?) {
        if (_state.value.busy) return
        val existingCprRails = _state.value.cprRails
        _state.update {
            it.copy(loading = true, error = null, pendingConfirmSet = null, showRebootConfirm = false)
        }
        viewModelScope.launch {
            attempt {
                val reused = reuse != null && backend.hasSameReadback(reuse)
                val snap = if (reused) {
                    reuse
                } else {
                    maybeAutoSaveBaseline(backend.readStatus())
                }
                coroutineScope {
                    val sharedPowerDeferred = async { syncPowerRecordsOnRefresh() }
                    val autoRestoreDeferred = async { attempt { backend.readAutoRestore() }.getOrNull() }
                    val cprDeferred = async {
                        if (reused && existingCprRails != null) {
                            Result.success(existingCprRails)
                        } else {
                            attempt { backend.readCprRails(snap.cdtStatus.key7Enabled) }
                        }
                    }
                    val autoRestore = autoRestoreDeferred.await()
                    if (autoRestore != null) {
                        AutoRestoreReceiver.setLocalEnabled(getApplication(), autoRestore.config.enabled)
                    }
                    RefreshBundle(
                        snapshot = snap,
                        sharedPower = sharedPowerDeferred.await(),
                        autoRestore = autoRestore,
                        cprRailsResult = cprDeferred.await(),
                    )
                }
            }.onSuccess { bundle ->
                lastSuccessfulRefreshMs = SystemClock.elapsedRealtime()
                LiveTelemetryHub.scmiRows = bundle.snapshot.voltageDiffRows
                _state.update { current ->
                    current.copy(
                        loading = false,
                        error = null,
                        snapshot = bundle.snapshot,
                        savedPowerRecords = bundle.sharedPower ?: current.savedPowerRecords,
                        autoRestore = bundle.autoRestore ?: current.autoRestore,
                        cprRails = bundle.cprRailsResult.getOrNull(),
                        cprRailsError = bundle.cprRailsResult.exceptionOrNull()?.message,
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        loading = false,
                        error = err.message ?: "读取设备状态失败",
                    )
                }
            }
        }
    }

    private suspend fun syncPowerRecordsOnRefresh(): Map<Int, SavedSetPowerRecord>? =
        powerRecordsMutex.withLock {
            val shared = attempt { backend.readPowerRecords() }.getOrNull() ?: return@withLock null
            if (shared.isNotEmpty()) {
                persistPowerPrefs(shared)
                return@withLock shared
            }
            val local = _state.value.savedPowerRecords
            if (local.isNotEmpty()) {
                attempt { backend.writePowerRecords(local) }
                return@withLock local
            }
            emptyMap()
        }

    private suspend fun maybeAutoSaveBaseline(snap: DeviceSnapshot): DeviceSnapshot {
        if (!snap.canSaveStockBaseline || snap.baselineSource == BaselineSource.VOLTSET) {
            return snap
        }
        return attempt { saveBaseline(snap) }.getOrDefault(snap)
    }

    private suspend fun saveBaseline(snap: DeviceSnapshot): DeviceSnapshot {
        val csv = backend.saveBaseline(snap.bootId)
        val points = ScmiPlanParser.parseCsv(csv, snap.isSm8850, snap.qualityReport?.coefficients.orEmpty())
        check(points.any { it.domain == 0 } && points.any { it.domain == 1 }) { "原厂基线缺少完整的 CPU 集群数据" }
        val estimates = VoltageSetEstimator.estimateAll(snap.pdpCdb?.sets.orEmpty(), points, snap.pdpHardwareLimits)
        val scmiHints = listOfNotNull(
            snap.bootSet.previousTargetIndex,
            snap.bootSet.firstSdamIndex?.let { if (it == 0) 1 else it.takeIf { idx -> idx in 1..7 } },
        ).distinct()
        val scmiInference = VoltageSetEstimator.inferRunningSetDetailed(
            sets = snap.pdpCdb?.sets.orEmpty(),
            scmiPoints = snap.scmiPoints,
            baselinePoints = points,
            setEstimates = estimates,
            cdtStatus = snap.cdtStatus,
            preferredHintSetIds = scmiHints,
        )
        val updatedBootSet = snap.bootSet.copy(
            scmiInferredIndex = scmiInference.setId,
            scmiInferenceSummary = scmiInference.summary,
            scmiAmbiguousAcrossDriftModels = scmiInference.ambiguousAcrossDriftModels,
            scmiUsedHint = scmiInference.usedHint,
        )
        val activeSet = updatedBootSet.runningIndex?.let { id -> snap.pdpCdb?.sets?.firstOrNull { it.setId == id } }
        val updated = snap.copy(
            bootSet = updatedBootSet,
            baselineSource = BaselineSource.VOLTSET,
            baselinePoints = points,
            voltageDiffRows = ScmiPlanParser.diff(snap.scmiPoints, points, activeSet),
            setEstimates = estimates,
        )
        return updated.copy(compatibility = CompatibilityChecker.evaluateSnapshot(updated))
    }

    fun selectTab(tab: VoltSetTab) {
        if (tab != VoltSetTab.VOLTAGE) {
            stopCpuStress()
        }
        if (tab != VoltSetTab.VOLTAGE && tab != VoltSetTab.GPU) {
            stopQptMonitor()
        }
        _state.update { it.copy(selectedTab = tab) }
    }

    fun selectClusterFilter(cluster: Int?) {
        _state.update { it.copy(selectedClusterFilter = cluster) }
    }

    fun toggleQptMonitor() {
        val telemetry = LiveTelemetryHub.state.value
        if (telemetry.running) {
            LiveTelemetryHub.release(TelemetryClient.IN_APP)
            if (telemetry.overlayActive) {
                LiveMonitorOverlayService.stop(getApplication())
            }
            return
        }
        startQptMonitorInternal()
    }

    fun toggleOverlayMonitor() {
        val app = getApplication<Application>()
        if (LiveTelemetryHub.state.value.overlayActive) {
            LiveMonitorOverlayService.stop(app)
            return
        }
        if (!Settings.canDrawOverlays(app)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${app.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(intent) }
            showMessage("请先授予 VoltSet 悬浮窗权限，返回后再点开启")
            return
        }
        runCatching {
            LiveMonitorOverlayService.start(app)
        }.onFailure { err ->
            showMessage("启动悬浮窗失败：${err.message ?: "请检查权限"}")
        }
    }

    private fun startQptMonitorInternal() {
        LiveTelemetryHub.acquire(getApplication(), TelemetryClient.IN_APP)
    }

    fun stopQptMonitor() {
        LiveTelemetryHub.release(TelemetryClient.IN_APP)
    }

    fun resetQptSession() {
        LiveTelemetryHub.resetSession()
    }

    fun startCpuStress(mode: CpuStressMode, seconds: Int) {
        val current = _state.value
        if (current.busy || cpuStressJob?.isActive == true) return
        val canMonitor = current.snapshot?.systemProbe?.qptRails?.isNotEmpty() == true ||
            current.snapshot?.isSm8850 == true
        val autoStartQpt = canMonitor && !LiveTelemetryHub.state.value.inAppActive
        if (autoStartQpt) {
            startQptMonitorInternal()
        }
        val stressTracker = QptSessionTracker(maxSamples = 0)
        LiveTelemetryHub.attachStressTracker(stressTracker)
        _state.update {
            it.copy(
                cpuStressRunning = true,
                cpuStressStats = null,
                cpuStressMessage = null,
                cpuStressAvgPowerMw = null,
                cpuStressAvgCpu0Mhz = null,
                cpuStressAvgCpu1Mhz = null,
            )
        }
        cpuStressJob = viewModelScope.launch {
            try {
                val stats = cpuStress.run(mode, seconds) { progress ->
                    val window = LiveTelemetryHub.snapshotStressTracker(stressTracker)
                    _state.update {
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
                _state.update {
                    it.copy(
                        cpuStressStats = stats,
                        cpuStressMessage = msg,
                        cpuStressAvgPowerMw = window?.avgCpuTotalMw ?: it.cpuStressAvgPowerMw,
                        cpuStressAvgCpu0Mhz = window?.avgCpu0Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu0Mhz,
                        cpuStressAvgCpu1Mhz = window?.avgCpu1Mhz?.takeIf { m -> m > 0 } ?: it.cpuStressAvgCpu1Mhz,
                    )
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(cpuStressMessage = "CPU 压测已停止") }
                throw cancelled
            } catch (err: Exception) {
                _state.update { it.copy(cpuStressMessage = err.message ?: "CPU 压测失败") }
            } finally {
                LiveTelemetryHub.detachStressTracker(stressTracker)
                _state.update { it.copy(cpuStressRunning = false) }
                if (autoStartQpt) {
                    stopQptMonitor()
                }
            }
        }
    }

    fun stopCpuStress() {
        cpuStressJob?.cancel()
    }

    fun saveCurrentSetPowerRecord() {
        val current = _state.value
        val record = current.currentPowerRecord(System.currentTimeMillis())
        if (record == null) {
            showMessage(current.powerRecordHint)
            return
        }
        val setId = record.setId
        val next = current.savedPowerRecords + (setId to record)
        persistPowerRecords(next)
        _state.update {
            it.copy(
                savedPowerRecords = next,
                snackbarMessage = "已记录 Set $setId CPU 均功耗：${record.avgCpuTotalMw} mW",
            )
        }
    }

    fun deletePowerRecord(setId: Int) {
        val current = _state.value.savedPowerRecords
        if (setId !in current) return
        val next = current - setId
        persistPowerRecords(next)
        _state.update { it.copy(savedPowerRecords = next) }
    }

    fun clearPowerRecords() {
        persistPowerRecords(emptyMap())
        _state.update {
            it.copy(
                savedPowerRecords = emptyMap(),
                snackbarMessage = "已清空档位功耗对比记录",
            )
        }
    }

    private fun persistPowerPrefs(records: Map<Int, SavedSetPowerRecord>) {
        val serialized = QptPowerParser.serializeRecords(records)
        powerPrefs.edit { putString(KEY_RECORDS, serialized) }
    }

    private fun persistPowerRecords(records: Map<Int, SavedSetPowerRecord>) {
        persistPowerPrefs(records)
        viewModelScope.launch {
            powerRecordsMutex.withLock {
                val latest = _state.value.savedPowerRecords
                persistPowerPrefs(latest)
                attempt { backend.writePowerRecords(latest) }.onFailure { err ->
                    _state.update {
                        it.copy(snackbarMessage = err.message ?: "同步档位功耗记录到共享目录失败")
                    }
                }
            }
        }
    }

    fun updateAutoRestore(enabled: Boolean, targetSet: Int?, allowCdtKey7: Boolean = false) {
        val current = _state.value
        val snap = current.snapshot ?: return
        if (!current.controlsEnabled) return
        val resolvedTarget = targetSet?.takeIf { it in 2..7 }
            ?: current.autoRestore?.config?.targetSet
            ?: snap.sdamCpussIndex?.takeIf { it in 2..7 }
            ?: snap.bootCpussIndex?.takeIf { it in 2..7 }
            ?: 2
        val effectiveAllowCdt = enabled && allowCdtKey7
        _state.update { it.copy(busyAction = if (enabled) "正在开启开机自动写入…" else "正在关闭开机自动写入…") }
        viewModelScope.launch {
            attempt {
                backend.setAutoRestore(enabled, resolvedTarget, snap.bootId, snap.pdpCdbSha256, effectiveAllowCdt)
            }.onSuccess { cfg ->
                AutoRestoreReceiver.setLocalEnabled(getApplication(), cfg.enabled)
                _state.update { st ->
                    val updatedSnapshot = st.autoRestore?.copy(config = cfg)
                        ?: AutoRestoreSnapshot(moduleInstalled = false, config = cfg)
                    st.copy(
                        busyAction = null,
                        autoRestore = updatedSnapshot,
                        snackbarMessage = when {
                            cfg.enabled && cfg.allowCdtKey7 -> "已高风险开启开机自动写入（含 CDT Key 7）：每次开机写入 Set ${cfg.targetSet}"
                            cfg.enabled -> "已开启开机自动写入：每次开机写入 Set ${cfg.targetSet}"
                            else -> "已关闭开机自动写入"
                        },
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        busyAction = null,
                        snackbarMessage = err.message ?: "更新开机自动写入配置失败",
                    )
                }
            }
        }
    }

    fun toggleSetExpanded(setId: Int) {
        _state.update { current ->
            val next = if (setId in current.expandedSetIds) {
                current.expandedSetIds - setId
            } else {
                current.expandedSetIds + setId
            }
            current.copy(expandedSetIds = next)
        }
    }

    fun requestApplySet(profile: VoltageSetProfile) {
        val current = _state.value
        if (!current.controlsEnabled || current.snapshot?.canSelectSet(profile.setId) != true) return
        _state.update { it.copy(pendingConfirmSet = profile) }
    }

    fun requestResetToDefault() {
        val snap = _state.value.snapshot ?: return
        val set1 = snap.pdpCdb?.sets?.firstOrNull { it.setId == 1 } ?: VoltageSetProfile(
            setId = 1,
            clus0 = ClusterSetSummary(0, 0, 0, emptyList(), 0, 0, 0, 0),
            clus1 = ClusterSetSummary(1, 0, 0, emptyList(), 0, 0, 0, 0),
        )
        requestApplySet(set1)
    }

    fun dismissApplyConfirm() {
        _state.update { it.copy(pendingConfirmSet = null) }
    }

    fun confirmApplySet() {
        val current = _state.value
        val snap = current.snapshot ?: return
        val target = current.pendingConfirmSet ?: return
        if (!current.controlsEnabled || !snap.canSelectSet(target.setId)) return
        val cpussIdx = snap.sdamCpussIndex ?: return
        val globalIdx = snap.sdamGlobalIndex ?: return
        _state.update {
            it.copy(pendingConfirmSet = null, busyAction = "正在写入 Set ${target.setId}…")
        }
        viewModelScope.launch {
            attempt {
                val result = backend.applySet(snap.bootId, target.setId, cpussIdx, globalIdx, snap.pdpCdbSha256)
                // The backend returned the configuration under the Set-write lock. Never
                // re-enable an old target from the UI cache in a second transaction.
                val cfg = result.autoRestoreConfig
                AutoRestoreReceiver.setLocalEnabled(getApplication(), cfg.enabled)
                val updatedAutoRestore = current.autoRestore?.copy(config = cfg) ?: AutoRestoreSnapshot(config = cfg)
                val syncNote = when (result.autoRestoreSync) {
                    "disabled" -> "（已同时关闭开机自动写入）"
                    "updated" -> "（开机自动写入已同步为 Set ${result.sdamCpussIndex}）"
                    "failed" -> "；未能同步开机目标，请核对开机配置。"
                    else -> ""
                }
                Triple(result, updatedAutoRestore, syncNote)
            }.onSuccess { (result, updatedAutoRestore, syncNote) ->
                val updated = snap.copy(
                    bootSet = snap.bootSet.copy(stagedThisBootIndex = result.sdamCpussIndex),
                    sdamCpussIndex = result.sdamCpussIndex,
                    sdamGlobalIndex = result.sdamGlobalIndex,
                    reg7151Hex = result.reg7151Hex,
                )
                val baseMsg = if (updated.pendingReboot) {
                    "已写入 Set ${result.sdamCpussIndex}，下次开机核对"
                } else {
                    "SDAM 已读回 Set ${result.sdamCpussIndex}"
                }
                _state.update {
                    it.copy(
                        busyAction = null,
                        snapshot = updated.copy(compatibility = CompatibilityChecker.evaluateSnapshot(updated)),
                        autoRestore = updatedAutoRestore,
                        snackbarMessage = baseMsg + syncNote,
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        busyAction = null,
                        error = err.message ?: "写入结果未确认，请刷新核对",
                    )
                }
            }
        }
    }

    fun captureStockBaseline() {
        val current = _state.value
        val snap = current.snapshot ?: return
        if (!current.controlsEnabled || !snap.canSaveStockBaseline) return
        val isRefresh = snap.baselineSource == BaselineSource.VOLTSET
        _state.update {
            it.copy(busyAction = if (isRefresh) "正在刷新 Set 1 原厂基线…" else "正在采集 Set 1 原厂基线…")
        }
        viewModelScope.launch {
            attempt { saveBaseline(snap) }.onSuccess { updated ->
                LiveTelemetryHub.scmiRows = updated.voltageDiffRows
                val verb = if (isRefresh) "已刷新" else "已保存"
                _state.update {
                    it.copy(
                        busyAction = null,
                        snapshot = updated,
                        snackbarMessage = "${verb}原厂基线（${updated.baselinePoints.orEmpty().size} 个频点）",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        busyAction = null,
                        snackbarMessage = err.message ?: "采集基线失败",
                    )
                }
            }
        }
    }

    fun exportDiagnosticZip(uri: Uri) {
        val current = _state.value
        val snap = current.snapshot ?: return
        if (current.busy) return
        _state.update { it.copy(busyAction = "正在导出诊断压缩包…") }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val appVersion = runCatching {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "未知"
            }.getOrDefault("未知")
            attempt {
                DiagnosticExporter.exportZip(app, snap, current.autoRestore, current.cprRails, appVersion, uri)
            }.onSuccess {
                _state.update { it.copy(busyAction = null, snackbarMessage = "已导出诊断压缩包") }
            }.onFailure { err ->
                _state.update {
                    it.copy(busyAction = null, snackbarMessage = err.message ?: "导出诊断压缩包失败")
                }
            }
        }
    }

    fun requestReboot() {
        val current = _state.value
        if (!current.controlsEnabled || current.snapshot?.pendingReboot != true) return
        _state.update { it.copy(showRebootConfirm = true) }
    }

    fun dismissRebootConfirm() {
        _state.update { it.copy(showRebootConfirm = false) }
    }

    fun confirmReboot() {
        val current = _state.value
        val snap = current.snapshot ?: return
        if (!current.controlsEnabled || !current.showRebootConfirm) return
        val target = snap.pendingSetIndex ?: return
        val globalIdx = snap.sdamGlobalIndex ?: return
        _state.update { it.copy(showRebootConfirm = false, busyAction = "正在请求重启…") }
        viewModelScope.launch {
            attempt {
                backend.reboot(snap.bootId, target, globalIdx)
            }.onSuccess {
                _state.update { it.copy(busyAction = null, snackbarMessage = "已请求重启") }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        busyAction = null,
                        error = err.message ?: "重启请求失败，请刷新后重试",
                    )
                }
            }
        }
    }

    fun showMessage(message: String) {
        _state.update { it.copy(snackbarMessage = message) }
    }

    fun consumeSnackbar() {
        _state.update { it.copy(snackbarMessage = null) }
    }

    override fun onCleared() {
        stopCpuStress()
        stopQptMonitor()
        super.onCleared()
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    companion object {
        private const val PREFS_NAME = "voltset_power_records"
        private const val KEY_RECORDS = "records_v1"
    }
}
