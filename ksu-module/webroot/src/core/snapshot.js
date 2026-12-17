  // ---- Snapshot Builder ----
  function parseIntInRange(raw, min, max) {
    if (raw === undefined || raw === null) return null;
    const n = Number.parseInt(String(raw).trim(), 10);
    return Number.isFinite(n) && n >= min && n <= max ? n : null;
  }

  async function buildDeviceSnapshot(output) {
    const reply = parseBackendOutput(output);
    const kv = reply.values;
    const bootId = kv.BOOT_ID;
    if (!bootId) throw new Error('后端未返回启动 ID');
    const socModel = kv.SOC_MODEL || 'unknown';
    const deviceModel = kv.DEVICE_MODEL || 'unknown';
    const deviceName = kv.DEVICE_NAME || 'unknown';
    const slotSuffix = kv.SLOT || '';
    const kernelRelease = kv.KERNEL || 'unknown';
    const pageSizeBytes = kv.PAGE_SIZE ? Number.parseInt(kv.PAGE_SIZE, 10) || null : null;
    const scmiModuleAsset = cleanScalar(kv.SCMI_MODULE_ASSET);
    const isSm8850 = socModel.toUpperCase().startsWith('SM8850');

    const adjBackend = kv.ADJ_BACKEND === 'debugfs' ? 'DEBUGFS' : kv.ADJ_BACKEND === 'nvmem' ? 'NVMEM' : 'NONE';
    const adjAvailable = kv.ADJ_AVAILABLE === '1';
    const adjSetNodePresent = kv.ADJ_SET_NODE === '1';
    const debugfsPath = cleanScalar(kv.DEBUGFS);
    const debugfsPrivateNs = kv.DEBUGFS_PRIVATE_NS === '1';
    const adjDirPath = cleanScalar(kv.ADJ_DIR);
    const regmapNode = cleanScalar(kv.REGMAP_NODE);
    const adjError = kv.ADJ_ERROR || null;
    const sdamCpussIndex = parseIntInRange(kv.SDAM_CPUSS_IDX, 0, 7);
    const sdamGlobalIndex = parseIntInRange(kv.SDAM_GLOBAL_IDX, 0, 7);
    const reg7151Hex = kv.REG_7151 && kv.REG_7151 !== 'unavailable' ? kv.REG_7151 : null;
    const pdpCdbPath = cleanScalar(kv.PDP_CDB_PATH);
    const pdpCdbSha256 = parsePdpCdbFingerprint(kv.PDP_CDB_SHA256);

    let pdpCdb = null;
    let pdpCdbError = kv.PDP_CDB_ERROR || null;
    if (reply.blocks.PDP_CDB_GZB64 || reply.blocks.PDP_CDB_B64) {
      try {
        const bytes = await decodeBlockBytes(reply.blocks, 'PDP_CDB_GZB64', 'PDP_CDB_B64');
        pdpCdb = parsePdpCdb(bytes);
      } catch (err) {
        pdpCdbError = err.message || 'pdp_cdb 解析失败';
      }
    } else if (kv.PDP_CDB_PATH === 'none' && !pdpCdbError) {
      pdpCdbError = '未找到 pdp_cdb 分区';
    }

    const cdtBytes = reply.blocks.CDT_B64 ? base64ToBytes(reply.blocks.CDT_B64) : null;
    const cdtStatus = inspectCdt(cdtBytes);

    const firstSdamIndex = parseIntInRange(kv.FIRST_SDAM_IDX, 0, 7);
    const previousTargetIndex = parseIntInRange(kv.PREVIOUS_TARGET_IDX, 1, 7);
    const stagedThisBootIndex = parseIntInRange(kv.STAGED_THIS_BOOT_IDX, 1, 7);
    const firmwareIndex = pdpCdb && pdpCdb.overrideSetId >= 1 && pdpCdb.overrideSetId <= 7 ? pdpCdb.overrideSetId : null;

    const initialPoints = reply.blocks.SCMI ? parseScmiCsv(reply.blocks.SCMI, isSm8850) : [];
    const qualityReport = reply.blocks.SCMI_RECHECK
      ? evaluateQualityReport(initialPoints, parseScmiCsv(reply.blocks.SCMI_RECHECK, isSm8850))
      : null;
    const scmiPoints = qualityReport ? qualityReport.points : initialPoints;
    const scmiSource =
      kv.SCMI_SOURCE === 'energy_model' ? 'ENERGY_MODEL' : kv.SCMI_SOURCE === 'module' ? 'KERNEL_MODULE' : 'NONE';
    let scmiError = null;
    if (kv.SCMI_STATUS !== 'ok') scmiError = cleanScalar(kv.SCMI_ERROR) || '读取 SCMI 失败';
    else if (!scmiPoints.length) scmiError = 'SCMI 快照没有可解析的 CPU 频点';

    const baselineRaw = reply.blocks.BASELINE
      ? parseScmiCsv(reply.blocks.BASELINE, isSm8850, qualityReport ? qualityReport.coefficients : {})
      : [];
    const baselinePoints = baselineRaw.length ? baselineRaw : null;
    const baselineSource = !baselinePoints
      ? 'NONE'
      : kv.BASELINE_SOURCE === 'voltset'
      ? 'VOLTSET'
      : kv.BASELINE_SOURCE === 'suntuner'
      ? 'SUNTUNER'
      : 'NONE';

    const pdpFwPath = cleanScalar(kv.PDP_FW_PATH);
    let pdpFwError = kv.PDP_FW_ERROR || null;
    let pdpHardwareLimits = null;
    if (reply.blocks.PDP_FW_GZB64 || reply.blocks.PDP_FW_B64) {
      try {
        const bytes = await decodeBlockBytes(reply.blocks, 'PDP_FW_GZB64', 'PDP_FW_B64');
        const tables = parsePdpFirmware(bytes);
        const matched = matchDeviceLimits(tables, baselinePoints, scmiPoints);
        pdpHardwareLimits = matched;
        if (!matched.isComplete && !pdpFwError) {
          if ((!baselinePoints || !baselinePoints.length) && !scmiPoints.length) {
            pdpFwError = '缺少 SCMI 频点列表，无法匹配对应体质档位的 pdp 硬件限位表';
          } else if (!matched.clus0 && !matched.clus1) {
            pdpFwError = `未能在 pdp（${tables.length} 张表）中唯一匹配到双簇频点对应的硬件限位`;
          } else if (!matched.clus0) {
            pdpFwError = '未能在 pdp 中唯一匹配到小核 PDP0 硬件限位';
          } else {
            pdpFwError = '未能在 pdp 中唯一匹配到大核 PDP1 硬件限位';
          }
        }
      } catch (err) {
        pdpFwError = err.message || 'pdp 固件表解析失败';
      }
    } else if (kv.PDP_FW_PATH === 'none' && !pdpFwError) {
      pdpFwError = '未找到 pdp 分区';
    }

    const { setEstimates, bootSet, voltageDiffRows } = computeSnapshotDerived({
      sets: pdpCdb ? pdpCdb.sets : [],
      pdpHardwareLimits,
      scmiPoints,
      baselinePoints,
      cdtStatus,
      firstSdamIndex,
      previousTargetIndex,
      stagedThisBootIndex,
      firmwareIndex,
    });
    const systemProbe = parseSystemProbe(reply.blocks.PROBE, adjDirPath, regmapNode);

    const compatibility = evaluateCompatibility({
      socModel,
      isSm8850,
      pageSizeBytes,
      debugfsPath,
      debugfsPrivateNs,
      adjBackend,
      adjAvailable,
      adjSetNodePresent,
      adjError,
      sdamCpussIndex: Number.isFinite(sdamCpussIndex) ? sdamCpussIndex : null,
      sdamGlobalIndex: Number.isFinite(sdamGlobalIndex) ? sdamGlobalIndex : null,
      reg7151Hex,
      pdpCdbPath,
      pdpCdb,
      pdpCdbError,
      pdpFwPath,
      pdpHardwareLimits,
      pdpFwError,
      cdtStatus,
      scmiModuleAsset,
      scmiSource,
      scmiError,
      scmiPoints,
      adjDirPath,
      regmapNode,
    });

    const snapshot = {
      bootId,
      socModel,
      deviceModel,
      deviceName,
      slotSuffix,
      kernelRelease,
      pageSizeBytes,
      isSm8850,
      debugfsPath,
      debugfsPrivateNs,
      adjBackend,
      adjAvailable,
      adjSetNodePresent,
      adjError,
      bootSet,
      bootCpussIndex: bootSet.runningIndex,
      sdamCpussIndex: Number.isFinite(sdamCpussIndex) ? sdamCpussIndex : null,
      sdamGlobalIndex: Number.isFinite(sdamGlobalIndex) ? sdamGlobalIndex : null,
      reg7151Hex,
      pdpCdbPath,
      pdpCdbSha256,
      pdpCdb,
      pdpCdbError,
      pdpFwPath,
      pdpHardwareLimits,
      pdpFwError,
      cdtPath: cleanScalar(kv.CDT_PATH),
      cdtStatus,
      scmiModuleAsset,
      scmiSource,
      scmiError,
      scmiPoints,
      qualityReport,
      baselineSource,
      baselinePoints,
      voltageDiffRows,
      setEstimates,
      systemProbe,
      compatibility,
    };

    return enrichSnapshotHelpers(snapshot);
  }

  function computeSnapshotDerived({
    sets,
    pdpHardwareLimits,
    scmiPoints,
    baselinePoints,
    cdtStatus,
    firstSdamIndex,
    previousTargetIndex,
    stagedThisBootIndex,
    firmwareIndex,
  }) {
    const safeSets = Array.isArray(sets) ? sets : [];
    const setEstimates = estimateAllSets(safeSets, baselinePoints, pdpHardwareLimits);
    const firstSdamHint = firstSdamIndex === 0 ? 1 : firstSdamIndex >= 1 && firstSdamIndex <= 7 ? firstSdamIndex : null;
    const scmiHints = Array.from(
      new Set([previousTargetIndex, firstSdamHint].filter((x) => x !== null && x !== undefined))
    );
    const scmiInference = inferRunningSetDetailed(
      safeSets,
      scmiPoints,
      baselinePoints,
      setEstimates,
      cdtStatus,
      scmiHints
    );
    const bootSet = computeBootSetStatus({
      firstSdamIndex,
      previousTargetIndex,
      stagedThisBootIndex,
      firmwareIndex,
      scmiInferredIndex: scmiInference.setId,
      scmiInferenceSummary: scmiInference.summary,
      scmiAmbiguousAcrossDriftModels: Boolean(scmiInference.ambiguousAcrossDriftModels),
      scmiUsedHint: Boolean(scmiInference.usedHint),
    });
    const activeBootSet =
      bootSet.runningIndex !== null
        ? safeSets.find((s) => s.setId === bootSet.runningIndex) || null
        : null;
    const voltageDiffRows = diffScmi(scmiPoints, baselinePoints, activeBootSet);
    return { setEstimates, bootSet, voltageDiffRows };
  }

  function applyBaselineToSnapshot(snap, csv, baselineSource = 'VOLTSET') {
    const coeff = snap.qualityReport ? snap.qualityReport.coefficients : {};
    const points = parseScmiCsv(csv, snap.isSm8850, coeff);
    if (!points.some((p) => p.domain === 0) || !points.some((p) => p.domain === 1)) {
      throw new Error('原厂基线缺少完整的 CPU 集群数据');
    }
    const { setEstimates, bootSet, voltageDiffRows } = computeSnapshotDerived({
      sets: snap.pdpCdb ? snap.pdpCdb.sets : [],
      pdpHardwareLimits: snap.pdpHardwareLimits,
      scmiPoints: snap.scmiPoints,
      baselinePoints: points,
      cdtStatus: snap.cdtStatus,
      firstSdamIndex: snap.bootSet.firstSdamIndex,
      previousTargetIndex: snap.bootSet.previousTargetIndex,
      stagedThisBootIndex: snap.bootSet.stagedThisBootIndex,
      firmwareIndex: snap.bootSet.firmwareIndex,
    });
    const updated = {
      ...snap,
      bootSet,
      baselineSource,
      baselinePoints: points,
      voltageDiffRows,
      setEstimates,
    };
    updated.compatibility = evaluateCompatibility({
      ...updated,
      adjDirPath: snap.systemProbe ? snap.systemProbe.adjDirPath : null,
      regmapNode: snap.systemProbe ? snap.systemProbe.regmapNode : null,
    });
    return enrichSnapshotHelpers(updated);
  }

  function enrichSnapshotHelpers(snapshot) {
    const sdamIdx = snapshot.sdamCpussIndex;
    const inferredSet = snapshot.bootSet.scmiInferredIndex;
    const scmiDisagreesWithStock = snapshot.bootSet.firmwareIndex === null &&
      Number.isInteger(inferredSet) && inferredSet >= 2 && inferredSet <= 7;
    const needsStockRestage = sdamIdx === 1 && snapshot.bootSet.stagedThisBootIndex !== 1 && scmiDisagreesWithStock;
    const sdamResetAfterBoot =
      typeof snapshot.bootSet.isSdamResetAfterBoot === 'function'
        ? snapshot.bootSet.isSdamResetAfterBoot(sdamIdx)
        : false;
    const pdpCdb = snapshot.pdpCdb;
    snapshot.bootCpussIndex = snapshot.bootSet.runningIndex;
    const activeBootSet =
      snapshot.bootCpussIndex !== null && pdpCdb
        ? pdpCdb.sets.find((s) => s.setId === snapshot.bootCpussIndex) || null
        : null;
    const sdamTargetSet =
      sdamIdx !== null && pdpCdb ? pdpCdb.sets.find((s) => s.setId === sdamIdx) || null : null;
    const canWriteOverrides = snapshot.adjAvailable && snapshot.adjSetNodePresent;
    const overrideLockedByFirmware = Boolean(pdpCdb && pdpCdb.overrideSetId !== null && pdpCdb.overrideSetId !== 0);
    const canSaveStockBaseline =
      snapshot.bootCpussIndex === 1 && !scmiDisagreesWithStock && !snapshot.bootSet.scmiAmbiguousAcrossDriftModels &&
      (snapshot.bootSet.firstSdamIndex === 1 || snapshot.bootSet.stockResetToZeroAfterSet1) &&
      !snapshot.bootSet.rebootReadbackMismatch &&
      !snapshot.cdtStatus.key7Enabled &&
      (snapshot.cdtStatus.state === 'EMPTY' || snapshot.cdtStatus.state === 'STOCK') &&
      (!pdpCdb || pdpCdb.overrideSetId === null || pdpCdb.overrideSetId === 0 || pdpCdb.overrideSetId === 1) &&
      snapshot.scmiPoints.length > 0;

    const pendingSetIndex = !overrideLockedByFirmware && sdamIdx === 1 &&
      snapshot.bootSet.stagedThisBootIndex === 1 && scmiDisagreesWithStock
      ? 1 : snapshot.bootSet.pendingIndex(sdamIdx);
    snapshot.pendingSetIndex = pendingSetIndex;
    snapshot.scmiDisagreesWithStock = scmiDisagreesWithStock;
    snapshot.needsStockRestage = needsStockRestage;
    snapshot.pendingReboot = pendingSetIndex !== null;
    snapshot.sdamResetAfterBoot = sdamResetAfterBoot;
    snapshot.activeBootSet = activeBootSet;
    snapshot.sdamTargetSet = sdamTargetSet;
    snapshot.canWriteOverrides = canWriteOverrides;
    snapshot.overrideLockedByFirmware = overrideLockedByFirmware;
    snapshot.canSaveStockBaseline = canSaveStockBaseline;
    snapshot.canSelectSet = function (setId) {
      return (
        Number.isInteger(setId) && setId >= 1 && setId <= 7 &&
        canWriteOverrides &&
        snapshot.sdamCpussIndex !== null &&
        snapshot.sdamGlobalIndex !== null &&
        !overrideLockedByFirmware &&
        (setId !== snapshot.sdamCpussIndex || (setId === 1 && needsStockRestage)) &&
        (setId === 1 ||
          (snapshot.compatibility.level !== 'UNSUPPORTED' &&
            Boolean(pdpCdb && pdpCdb.sets.some((s) => s.setId === setId))))
      );
    };
    return snapshot;
  }

  function formatSignedMv(mv) {
    if (mv > 0) return `+${mv} mV`;
    if (mv < 0) return `${mv} mV`;
    return '0 mV';
  }

  function formatRange(minMv, maxMv) {
    if (minMv === maxMv) return formatSignedMv(minMv);
    const minStr = minMv > 0 ? `+${minMv}` : String(minMv);
    return `${minStr} ~ ${formatSignedMv(maxMv)}`;
  }

  function formatFreqMhz(freqKhz) {
    const whole = Math.trunc(freqKhz / 1000);
    const tenths = Math.trunc((freqKhz % 1000) / 100);
    return tenths === 0 ? `${whole} MHz` : `${whole}.${tenths} MHz`;
  }

  function parsePdpCdbFingerprint(raw) {
    return typeof raw === 'string' && /^[0-9a-f]{64}$/.test(raw) ? raw : null;
  }

  function parseAutoRestoreConfig(raw) {
    const { values } = parseBackendOutput(raw);
    const targetSet = /^[2-7]$/.test(values.target_set || '') ? Number(values.target_set) : null;
    const enabled = values.enabled === '1' && targetSet !== null;
    return {
      enabled,
      targetSet,
      pdpCdbSha256: parsePdpCdbFingerprint(values.pdp_cdb_sha256),
      allowCdtKey7: enabled && values.allow_cdt_key7 === '1',
    };
  }

  function parseAutoRestoreStatus(raw) {
    if (!raw || !String(raw).trim()) return null;
    const kv = Object.create(null);
    for (const line of String(raw).split(/\r?\n/)) {
      const eq = line.indexOf('=');
      if (eq > 0) kv[line.slice(0, eq).trim()] = line.slice(eq + 1).trim();
    }
    if (!kv.action && !kv.detail) return null;
    return {
      bootId: kv.boot_id || null,
      time: kv.time || null,
      action: kv.action || null,
      targetSet: parseIntInRange(kv.target_set, 1, 7),
      observedSet: parseIntInRange(kv.observed_set, 0, 7),
      detail: kv.detail || null,
    };
  }
