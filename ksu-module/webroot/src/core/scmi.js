  // ---- SCMI ----
  function powerCoefficient(domain, isSm8850) {
    if (domain === 0) return 100;
    if (domain === 1) return isSm8850 ? 150 : 136;
    throw new Error(`不支持的 SCMI domain: ${domain}`);
  }

  function estimateVoltage(powerUw, freqKhz, coefficient) {
    return Math.sqrt((powerUw * 1000000000.0) / (coefficient * freqKhz));
  }

  function powerForVoltage(freqKhz, voltageMv, coefficient) {
    return Math.floor((coefficient * freqKhz * voltageMv * voltageMv) / 1000000000);
  }

  function parseScmiCsv(csv, isSm8850, coefficients = {}) {
    const byKey = new Map();
    for (const rawLine of String(csv || '').split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line || line.startsWith('#') || line.startsWith('domain,')) continue;
      const cols = line.split(',');
      if (cols.length < 7) continue;
      const domain = Number.parseInt(cols[0].trim(), 10);
      if (domain !== 0 && domain !== 1) continue;
      const powerUw = Number.parseInt(cols[3].trim(), 10);
      const freqKhz = Number.parseInt(cols[5].trim(), 10);
      const levelIndex = Number.parseInt(cols[6].trim(), 10);
      if (!Number.isFinite(freqKhz) || !Number.isFinite(powerUw) || !Number.isFinite(levelIndex) || freqKhz <= 0 || powerUw <= 0) {
        continue;
      }
      const verified = coefficients[domain];
      const coeff = verified !== undefined ? verified : powerCoefficient(domain, isSm8850);
      const rawMv = estimateVoltage(powerUw, freqKhz, coeff);
      const step = verified !== undefined ? 1 : 4;
      const roundedMv = Math.round(rawMv / step) * step;
      byKey.set(`${domain}:${freqKhz}`, {
        domain,
        levelIndex,
        freqKhz,
        powerUw,
        voltageMv: roundedMv,
        exactFormulaMatch: powerForVoltage(freqKhz, roundedMv, coeff) === powerUw,
      });
    }
    return Array.from(byKey.values()).sort((a, b) => a.domain - b.domain || a.freqKhz - b.freqKhz);
  }

  function uniqueVoltage(row, coefficient) {
    if (row.freqKhz < 1 || row.powerUw < 1 || row.powerUw > 0xffffffff) return null;
    const estimate = Math.round(estimateVoltage(row.powerUw, row.freqKhz, coefficient));
    if (estimate < 299 || estimate > 1301) return null;
    const matches = [];
    for (let mv = estimate - 2; mv <= estimate + 2; mv++) {
      if (powerForVoltage(row.freqKhz, mv, coefficient) === row.powerUw) matches.push(mv);
    }
    if (matches.length !== 1) return null;
    const v = matches[0];
    return v >= 300 && v <= 1300 ? v : null;
  }

  function solveClusterQuality(rows, domain) {
    const candidates = [];
    for (let coeff = 80; coeff <= 200; coeff++) {
      const voltages = [];
      let ok = true;
      for (const r of rows) {
        const v = uniqueVoltage(r, coeff);
        if (v === null) {
          ok = false;
          break;
        }
        voltages.push(v);
      }
      if (!ok) continue;
      let monotonic = true;
      for (let i = 1; i < voltages.length; i++) {
        if (voltages[i - 1] > voltages[i]) {
          monotonic = false;
          break;
        }
      }
      if (monotonic) candidates.push({ coefficient: coeff, voltages });
    }
    const aligned = candidates.filter((c) => c.voltages.every((v) => v % 4 === 0));
    const preferred = aligned.length ? aligned : candidates;
    if (preferred.length === 1) return preferred[0];
    const smCoeff = powerCoefficient(domain, true);
    return preferred.find((c) => c.coefficient === smCoeff) || null;
  }

  function scmiPointsEqual(a, b) {
    if (a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) {
      if (
        a[i].domain !== b[i].domain ||
        a[i].levelIndex !== b[i].levelIndex ||
        a[i].freqKhz !== b[i].freqKhz ||
        a[i].powerUw !== b[i].powerUw ||
        a[i].voltageMv !== b[i].voltageMv ||
        a[i].exactFormulaMatch !== b[i].exactFormulaMatch
      ) {
        return false;
      }
    }
    return true;
  }

  function evaluateQualityReport(first, second) {
    if (!first.length || !scmiPointsEqual(first, second)) return null;
    const clusters = [];
    const points = [];
    const coefficients = {};
    for (const domain of [0, 1]) {
      const rows = first.filter((r) => r.domain === domain);
      if (rows.length < 2) return null;
      const sortedIdx = rows.map((r) => r.levelIndex).sort((a, b) => a - b);
      for (let i = 0; i < sortedIdx.length; i++) {
        if (sortedIdx[i] !== i) return null;
      }
      const solved = solveClusterQuality(rows, domain);
      if (!solved) return null;
      const { coefficient, voltages } = solved;
      let sum = 0;
      for (let i = 0; i < voltages.length; i++) {
        sum += (1100 - voltages[i]) * (i === voltages.length - 1 ? 95 : 5);
      }
      const score = Math.trunc(sum / voltages.length);
      clusters.push({ domain, coefficient, score });
      coefficients[domain] = coefficient;
      for (let i = 0; i < rows.length; i++) {
        points.push({ ...rows[i], voltageMv: voltages[i], exactFormulaMatch: true });
      }
    }
    const score = Math.trunc(clusters.reduce((acc, c) => acc + c.score, 0) / clusters.length);
    return { clusters, points, score, coefficients };
  }

  function diffScmi(current, baseline, activeSet) {
    const baselineByKey = new Map();
    if (baseline) {
      for (const p of baseline) baselineByKey.set(`${p.domain}:${p.freqKhz}`, p);
    }
    return current.map((point) => {
      const base = baselineByKey.get(`${point.domain}:${point.freqKhz}`) || null;
      const deltaMv =
        base && point.exactFormulaMatch && base.exactFormulaMatch ? point.voltageMv - base.voltageMv : null;
      return {
        domain: point.domain,
        freqKhz: point.freqKhz,
        currentMv: point.voltageMv,
        baselineMv: base ? base.voltageMv : null,
        deltaMv,
        expectedCdbCxMv: activeSet
          ? activeSet.predictedCxOffsetForBin(point.domain, point.freqKhz, point.levelIndex)
          : null,
      };
    });
  }

  function summarizeByCluster(rows, domain) {
    const filtered = rows.filter((r) => r.domain === domain);
    const deltas = filtered.map((r) => r.deltaMv).filter((d) => d !== null && d !== undefined);
    return summarizeDeltas(domain, filtered.length, deltas);
  }

  function summarizeDeltas(domain, totalBins, deltas) {
    return {
      domain,
      totalBins,
      loweredBins: deltas.filter((d) => d < 0).length,
      unchangedBins: deltas.filter((d) => d === 0).length,
      raisedBins: deltas.filter((d) => d > 0).length,
      minDeltaMv: deltas.length ? Math.min(...deltas) : null,
      maxDeltaMv: deltas.length ? Math.max(...deltas) : null,
    };
  }

  // ---- VoltageSetEstimator ----
  function compareClusterEstimates(target, running) {
    if (!target || !running || target.domain !== running.domain) return null;
    const runningByFreq = new Map(running.bins.map((b) => [b.freqKhz, b]));
    const deltas = [];
    for (const bin of target.bins) {
      const ref = runningByFreq.get(bin.freqKhz);
      if (ref && ref.baselineMv === bin.baselineMv) deltas.push(bin.estimatedMv - ref.estimatedMv);
    }
    return deltas.length ? summarizeDeltas(target.domain, deltas.length, deltas) : null;
  }

  function prepareClusterBaseline(points, limits) {
    if (!limits) return [];
    const sorted = points.filter((p) => p.domain === limits.domain).sort((a, b) => a.freqKhz - b.freqKhz);
    const stock = [];
    for (const point of sorted) {
      const lim = limits.limitsByFreqKhz.get(point.freqKhz);
      if (!point.exactFormulaMatch || !lim) return [];
      stock.push({ point, lim });
    }
    return stock;
  }

  function estimateCluster(summary, stock) {
    if (!stock.length) return null;
    let prevMv = 0;
    let hasRoundingVariance = false;
    let floorClampedBins = 0;
    let monotonicityClampedBins = 0;
    let ceilingRiskBins = 0;
    let loweredBins = 0;
    const bins = [];
    for (const { point, lim } of stock) {
      const offset = summary.predictedCxOffsetForBin(point.freqKhz, point.levelIndex);
      if (offset % 4 !== 0) hasRoundingVariance = true;
      const atStockCeiling = point.voltageMv >= lim.cxCeilMv && offset < 0;
      if (atStockCeiling) ceilingRiskBins++;
      const raw = point.voltageMv + offset;
      const clampedByFloor = raw < lim.cxFloorMv;
      if (clampedByFloor) floorClampedBins++;
      const clamped = Math.min(Math.max(raw, lim.cxFloorMv), lim.cxCeilMv);
      const rem = clamped & 3;
      const aligned = rem !== 0 ? clamped + 4 - rem : clamped;
      const clampedByMonotonicity = prevMv > 0 && aligned < prevMv;
      if (clampedByMonotonicity) monotonicityClampedBins++;
      const finalMv = clampedByMonotonicity ? prevMv : aligned;
      prevMv = finalMv;
      const delta = finalMv - point.voltageMv;
      if (delta < 0) loweredBins++;
      bins.push({
        freqKhz: point.freqKhz,
        baselineMv: point.voltageMv,
        estimatedMv: finalMv,
        deltaMv: delta,
        cdbOffsetMv: offset,
        floorMv: lim.cxFloorMv,
        ceilMv: lim.cxCeilMv,
        clampedByFloor,
        clampedByMonotonicity,
        atStockCeiling,
      });
    }
    return {
      domain: summary.cluster,
      totalBins: bins.length,
      loweredBins,
      minDeltaMv: Math.min(...bins.map((b) => b.deltaMv)),
      maxDeltaMv: Math.max(...bins.map((b) => b.deltaMv)),
      floorClampedBins,
      monotonicityClampedBins,
      ceilingRiskBins,
      hasRoundingVariance,
      bins,
    };
  }

  function estimateAllSets(sets, baselinePoints, limits) {
    if (!baselinePoints || !baselinePoints.length || !limits || !sets.length) return {};
    const stock0 = prepareClusterBaseline(baselinePoints, limits.clus0);
    const stock1 = prepareClusterBaseline(baselinePoints, limits.clus1);
    const out = {};
    for (const set of sets) {
      const est0 = estimateCluster(set.clus0, stock0);
      const est1 = estimateCluster(set.clus1, stock1);
      if (est0 || est1) {
        out[set.setId] = { setId: set.setId, clus0: est0, clus1: est1 };
      }
    }
    return out;
  }

  function inferRunningSetFromScmi(sets, scmiPoints, baselinePoints, setEstimates, cdtStatus, preferredHintSetIds = []) {
    return inferRunningSetDetailed(sets, scmiPoints, baselinePoints, setEstimates, cdtStatus, preferredHintSetIds).setId;
  }

  function inferRunningSetDetailed(sets, scmiPoints, baselinePoints, setEstimates, cdtStatus, preferredHintSetIds = []) {
    if (!cdtStatus) return { setId: null, summary: '已跳过(CDT 状态未确认)' };
    if (cdtStatus.key7Enabled) return { setId: null, summary: '已跳过(CDT Key 7 已开启)' };
    if (cdtStatus.state !== 'EMPTY' && cdtStatus.state !== 'STOCK') {
      return { setId: null, summary: '已跳过(CDT 状态未确认)' };
    }
    if (!baselinePoints || !baselinePoints.length) return { setId: null, summary: '无原厂基线' };
    if (!scmiPoints || !scmiPoints.length) return { setId: null, summary: '无 SCMI 数据' };
    if (!sets || !sets.length) return { setId: null, summary: '无 pdp_cdb 档位表' };

    const baseByKey = new Map();
    for (const p of baselinePoints) {
      if (p.exactFormulaMatch) baseByKey.set(`${p.domain}:${p.freqKhz}`, p);
    }
    const comparableLive = scmiPoints.filter((p) => p.exactFormulaMatch && baseByKey.has(`${p.domain}:${p.freqKhz}`));
    if (comparableLive.length < 8) {
      return { setId: null, summary: `可比频点不足(${comparableLive.length}<8)` };
    }

    const prepared = [];
    for (const profile of sets) {
      if (!Number.isInteger(profile.setId) || profile.setId < 1 || profile.setId > 7) continue;
      const est = setEstimates ? setEstimates[profile.setId] : null;
      const estByKey = new Map();
      if (est) {
        if (est.clus0 && est.clus0.bins) for (const b of est.clus0.bins) estByKey.set(`0:${b.freqKhz}`, b.estimatedMv);
        if (est.clus1 && est.clus1.bins) for (const b of est.clus1.bins) estByKey.set(`1:${b.freqKhz}`, b.estimatedMv);
      }
      const useLimits = estByKey.size > 0 && comparableLive.every((p) => estByKey.has(`${p.domain}:${p.freqKhz}`));

      const residuals = [];
      for (const point of comparableLive) {
        const key = `${point.domain}:${point.freqKhz}`;
        let pred;
        if (useLimits) {
          pred = estByKey.get(key);
        } else {
          const base = baseByKey.get(key);
          const offset = profile.predictedCxOffsetForBin(point.domain, point.freqKhz, point.levelIndex);
          if (offset === null || offset === undefined) continue;
          const raw = base.voltageMv + offset;
          const rem = raw & 3;
          pred = rem !== 0 ? raw + 4 - rem : raw;
        }
        residuals.push({ domain: point.domain, residualMv: point.voltageMv - pred });
      }
      if (residuals.length >= 8) {
        prepared.push({ profile, useLimits, residuals });
      }
    }
    if (!prepared.length) return { setId: null, summary: '无可比档位' };

    function fmtErr(v) {
      return v.toFixed(1);
    }

    function resolveContenders(accepted, pass2) {
      if (!accepted.length) return null;
      accepted.sort((a, b) => a.meanErr - b.meanErr || a.driftPenalty - b.driftPenalty || a.maxErr - b.maxErr || a.setId - b.setId);
      const best = accepted[0];
      const contenders = accepted.filter((c) => c.meanErr <= best.meanErr + 0.5);
      const errStr = fmtErr(best.meanErr);
      const prefix = pass2 ? `Pass2漂移${best.driftLabel}` : 'Pass1';
      if (contenders.length === 1) {
        return { setId: best.setId, summary: `${prefix}(err=${errStr}mV)` };
      }
      const ids = contenders.map((c) => c.setId).join('/');
      if (contenders.every((c) => c.isNoOp)) {
        return { setId: null, summary: `${prefix}无偏移候选无法区分(候选${ids}, err=${errStr}mV)` };
      }
      for (const hint of preferredHintSetIds || []) {
        if (contenders.some((c) => c.setId === hint)) {
          return { setId: hint, usedHint: true, summary: `${prefix}提示消歧(候选${ids}, err=${errStr}mV)` };
        }
      }
      const tiePrefix = pass2 ? 'Pass2平票' : '平票无法区分';
      return { setId: null, summary: `${tiePrefix}(候选${ids}, err=${errStr}mV)` };
    }

    // Pass 1: collect candidates that fit without a boot-time drift.
    const pass1Accepted = [];
    let closestUnshifted = null;
    for (const item of prepared) {
      let absSum = 0;
      let maxErr = 0;
      let maxBelow = 0;
      let within4 = 0;
      for (const rp of item.residuals) {
        const err = Math.abs(rp.residualMv);
        const below = -rp.residualMv;
        absSum += err;
        if (err > maxErr) maxErr = err;
        if (below > maxBelow) maxBelow = below;
        if (err <= 4) within4++;
      }
      const count = item.residuals.length;
      const meanErr = absSum / count;
      const within4Ratio = within4 / count;
      const candFit = { setId: item.profile.setId, meanErr, maxErr };
      if (
        !closestUnshifted ||
        candFit.meanErr < closestUnshifted.meanErr ||
        (candFit.meanErr === closestUnshifted.meanErr &&
          (candFit.maxErr < closestUnshifted.maxErr ||
            (candFit.maxErr === closestUnshifted.maxErr && candFit.setId < closestUnshifted.setId)))
      ) {
        closestUnshifted = candFit;
      }
      const ok = item.useLimits
        ? meanErr <= 2.5 && within4Ratio >= 0.85 && maxErr <= 8
        : meanErr <= 3.0 && within4Ratio >= 0.8 && maxBelow <= 8;
      if (ok) {
        pass1Accepted.push({
          setId: item.profile.setId,
          isNoOp: Boolean(item.profile.clus0.isNoOp && item.profile.clus1.isNoOp),
          meanErr,
          driftPenalty: 0,
          maxErr,
          driftLabel: '',
          pointCount: count,
        });
      }
    }
    const pass1Res = resolveContenders(pass1Accepted, false);

    // Pass 2: bounded single-step (±4 mV) per-cluster CPRH cold-boot drift compensation.
    const pass2Accepted = [];
    const driftOptions = [0, -4, 4];
    for (const item of prepared) {
      const domains = Array.from(new Set(item.residuals.map((rp) => rp.domain))).sort((a, b) => a - b);
      const driftByDomain = new Map();
      let driftPenalty = 0;
      for (const domain of domains) {
        let bestDrift = 0;
        let bestScore = Infinity;
        for (const d of driftOptions) {
          let score = 0;
          for (const rp of item.residuals) {
            if (rp.domain === domain) score += Math.abs(rp.residualMv - d);
          }
          if (score < bestScore || (score === bestScore && Math.abs(d) < Math.abs(bestDrift))) {
            bestScore = score;
            bestDrift = d;
          }
        }
        driftByDomain.set(domain, bestDrift);
        driftPenalty += Math.abs(bestDrift);
      }

      let absSum = 0;
      let maxErr = 0;
      let maxBelow = 0;
      let within4 = 0;
      for (const rp of item.residuals) {
        const drift = driftByDomain.get(rp.domain);
        const err = Math.abs(rp.residualMv - drift);
        const below = -rp.residualMv + drift;
        absSum += err;
        if (err > maxErr) maxErr = err;
        if (below > maxBelow) maxBelow = below;
        if (err <= 4) within4++;
      }
      const count = item.residuals.length;
      const shiftedMeanErr = absSum / count;
      const shiftedWithin4Ratio = within4 / count;
      const ok = item.useLimits
        ? shiftedMeanErr <= 1.5 && shiftedWithin4Ratio >= 0.9 && maxErr <= 4
        : shiftedMeanErr <= 2.0 && shiftedWithin4Ratio >= 0.85 && maxBelow <= 4;
      if (ok) {
        const driftLabel =
          domains
            .map((dom) => {
              const d = driftByDomain.get(dom);
              return d > 0 ? `+${d}` : String(d);
            })
            .join('/') + 'mV';
        pass2Accepted.push({
          setId: item.profile.setId,
          isNoOp: Boolean(item.profile.clus0.isNoOp && item.profile.clus1.isNoOp),
          meanErr: shiftedMeanErr,
          driftPenalty,
          maxErr,
          driftLabel,
          pointCount: count,
        });
      }
    }
    if (pass1Res) {
      // Don't turn a competing physical explanation into a confirmed Set. Compare
      // only fits using every live bin; partial profiles can hide mismatches.
      const bestUnshifted = pass1Accepted[0];
      const unshifted = pass1Accepted.filter((c) => c.meanErr <= bestUnshifted.meanErr + 0.5);
      if (unshifted.every((c) => c.pointCount === comparableLive.length)) {
        const unshiftedIds = new Set(unshifted.map((c) => c.setId));
        const competingDrift = pass2Accepted.filter((c) =>
          c.pointCount === comparableLive.length && c.driftPenalty > 0 &&
          c.meanErr <= bestUnshifted.meanErr && !unshiftedIds.has(c.setId)
        ).sort((a, b) => a.setId - b.setId);
        if (competingDrift.length) {
          const shifted = competingDrift.map((c) => `${c.setId}[${c.driftLabel}]`).join('/');
          return {
            setId: null,
            summary: `SCMI无法区分(无漂移候选${[...unshiftedIds].join('/')}, 漂移候选${shifted})`,
            ambiguousAcrossDriftModels: true,
          };
        }
      }
      return pass1Res;
    }

    const pass2Res = resolveContenders(pass2Accepted, true);
    if (pass2Res) return pass2Res;

    return {
      setId: null,
      summary: `误差超限(最接近Set ${closestUnshifted.setId} err=${fmtErr(closestUnshifted.meanErr)}mV max=${closestUnshifted.maxErr}mV)`,
    };
  }

  // ---- BootSetStatus ----
  function computeBootSetStatus({
    firstSdamIndex = null,
    previousTargetIndex = null,
    stagedThisBootIndex = null,
    firmwareIndex = null,
    scmiInferredIndex = null,
    scmiInferenceSummary = null,
    scmiAmbiguousAcrossDriftModels = false,
    scmiUsedHint = false,
  }) {
    const stockResetToZeroAfterSet1 = previousTargetIndex === 1 && firstSdamIndex === 0;
    const rebootReadbackMismatch =
      previousTargetIndex !== null &&
      firstSdamIndex !== null &&
      previousTargetIndex !== firstSdamIndex &&
      !stockResetToZeroAfterSet1;
    const sdamConfirmedIndex = rebootReadbackMismatch
      ? null
      : firstSdamIndex !== null && firstSdamIndex >= 1 && firstSdamIndex <= 7
      ? firstSdamIndex
      : stockResetToZeroAfterSet1
      ? 1
      : null;
    const inferredFromScmi =
      firmwareIndex === null && sdamConfirmedIndex === null && scmiInferredIndex !== null && scmiInferredIndex >= 1 && scmiInferredIndex <= 7;
    const sdamUnappliedByFirmware =
      firmwareIndex === null &&
      firstSdamIndex !== null &&
      firstSdamIndex >= 2 &&
      firstSdamIndex <= 7 &&
      !rebootReadbackMismatch &&
      scmiInferredIndex === 1;
    const runningIndex =
      firmwareIndex !== null
        ? firmwareIndex
        : sdamConfirmedIndex !== null
        ? sdamConfirmedIndex
        : scmiInferredIndex !== null && scmiInferredIndex >= 1 && scmiInferredIndex <= 7
        ? scmiInferredIndex
        : null;
    const scmiSwitchReferenceIndex =
      firmwareIndex === null && Number.isInteger(scmiInferredIndex) && scmiInferredIndex >= 1 && scmiInferredIndex <= 7 &&
        (inferredFromScmi || scmiInferredIndex !== runningIndex)
        ? scmiInferredIndex
        : null;
    function isSdamResetAfterBoot(liveSdamIndex) {
      if (firmwareIndex !== null || stagedThisBootIndex !== null || !inferredFromScmi) return false;
      if (runningIndex === null || runningIndex < 2 || runningIndex > 7) return false;
      return liveSdamIndex !== null && liveSdamIndex !== runningIndex;
    }
    function pendingIndex(liveSdamIndex) {
      if (firmwareIndex !== null || liveSdamIndex === null || liveSdamIndex < 1 || liveSdamIndex > 7) return null;
      if (isSdamResetAfterBoot(liveSdamIndex)) return null;
      if (runningIndex !== null) return liveSdamIndex !== runningIndex ? liveSdamIndex : null;
      return liveSdamIndex === stagedThisBootIndex ? liveSdamIndex : null;
    }
    return {
      firstSdamIndex,
      previousTargetIndex,
      stagedThisBootIndex,
      firmwareIndex,
      scmiInferredIndex,
      scmiInferenceSummary,
      scmiAmbiguousAcrossDriftModels,
      scmiUsedHint,
      // A pending Set, SDAM readback or hint-resolved tie alone is not a benchmark label.
      powerRecordSetIndex: Number.isInteger(runningIndex) && runningIndex >= 1 && runningIndex <= 7 &&
        runningIndex === scmiInferredIndex && !scmiUsedHint && !scmiAmbiguousAcrossDriftModels ? runningIndex : null,
      stockResetToZeroAfterSet1,
      rebootReadbackMismatch,
      inferredFromScmi,
      sdamUnappliedByFirmware,
      scmiSwitchReferenceIndex,
      runningIndex,
      isSdamResetAfterBoot,
      pendingIndex,
    };
  }
