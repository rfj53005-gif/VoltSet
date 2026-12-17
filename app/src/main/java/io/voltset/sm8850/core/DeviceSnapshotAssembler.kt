package io.voltset.sm8850.core

internal object DeviceSnapshotAssembler {
    fun buildSnapshot(
        bootId: String,
        socModel: String,
        deviceModel: String,
        deviceName: String,
        slotSuffix: String,
        kernelRelease: String,
        pageSizeBytes: Int?,
        isSm8850: Boolean,
        debugfsPath: String?,
        debugfsPrivateNs: Boolean,
        adjBackend: AdjBackend,
        adjAvailable: Boolean,
        adjSetNodePresent: Boolean,
        adjError: String?,
        firstSdamIndex: Int?,
        previousTargetIndex: Int?,
        stagedThisBootIndex: Int?,
        firmwareOverrideIndex: Int?,
        sdamCpussIndex: Int?,
        sdamGlobalIndex: Int?,
        reg7151Hex: String?,
        pdpCdbPath: String?,
        pdpCdbSha256: String?,
        pdpCdb: PdpCdbData?,
        pdpCdbError: String?,
        pdpFwPath: String?,
        pdpHardwareLimits: PdpHardwareLimits?,
        pdpFwError: String?,
        cdtPath: String?,
        cdtStatus: CdtStatus,
        scmiModuleAsset: String?,
        scmiSource: ScmiDataSource,
        scmiError: String?,
        scmiPoints: List<ScmiPoint>,
        qualityReport: ScmiQualityReport?,
        baselineSource: BaselineSource,
        baselinePoints: List<ScmiPoint>?,
        systemProbe: SystemProbeInfo,
        adjDirPath: String?,
        regmapNode: String?,
    ): DeviceSnapshot {
        val derived = computeDerived(
            pdpCdb = pdpCdb,
            pdpHardwareLimits = pdpHardwareLimits,
            scmiPoints = scmiPoints,
            baselinePoints = baselinePoints,
            cdtStatus = cdtStatus,
            firstSdamIndex = firstSdamIndex,
            previousTargetIndex = previousTargetIndex,
            stagedThisBootIndex = stagedThisBootIndex,
            firmwareIndex = firmwareOverrideIndex,
        )
        val compatibility = CompatibilityChecker.evaluate(
            CompatibilityInput(
                socModel = socModel,
                isSm8850 = isSm8850,
                pageSizeBytes = pageSizeBytes,
                debugfsPath = debugfsPath,
                debugfsPrivateNs = debugfsPrivateNs,
                adjBackend = adjBackend,
                adjAvailable = adjAvailable,
                adjSetNodePresent = adjSetNodePresent,
                adjError = adjError,
                sdamCpussIndex = sdamCpussIndex,
                sdamGlobalIndex = sdamGlobalIndex,
                reg7151Hex = reg7151Hex,
                pdpCdbPath = pdpCdbPath,
                pdpCdb = pdpCdb,
                pdpCdbError = pdpCdbError,
                pdpFwPath = pdpFwPath,
                pdpHardwareLimits = pdpHardwareLimits,
                pdpFwError = pdpFwError,
                cdtStatus = cdtStatus,
                scmiModuleAsset = scmiModuleAsset,
                scmiSource = scmiSource,
                scmiError = scmiError,
                scmiPoints = scmiPoints,
                adjDirPath = adjDirPath,
                regmapNode = regmapNode,
            ),
        )
        return DeviceSnapshot(
            bootId = bootId,
            socModel = socModel,
            deviceModel = deviceModel,
            deviceName = deviceName,
            slotSuffix = slotSuffix,
            kernelRelease = kernelRelease,
            pageSizeBytes = pageSizeBytes,
            isSm8850 = isSm8850,
            debugfsPath = debugfsPath,
            debugfsPrivateNs = debugfsPrivateNs,
            adjBackend = adjBackend,
            adjAvailable = adjAvailable,
            adjSetNodePresent = adjSetNodePresent,
            adjError = adjError,
            bootSet = derived.bootSet,
            sdamCpussIndex = sdamCpussIndex,
            sdamGlobalIndex = sdamGlobalIndex,
            reg7151Hex = reg7151Hex,
            pdpCdbPath = pdpCdbPath,
            pdpCdbSha256 = pdpCdbSha256,
            pdpCdb = pdpCdb,
            pdpCdbError = pdpCdbError,
            pdpFwPath = pdpFwPath,
            pdpHardwareLimits = pdpHardwareLimits,
            pdpFwError = pdpFwError,
            cdtPath = cdtPath,
            cdtStatus = cdtStatus,
            scmiModuleAsset = scmiModuleAsset,
            scmiSource = scmiSource,
            scmiError = scmiError,
            scmiPoints = scmiPoints,
            qualityReport = qualityReport,
            baselineSource = baselineSource,
            baselinePoints = baselinePoints,
            voltageDiffRows = derived.diffRows,
            setEstimates = derived.setEstimates,
            systemProbe = systemProbe,
            compatibility = compatibility,
        )
    }

    fun withUpdatedBaseline(
        snapshot: DeviceSnapshot,
        baselinePoints: List<ScmiPoint>,
        baselineSource: BaselineSource = BaselineSource.VOLTSET,
    ): DeviceSnapshot {
        check(baselinePoints.any { it.domain == 0 } && baselinePoints.any { it.domain == 1 }) {
            "原厂基线缺少完整的 CPU 集群数据"
        }
        val derived = computeDerived(
            pdpCdb = snapshot.pdpCdb,
            pdpHardwareLimits = snapshot.pdpHardwareLimits,
            scmiPoints = snapshot.scmiPoints,
            baselinePoints = baselinePoints,
            cdtStatus = snapshot.cdtStatus,
            firstSdamIndex = snapshot.bootSet.firstSdamIndex,
            previousTargetIndex = snapshot.bootSet.previousTargetIndex,
            stagedThisBootIndex = snapshot.bootSet.stagedThisBootIndex,
            firmwareIndex = snapshot.bootSet.firmwareIndex,
        )
        val updated = snapshot.copy(
            bootSet = derived.bootSet,
            baselineSource = baselineSource,
            baselinePoints = baselinePoints,
            voltageDiffRows = derived.diffRows,
            setEstimates = derived.setEstimates,
        )
        return updated.copy(compatibility = CompatibilityChecker.evaluateSnapshot(updated))
    }

    private data class DerivedAnalysis(
        val bootSet: BootSetStatus,
        val setEstimates: Map<Int, SetDeviceEstimate>,
        val diffRows: List<VoltageDiffRow>,
    )

    private fun computeDerived(
        pdpCdb: PdpCdbData?,
        pdpHardwareLimits: PdpHardwareLimits?,
        scmiPoints: List<ScmiPoint>,
        baselinePoints: List<ScmiPoint>?,
        cdtStatus: CdtStatus,
        firstSdamIndex: Int?,
        previousTargetIndex: Int?,
        stagedThisBootIndex: Int?,
        firmwareIndex: Int?,
    ): DerivedAnalysis {
        val sets = pdpCdb?.sets.orEmpty()
        val setEstimates = VoltageSetEstimator.estimateAll(
            sets = sets,
            baselinePoints = baselinePoints,
            limits = pdpHardwareLimits,
        )
        val scmiHints = listOfNotNull(
            previousTargetIndex,
            firstSdamIndex?.let { if (it == 0) 1 else it.takeIf { idx -> idx in 1..7 } },
        ).distinct()
        val scmiInference = VoltageSetEstimator.inferRunningSetDetailed(
            sets = sets,
            scmiPoints = scmiPoints,
            baselinePoints = baselinePoints,
            setEstimates = setEstimates,
            cdtStatus = cdtStatus,
            preferredHintSetIds = scmiHints,
        )
        val bootSet = BootSetStatus(
            firstSdamIndex = firstSdamIndex,
            previousTargetIndex = previousTargetIndex,
            stagedThisBootIndex = stagedThisBootIndex,
            firmwareIndex = firmwareIndex,
            scmiInferredIndex = scmiInference.setId,
            scmiInferenceSummary = scmiInference.summary,
            scmiAmbiguousAcrossDriftModels = scmiInference.ambiguousAcrossDriftModels,
            scmiUsedHint = scmiInference.usedHint,
        )
        val activeSet = bootSet.runningIndex?.let { id -> sets.firstOrNull { it.setId == id } }
        val diffRows = ScmiPlanParser.diff(scmiPoints, baselinePoints, activeSet)
        return DerivedAnalysis(bootSet = bootSet, setEstimates = setEstimates, diffRows = diffRows)
    }
}
