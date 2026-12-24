import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const C = require(path.resolve(__dirname, '../webroot/core.js'));

test('QFPROM aging fuse parsing matches hardware SM8850 bit layout', () => {
  const real = C.parseQfpromAging('daa822e1,21006ecb,0000001c');
  assert.ok(real);
  assert.equal(real.clus0FusedDelta, -2);
  assert.equal(real.clus1FusedDelta, 8);
  assert.equal(real.formattedHex, '0xdaa822e1 / 0x21006ecb / 0x0000001c');

  const signedTest = C.parseQfpromAging('00005000,0c000000,00000002');
  assert.equal(signedTest.clus0FusedDelta, 5);
  assert.equal(signedTest.clus1FusedDelta, -3);
  assert.equal(C.parseQfpromAging('none'), null);
});

test('SocInfo and CPRH drift assessment match Kotlin core rules', () => {
  const soc = C.parseSocInfo('chip=SM8850 foundry=1 feature=3 pcode=2 oem=0 pmic_rev=2.0');
  assert.equal(soc.chipId, 'SM8850');
  assert.equal(soc.foundryId, '1');
  assert.equal(soc.pcode, '2');
  assert.equal(soc.pmicRev, '2.0');

  const driftRows = [
    { domain: 0, freqKhz: 883200, currentMv: 628, baselineMv: 624, deltaMv: 4, expectedCdbCxMv: 0 },
    { domain: 1, freqKhz: 2496000, currentMv: 820, baselineMv: 824, deltaMv: -4, expectedCdbCxMv: 0 },
  ];
  const d1 = C.assessCprhDrift(1, driftRows);
  assert.equal(d1.isLikelyCprhDrift, true);
  assert.equal(d1.affectedBins, 2);
  assert.equal(d1.minDeltaMv, -4);
  assert.equal(d1.maxDeltaMv, 4);

  const d6 = C.assessCprhDrift(6, driftRows);
  assert.equal(d6.isLikelyCprhDrift, false);
});

test('QPT sample parsing, energy delta, wrap guard, power_uw fallback, and CSV round-trip', () => {
  const s1 = C.parseQptSample(
    [
      'QPT_RAIL=cpu-m:500000000',
      'QPT_RAIL=gpu:100000000',
      'QPT_RAIL=debug-0:9999',
      'QPT_POWER_UW=cpu-m:100000',
      'FREQ_CPU0_KHZ=1670400',
    ].join('\n'),
    1000000000
  );
  const s2 = C.parseQptSample(
    [
      'QPT_RAIL=cpu-m:500250000',
      'QPT_RAIL=gpu:100000000',
      'QPT_POWER_UW=cpu-m:999000',
      'QPT_POWER_UW=gpu:42000',
      'FREQ_CPU0_KHZ=1228800',
    ].join('\n'),
    2000000000
  );
  assert.equal(Object.hasOwn(s1.energyUjByRail, 'debug-0'), false);

  const delta = C.computeQptDelta(s1, s2);
  assert.ok(delta);
  assert.ok(Math.abs(delta.cpuMidMw - 250) < 0.01);
  assert.equal(delta.cpuTotalMw, null);
  assert.ok(Math.abs(delta.gpuMw - 42) < 0.01);

  const stats = C.summarizeQptSession([
    { cpuMidMw: 400, cpuLargeMw: 600, cpuTotalMw: 1000, gpuMw: 200, nspMw: 0, dtMs: 500 },
    { cpuMidMw: 400, cpuLargeMw: 600, cpuTotalMw: 1000, gpuMw: 200, nspMw: 0, dtMs: 500 },

    { cpuMidMw: 700, cpuLargeMw: 900, cpuTotalMw: 1600, gpuMw: 400, nspMw: 0, dtMs: 2000 },
  ]);
  assert.equal(stats.sampleCount, 3);
  assert.ok(Math.abs(stats.avgCpuTotalMw - 1400) < 0.01);

  const rec = C.buildSavedPowerRecord(6, stats, 1700000000000);
  const restored = C.deserializePowerRecords(C.serializePowerRecords({ 6: rec }));
  assert.equal(restored[6].avgCpuTotalMw, 1400);
});

test('SCMI quality solver and BootSetStatus match Kotlin semantics', () => {
  const boot = C.computeBootSetStatus({ firstSdamIndex: 6, previousTargetIndex: 6, stagedThisBootIndex: 6 });
  assert.equal(boot.runningIndex, 6);
  assert.equal(boot.pendingIndex(6), null);
  assert.equal(boot.pendingIndex(7), 7);

  // SDAM2 reset to Set 1 (or 0) after boot while SCMI confirms Set 6 is active.
  const reset = C.computeBootSetStatus({
    firstSdamIndex: 1,
    previousTargetIndex: 6,
    stagedThisBootIndex: null,
    firmwareIndex: null,
    scmiInferredIndex: 6,
  });
  assert.equal(reset.rebootReadbackMismatch, true);
  assert.equal(reset.inferredFromScmi, true);
  assert.equal(reset.sdamUnappliedByFirmware, false);
  assert.equal(reset.runningIndex, 6);
  assert.equal(reset.isSdamResetAfterBoot(1), true);
  assert.equal(reset.isSdamResetAfterBoot(0), true);
  assert.equal(reset.pendingIndex(1), null);

  // After re-arming SDAM2 to Set 6, reset warning clears and no reboot is needed.
  const rearmed = C.computeBootSetStatus({
    firstSdamIndex: 1,
    previousTargetIndex: 6,
    stagedThisBootIndex: 6,
    firmwareIndex: null,
    scmiInferredIndex: 6,
  });
  assert.equal(rearmed.runningIndex, 6);
  assert.equal(rearmed.isSdamResetAfterBoot(6), false);
  assert.equal(rearmed.pendingIndex(6), null);

  // Explicit user stage back to Set 1 shows pending Set 1.
  const explicitStock = C.computeBootSetStatus({
    firstSdamIndex: 1,
    previousTargetIndex: 6,
    stagedThisBootIndex: 1,
    firmwareIndex: null,
    scmiInferredIndex: 6,
  });
  assert.equal(explicitStock.isSdamResetAfterBoot(1), false);
  assert.equal(explicitStock.pendingIndex(1), 1);

  // SDAM preserved Set 6 across reboot, yet live SCMI still matches Set 1.
  const unapplied = C.computeBootSetStatus({
    firstSdamIndex: 6,
    previousTargetIndex: 6,
    stagedThisBootIndex: null,
    firmwareIndex: null,
    scmiInferredIndex: 1,
  });
  assert.equal(unapplied.inferredFromScmi, false);
  assert.equal(unapplied.sdamUnappliedByFirmware, true);
  assert.equal(unapplied.runningIndex, 6);

  // Explicit Set 1 restore followed by firmware SDAM reset to 0 resolves cleanly as Set 1.
  const afterSet1 = C.computeBootSetStatus({
    firstSdamIndex: 0,
    previousTargetIndex: 1,
    stagedThisBootIndex: null,
    firmwareIndex: null,
  });
  assert.equal(afterSet1.stockResetToZeroAfterSet1, true);
  assert.equal(afterSet1.rebootReadbackMismatch, false);
  assert.equal(afterSet1.inferredFromScmi, false);
  assert.equal(afterSet1.runningIndex, 1);
  assert.equal(afterSet1.pendingIndex(0), null);
  assert.equal(afterSet1.pendingIndex(6), 6);
  assert.equal(C.computeBootSetStatus({ firstSdamIndex: 0, previousTargetIndex: null }).runningIndex, null);
  assert.equal(C.computeBootSetStatus({ firstSdamIndex: 0, previousTargetIndex: 6 }).rebootReadbackMismatch, true);
});

test('inferRunningSetFromScmi matches golden & fallback profiles, breaks ties by hint, and blocks on CDT Key 7', async () => {
  const fixturesDir = new URL('../../shared-fixtures/', import.meta.url);
  const rawStatus = fs.readFileSync(new URL('status-golden.txt', fixturesDir), 'utf8');
  const snap = await C.buildDeviceSnapshot(rawStatus);
  const stockCdt = { state: 'STOCK', key7Enabled: false };
  const sltCdt = { state: 'SLT_ENABLED', key7Enabled: true };
  const corruptCdt = { state: 'CORRUPT', key7Enabled: false };

  const makeLiveFromSet = (setId, driftEvery = 0) => {
    const est = snap.setEstimates[setId];
    const map = new Map();
    for (const b of est.clus0.bins) map.set(`0:${b.freqKhz}`, b.estimatedMv);
    for (const b of est.clus1.bins) map.set(`1:${b.freqKhz}`, b.estimatedMv);
    return snap.baselinePoints.map((p, i) => ({
      ...p,
      voltageMv: map.get(`${p.domain}:${p.freqKhz}`) + (driftEvery && i % driftEvery === 0 ? (i % 2 === 0 ? 4 : -4) : 0),
    }));
  };

  // Golden live snapshot itself runs Set 3.
  assert.equal(
    C.inferRunningSetFromScmi(snap.pdpCdb.sets, snap.scmiPoints, snap.baselinePoints, snap.setEstimates, stockCdt, [3]),
    3
  );
  // Set 6 with ±4 mV cold-boot drift matches both with limits and with pdp_cdb-only fallback.
  const liveSet6 = makeLiveFromSet(6, 7);
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, stockCdt), 6);
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, {}, stockCdt), 6);

  // Identical CX profiles (differing only in MX) require a hint to disambiguate.
  const set2Profile = snap.pdpCdb.sets.find((s) => s.setId === 2);
  const tiedSets = [
    ...snap.pdpCdb.sets.filter((s) => s.setId !== 4),
    { ...set2Profile, setId: 4 },
  ];
  const tiedEstimates = { ...snap.setEstimates, 4: { ...snap.setEstimates[2], setId: 4 } };
  const liveSet2 = makeLiveFromSet(2, 9);
  assert.equal(C.inferRunningSetFromScmi(tiedSets, liveSet2, snap.baselinePoints, tiedEstimates, stockCdt), null);
  assert.equal(C.inferRunningSetFromScmi(tiedSets, liveSet2, snap.baselinePoints, tiedEstimates, stockCdt, [2]), 2);
  assert.equal(C.inferRunningSetFromScmi(tiedSets, liveSet2, snap.baselinePoints, tiedEstimates, stockCdt, [4]), 4);

  const hinted = C.inferRunningSetDetailed(tiedSets, liveSet2, snap.baselinePoints, tiedEstimates, stockCdt, [2]);
  assert.equal(hinted.usedHint, true);
  assert.equal(C.computeBootSetStatus({ firstSdamIndex: 2, scmiInferredIndex: hinted.setId, scmiUsedHint: hinted.usedHint }).powerRecordSetIndex, null);

  // CDT Key 7 active or corrupt CDT must refuse inference.
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, sltCdt), null);
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, corruptCdt), null);

  // Pass 2 CPRH cold-boot ±4 mV per-cluster drift compensation & safety boundaries.
  const set6UniformMinus4 = snap.baselinePoints.map((p) => ({
    ...p,
    voltageMv: (p.domain === 0 ? snap.setEstimates[6].clus0.bins : snap.setEstimates[6].clus1.bins)
      .find((b) => b.freqKhz === p.freqKhz).estimatedMv - 4,
  }));
  assert.equal(
    C.inferRunningSetFromScmi(snap.pdpCdb.sets, set6UniformMinus4, snap.baselinePoints, snap.setEstimates, stockCdt),
    6
  );

  const set6OppositeDrift = snap.baselinePoints.map((p) => {
    const bins = p.domain === 0 ? snap.setEstimates[6].clus0.bins : snap.setEstimates[6].clus1.bins;
    const est = bins.find((b) => b.freqKhz === p.freqKhz).estimatedMv;
    return { ...p, voltageMv: est + (p.domain === 0 ? 4 : -4) };
  });
  assert.equal(
    C.inferRunningSetFromScmi(snap.pdpCdb.sets, set6OppositeDrift, snap.baselinePoints, snap.setEstimates, stockCdt),
    6
  );
  const detPass2 = C.inferRunningSetDetailed(
    snap.pdpCdb.sets,
    set6OppositeDrift,
    snap.baselinePoints,
    snap.setEstimates,
    stockCdt
  );
  assert.equal(detPass2.setId, 6);
  assert.match(detPass2.summary, /^Pass2漂移\+4\/-4mV\(err=/);

  const detSlt = C.inferRunningSetDetailed(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, sltCdt);
  assert.equal(detSlt.setId, null);
  assert.match(detSlt.summary, /CDT Key 7/);

  const detNoBase = C.inferRunningSetDetailed(snap.pdpCdb.sets, liveSet6, [], snap.setEstimates, stockCdt);
  assert.equal(detNoBase.setId, null);
  assert.equal(detNoBase.summary, '无原厂基线');

  // Synthetic midpoint (-16 mV between Set 2=-12 and Set 6=-20) stays ambiguous without hint and resolves with hint.
  const synthBase = Array.from({ length: 10 }, (_, i) => ({
    domain: i < 5 ? 0 : 1,
    levelIndex: i % 5,
    freqKhz: 384000 + i * 200000,
    powerUw: 10000,
    voltageMv: 600 + i * 20,
    exactFormulaMatch: true,
  }));
  const makeSynthSet = (setId, cx) => ({
    setId,
    clus0: { isNoOp: cx === 0, predictedCxOffsetForBin: () => cx },
    clus1: { isNoOp: cx === 0, predictedCxOffsetForBin: () => cx },
  });
  const synthSets = [makeSynthSet(1, 0), makeSynthSet(2, -12), makeSynthSet(6, -20)];
  const synthLimits = (dom) => ({
    domain: dom,
    limitsByFreqKhz: new Map(
      synthBase.filter((p) => p.domain === dom).map((p) => [p.freqKhz, { freqKhz: p.freqKhz, cxFloorMv: 400, cxCeilMv: 900 }])
    ),
  });
  const makeSynthEst = (setId, cx) => ({
    setId,
    clus0: { bins: synthBase.filter((p) => p.domain === 0).map((p) => ({ freqKhz: p.freqKhz, estimatedMv: p.voltageMv + cx })) },
    clus1: { bins: synthBase.filter((p) => p.domain === 1).map((p) => ({ freqKhz: p.freqKhz, estimatedMv: p.voltageMv + cx })) },
  });
  const synthEst = { 1: makeSynthEst(1, 0), 2: makeSynthEst(2, -12), 6: makeSynthEst(6, -20) };
  const midpointLive = synthBase.map((p) => ({ ...p, voltageMv: p.voltageMv - 16 }));
  assert.equal(C.inferRunningSetFromScmi(synthSets, midpointLive, synthBase, synthEst, stockCdt), null);
  assert.equal(C.inferRunningSetFromScmi(synthSets, midpointLive, synthBase, synthEst, stockCdt, [2]), 2);
  assert.equal(C.inferRunningSetFromScmi(synthSets, midpointLive, synthBase, synthEst, stockCdt, [6]), 6);
  const unaligned = synthBase.map((p) => ({ ...p, voltageMv: p.voltageMv - 30 }));
  assert.equal(C.inferRunningSetFromScmi(synthSets, unaligned, synthBase, synthEst, stockCdt), null);
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, set6UniformMinus4, snap.baselinePoints, snap.setEstimates, sltCdt), null);
  assert.ok(synthLimits(0).limitsByFreqKhz.size === 5);

  // canSaveStockBaseline allows boot-time SDAM=0 after explicit Set 1 restore while keeping all other guards.
  const canSaveAfterSet1 = C.enrichSnapshotHelpers({
    ...snap,
    sdamCpussIndex: 0,
    bootSet: C.computeBootSetStatus({ firstSdamIndex: 0, previousTargetIndex: 1, stagedThisBootIndex: null, firmwareIndex: null }),
  });
  assert.equal(canSaveAfterSet1.canSaveStockBaseline, true);
  assert.equal(canSaveAfterSet1.bootCpussIndex, 1);

  // reg7151 check accepts cleared bytes 0x00 (0/0) and 0x09 (0/1), and report notes SCMI verification.
  for (const [hex, cpu, glob] of [['00', 0, 0], ['09', 0, 1], ['88', 0, 0], ['89', 0, 1]]) {
    const compat = C.evaluateCompatibility({
      ...snap,
      sdamCpussIndex: cpu,
      sdamGlobalIndex: glob,
      reg7151Hex: hex,
    });
    assert.equal(compat.items.find((x) => x.id === 'reg7151').status, 'PASS', `0x${hex}`);
  }
  const badCompat = C.evaluateCompatibility({ ...snap, sdamCpussIndex: 6, sdamGlobalIndex: 1, reg7151Hex: '09' });
  assert.equal(badCompat.items.find((x) => x.id === 'reg7151').status, 'WARN');

  const scmiSnap = C.enrichSnapshotHelpers({
    ...snap,
    sdamCpussIndex: 1,
    bootSet: C.computeBootSetStatus({
      firstSdamIndex: 1,
      previousTargetIndex: 6,
      stagedThisBootIndex: null,
      firmwareIndex: null,
      scmiInferredIndex: 6,
      scmiInferenceSummary: 'Pass1(err=0.2mV)',
    }),
  });
  const report = C.formatTextReport(scmiSnap, 'v0.6.4');
  assert.match(report, /开机档推定=6\(SCMI实测\)/);
  assert.match(report, /SCMI核对=6\(Pass1\(err=0\.2mV\)\)/);
});

test('Ambiguous SCMI blocks stock baseline capture without demanding a reboot', () => {
  for (const first of [0, 1]) {
    function snapshot(inferred, ambiguous) {
      return C.enrichSnapshotHelpers({
        bootSet: C.computeBootSetStatus({
          firstSdamIndex: first, previousTargetIndex: 1, stagedThisBootIndex: null,
          firmwareIndex: null, scmiInferredIndex: inferred,
          scmiAmbiguousAcrossDriftModels: ambiguous,
        }),
        sdamCpussIndex: first, sdamGlobalIndex: 1, pdpCdb: null,
        adjAvailable: true, adjSetNodePresent: true,
        cdtStatus: {state: 'STOCK', key7Enabled: false},
        scmiPoints: [{domain: 0}, {domain: 1}], compatibility: {level: 'SUPPORTED'},
      });
    }
    assert.equal(snapshot(1, false).canSaveStockBaseline, true);
    const ambiguous = snapshot(null, true);
    assert.equal(ambiguous.bootCpussIndex, 1);
    assert.equal(ambiguous.canSaveStockBaseline, false);
    assert.equal(ambiguous.pendingReboot, false);
    assert.equal(ambiguous.needsStockRestage, false);
  }
});

test('SCMI reports overlapping unshifted and drifted Sets without claiming either is running', () => {
  const base = [28, 29].flatMap((count, domain) =>
    Array.from({ length: count }, (_, levelIndex) => ({
      domain, levelIndex, freqKhz: 384000 + levelIndex * 100000,
      voltageMv: 600 + levelIndex * 16, exactFormulaMatch: true,
    }))
  );
  const profile5 = (p) => p.domain === 0
    ? p.levelIndex < 5 ? -4 : -8 - 4 * (p.levelIndex % 4)
    : p.levelIndex === 0 ? -8 : -12 - 4 * (p.levelIndex % 4);
  const profile3 = (p) => profile5(p) + (p.levelIndex >= (p.domain === 0 ? 5 : 1) ? 4 : 0);
  const offsets = { 3: profile3, 5: profile5 };
  const sets = [3, 5].map((setId) => ({
    setId, clus0: { isNoOp: false }, clus1: { isNoOp: false },
    predictedCxOffsetForBin: (domain, freqKhz, levelIndex) => offsets[setId]({ domain, freqKhz, levelIndex }),
  }));
  const estimates = Object.fromEntries(sets.map(({ setId }) => [
    setId,
    Object.fromEntries([0, 1].map((domain) => [`clus${domain}`, {
      bins: base.filter((p) => p.domain === domain).map((p) => ({
        freqKhz: p.freqKhz, estimatedMv: p.voltageMv + offsets[setId](p),
      })),
    }])),
  ]));
  const cdt = { state: 'STOCK', key7Enabled: false };
  for (const est of [estimates, {}]) {
    const infer = (setId, drift, hints = [], profiles = sets) => C.inferRunningSetDetailed(
      profiles, base.map((p) => ({ ...p, voltageMv: p.voltageMv + offsets[setId](p) + drift })),
      base, est, cdt, hints
    );
    assert.equal(infer(3, 0).setId, 3);
    assert.equal(infer(5, 0).setId, 5);
    assert.equal(infer(5, 4, [], [sets[1]]).setId, 5); // Pass 2 only.
    for (const hints of [[], [3], [5]]) {
      assert.deepEqual(infer(5, 4, hints), {
        setId: null, summary: 'SCMI无法区分(无漂移候选3, 漂移候选5[+4/+4mV])',
        ambiguousAcrossDriftModels: true,
      });
    }
  }
});

test('SCMI comparison uses the level index as well as the frequency', () => {
  const row = { domain: 0, freqKhz: 384000, levelIndex: 4, voltageMv: 488 };
  const set = {
    predictedCxOffsetForBin(domain, freqKhz, levelIndex) {
      assert.deepEqual([domain, freqKhz, levelIndex], [0, 384000, 4]);
      return -15;
    },
  };
  assert.equal(C.diffScmi([row], null, set)[0].expectedCdbCxMv, -15);
});

test('Auto-restore reads fingerprinted configurations and retains the target of legacy ones', () => {
  const cfgText = 'enabled=1\ntarget_set=6\n';
  const hash = 'ab'.repeat(32);
  assert.deepEqual(C.parseAutoRestoreConfig(cfgText + `pdp_cdb_sha256=${hash}\n`), {
    enabled: true, targetSet: 6, pdpCdbSha256: hash, allowCdtKey7: false,
  });
  assert.deepEqual(C.parseAutoRestoreConfig(cfgText + `pdp_cdb_sha256=${hash}\nallow_cdt_key7=1\n`), {
    enabled: true, targetSet: 6, pdpCdbSha256: hash, allowCdtKey7: true,
  });
  assert.deepEqual(C.parseAutoRestoreConfig(cfgText), { enabled: true, targetSet: 6, pdpCdbSha256: null, allowCdtKey7: false });
  assert.deepEqual(C.parseAutoRestoreConfig(''), { enabled: false, targetSet: null, pdpCdbSha256: null, allowCdtKey7: false });

  const st = C.parseAutoRestoreStatus(
    [
      'boot_id=1f44d065-7924-430c-95d1-e1ae9c464720',
      'time=2026-11-26 20:25:00',
      'action=refreshed',
      'target_set=6',
      'observed_set=6',
      'detail=本次开机已重新写入并回读确认 Set 6',
    ].join('\n')
  );
  assert.equal(st.action, 'refreshed');
  assert.equal(st.targetSet, 6);
  assert.equal(st.observedSet, 6);
  assert.equal(st.detail, '本次开机已重新写入并回读确认 Set 6');
});

test('JS core matches shared golden status-golden.txt / expected-contract.json', async () => {
  const fixturesDir = new URL('../../shared-fixtures/', import.meta.url);
  const rawStatus = fs.readFileSync(new URL('status-golden.txt', fixturesDir), 'utf8');
  const contract = JSON.parse(fs.readFileSync(new URL('expected-contract.json', fixturesDir), 'utf8'));
  const snap = await C.buildDeviceSnapshot(rawStatus);

  assert.equal(snap.pdpCdbSha256, contract.pdpCdbSha256);
  assert.equal(snap.bootId, contract.bootId);
  assert.equal(snap.socModel, contract.socModel);
  assert.equal(snap.deviceModel, contract.deviceModel);
  assert.equal(snap.pdpCdb.overrideSetId, contract.overrideSetId);
  assert.equal(snap.bootSet.runningIndex, contract.activeSetId);
  assert.equal(snap.cdtStatus.state, contract.cdtState);
  assert.equal(snap.cdtStatus.version, contract.cdtVersion);
  assert.equal(snap.cdtStatus.key7Enabled, contract.cdtKey7Enabled);
  assert.equal(snap.compatibility.level, contract.compatibilityLevel);
  assert.equal(snap.compatibility.passedCount, contract.passedCount);
  assert.equal(snap.compatibility.totalCount, contract.totalCount);
  assert.equal(snap.pdpHardwareLimits.totalDcvsTablesFound, contract.totalDcvsTablesFound);
  assert.equal(snap.pdpHardwareLimits.clus0.limitsByFreqKhz.size, contract.clus0FreqCount);
  assert.equal(snap.pdpHardwareLimits.clus1.limitsByFreqKhz.size, contract.clus1FreqCount);
  assert.equal(snap.scmiPoints.length, contract.scmiPointsCount);
  assert.equal(snap.baselinePoints.length, contract.baselinePointsCount);
  assert.equal(snap.qualityReport.score, contract.qualityScore);
  assert.equal(snap.systemProbe.bootReason, contract.bootReason);
  assert.equal(snap.systemProbe.pstoreCrash, contract.pstoreCrash);
  assert.equal(snap.systemProbe.isAbnormalBoot, contract.isAbnormalBoot);
  assert.equal(snap.systemProbe.hasPstoreCrash, contract.hasPstoreCrash);
  assert.equal(snap.systemProbe.qptRails.length, contract.qptRailsCount);

  assert.equal(snap.pdpCdb.sets.length, contract.sets.length);
  for (const expected of contract.sets) {
    const profile = snap.pdpCdb.sets.find((s) => s.setId === expected.setId);
    const est = snap.setEstimates[expected.setId];
    assert.ok(profile && est);
    assert.equal(profile.tag, expected.tag);
    assert.equal(expected.setId === snap.bootSet.runningIndex, expected.isActive);
    assert.equal(est.clus0.minDeltaMv, expected.clus0MinDeltaMv);
    assert.equal(est.clus0.maxDeltaMv, expected.clus0MaxDeltaMv);
    assert.equal(est.clus1.minDeltaMv, expected.clus1MinDeltaMv);
    assert.equal(est.clus1.maxDeltaMv, expected.clus1MaxDeltaMv);
  }

  const report = C.formatTextReport(snap, 'v0.6.0');
  assert.match(report, /\[pdp 硬件限位与本机预计范围\]/);
  assert.match(report, /启动原因 \(boot_reason\): reboot,userrequested/);
  assert.match(report, /内核崩溃记录 \(pstore\): none/);
});

test('Set switch compares estimated CX on shared frequencies and stock baselines within one cluster', () => {
  const a = { freqKhz: 384000, baselineMv: 488, estimatedMv: 484 };
  const b = { freqKhz: 537600, baselineMv: 500, estimatedMv: 492 };
  const c = { freqKhz: 691200, baselineMv: 528, estimatedMv: 512 };
  const d = { freqKhz: 787200, baselineMv: 540, estimatedMv: 520 };
  const running = { domain: 0, bins: [a, b, c, d] };
  const target = { domain: 0, bins: [
    { ...d, baselineMv: 544 }, { ...c, estimatedMv: 520 }, b, { ...a, estimatedMv: 480 }, { ...a, freqKhz: 998400 },
  ] };
  assert.deepEqual(C.compareClusterEstimates(target, running), {
    domain: 0, totalBins: 3, loweredBins: 1, unchangedBins: 1, raisedBins: 1, minDeltaMv: -4, maxDeltaMv: 8,
  });
  assert.equal(C.compareClusterEstimates(target, { ...running, domain: 1 }), null);
  assert.equal(C.compareClusterEstimates(target, null), null);
  assert.equal(C.compareClusterEstimates(target, { ...running, bins: [] }), null);
});

test('inspectCdt validates offset/version bounds and preserves nonzero Key 7 across duplicates', () => {
  const makeCdt = (off0, size0, version, pairs) => {
    const buf = new Uint8Array(64);
    buf[0] = 0x43; buf[1] = 0x44; buf[2] = 0x54; buf[3] = 0x00;
    buf[14] = off0 & 0xff; buf[15] = (off0 >>> 8) & 0xff;
    buf[16] = size0 & 0xff; buf[17] = (size0 >>> 8) & 0xff;
    buf[off0] = version;
    const hdrLen = version === 3 ? 6 : version === 6 ? 10 : 7;
    if (size0 >= hdrLen) {
      buf[off0 + hdrLen - 1] = pairs.length;
      pairs.forEach(([k, v], i) => {
        buf[off0 + hdrLen + i * 2] = k;
        buf[off0 + hdrLen + i * 2 + 1] = v;
      });
    }
    return buf;
  };
  assert.equal(C.inspectCdt(makeCdt(14, 10, 6, [])).state, 'CORRUPT');
  assert.equal(C.inspectCdt(makeCdt(18, 12, 2, [])).state, 'CORRUPT');
  assert.equal(C.inspectCdt(makeCdt(18, 12, 7, [])).state, 'CORRUPT');
  const dup = C.inspectCdt(makeCdt(18, 14, 6, [[7, 1], [7, 0]]));
  assert.equal(dup.state, 'SLT_ENABLED');
  assert.equal(dup.key7Enabled, true);
  assert.equal(dup.key7Value, 1);
  assert.equal(C.inspectCdt(makeCdt(18, 9, 6, [])).state, 'STOCK');
});

test('formatRange includes + sign on positive lower bounds', () => {
  assert.equal(C.formatRange(4, 20), '+4 ~ +20 mV');
  assert.equal(C.formatRange(-20, -4), '-20 ~ -4 mV');
  assert.equal(C.formatRange(-4, 8), '-4 ~ +8 mV');
  assert.equal(C.formatRange(0, 20), '0 ~ +20 mV');
  assert.equal(C.formatRange(4, 4), '+4 mV');
  assert.equal(C.formatRange(0, 0), '0 mV');
});

test('createQptSessionTracker matches summarizeQptSession across eviction, nulls, resync, and clear', () => {
  const tracker = C.createQptSessionTracker(4);
  assert.equal(tracker.snapshot(), null);
  assert.equal(tracker.isFrozen(), false);
  const stream = [
    { cpuMidMw: 100, cpuLargeMw: 200, cpuTotalMw: 300, gpuMw: 50, nspMw: 0, socTotalMw: 350, dtMs: 1000, cpu0FreqKhz: 1200000, cpu1FreqKhz: 2000000, cpuTempC: 40 },
    { cpuMidMw: null, cpuLargeMw: 300, cpuTotalMw: 300, gpuMw: null, nspMw: 10, socTotalMw: 310, dtMs: 2000, cpu0FreqKhz: 0, cpu1FreqKhz: 2400000, cpuTempC: null },
    { cpuMidMw: 250, cpuLargeMw: null, cpuTotalMw: 250, gpuMw: 80, nspMw: null, socTotalMw: 330, dtMs: 500, cpu0FreqKhz: 1800000, cpu1FreqKhz: 0, cpuTempC: 44.5 },
    { cpuMidMw: 0, cpuLargeMw: 0, cpuTotalMw: 0, gpuMw: 0, nspMw: 0, socTotalMw: 0, dtMs: 1000, cpu0FreqKhz: 800000, cpu1FreqKhz: 1000000, cpuTempC: 41 },
    { cpuMidMw: 0, cpuLargeMw: 0, cpuTotalMw: 0, gpuMw: 0, nspMw: 0, socTotalMw: 0, dtMs: 1000, cpu0FreqKhz: 800000, cpu1FreqKhz: 1000000, cpuTempC: 41 },
    { cpuMidMw: 0, cpuLargeMw: 0, cpuTotalMw: 0, gpuMw: 0, nspMw: 0, socTotalMw: 0, dtMs: 1000, cpu0FreqKhz: 800000, cpu1FreqKhz: 1000000, cpuTempC: 41 },
    { cpuMidMw: 400, cpuLargeMw: 600, cpuTotalMw: 1000, gpuMw: 120, nspMw: 20, socTotalMw: 1140, dtMs: 1500, cpu0FreqKhz: 2200000, cpu1FreqKhz: 3200000, cpuTempC: 46 },
    { cpuMidMw: 500, cpuLargeMw: 700, cpuTotalMw: 1200, gpuMw: 140, nspMw: 30, socTotalMw: 1370, dtMs: 500, cpu0FreqKhz: 2400000, cpu1FreqKhz: 3400000, cpuTempC: 48 },
    { cpuMidMw: null, cpuLargeMw: null, cpuTotalMw: null, gpuMw: 90, nspMw: null, socTotalMw: 90, dtMs: 1000, cpu0FreqKhz: 0, cpu1FreqKhz: 0, cpuTempC: null },
  ];
  const window = [];
  const approx = (a, b) => {
    if (b === null) assert.equal(a, null);
    else assert.ok(Math.abs(a - b) < 1e-6, `${a} vs ${b}`);
  };
  stream.forEach((sample, idx) => {
    const inc = tracker.add(sample);
    if (window.length >= 4) window.shift();
    window.push(sample);
    const ref = C.summarizeQptSession(window);
    assert.equal(inc.sampleCount, ref.sampleCount);
    const paired = window.filter((s) => s.cpuMidMw !== null && s.cpuLargeMw !== null);
    assert.equal(inc.completeCpuSamples, paired.length);
    assert.equal(inc.completeCpuSec, paired.reduce((sum, s) => sum + s.dtMs, 0) / 1000);
    assert.ok(Math.abs(inc.elapsedSec - ref.elapsedSec) < 1e-6);
    approx(inc.avgCpuMidMw, ref.avgCpuMidMw);
    approx(inc.avgCpuLargeMw, ref.avgCpuLargeMw);
    approx(inc.avgCpuTotalMw, ref.avgCpuTotalMw);
    approx(inc.avgGpuMw, ref.avgGpuMw);
    approx(inc.avgNspMw, ref.avgNspMw);
    assert.equal(inc.avgCpu0Mhz, ref.avgCpu0Mhz);
    assert.equal(inc.avgCpu1Mhz, ref.avgCpu1Mhz);
    approx(inc.avgCpuTempC, ref.avgCpuTempC);
    assert.deepEqual(tracker.recentHistory(2), window.slice(-2));
    assert.equal(tracker.isFrozen(), idx === 5);
  });
  tracker.clear();
  assert.equal(tracker.snapshot(), null);
  assert.deepEqual(tracker.recentHistory(10), []);
  assert.equal(tracker.isFrozen(), false);
});

test('QPT saves only three or more aligned CPU rail pairs and ages them out', () => {
  const a = { cpuMidMw: 1000, cpuLargeMw: 2000, gpuMw: 100, dtMs: 1000, cpu0FreqKhz: 1200000 };
  const b = { ...a, cpuLargeMw: null, cpu0FreqKhz: 2400000 };
  const c = { ...a, cpuMidMw: null, cpuLargeMw: 100 };
  const t = C.createQptSessionTracker(5);
  t.add(a);
  t.add(b);
  const partial = t.add(b);
  assert.equal(partial.sampleCount, 3);
  assert.equal(partial.completeCpuSamples, 1);
  assert.equal(partial.avgCpuTotalMw, 3000);
  assert.equal(C.buildSavedPowerRecord(1, partial, 0), null);
  assert.equal(C.summarizeQptSession([b, c]).avgCpuMidMw, null);
  assert.equal(C.buildSavedPowerRecord(1, t.add(a), 0), null);
  const stats = t.add({ ...a, dtMs: 2000, cpuMidMw: 400, cpuLargeMw: 0 });
  const saved = C.buildSavedPowerRecord(1, stats, 0);
  assert.equal(saved.sampleCount, 3);
  assert.equal(saved.elapsedSec, 4);
  assert.equal(saved.avgCpuMidMw, 700);
  assert.equal(saved.avgCpuLargeMw, 1000);
  assert.equal(saved.avgCpuTotalMw, 1700);
  assert.equal(saved.avgCpu0Mhz, 1200);
  assert.equal(C.buildSavedPowerRecord(1, t.add(c), 0), null);
  t.clear();
  assert.equal(t.add(c).completeCpuSamples, 0);
  const noEnergy = C.computeQptDelta(
    C.parseQptSample('QPT_RAIL=cpu-m:1000', 1000000000),
    C.parseQptSample('VOLT_APC0_MV=500:500', 2000000000),
  );
  assert.equal(noEnergy.socTotalMw, null);
  for (let i = 0; i < 3; i++) t.add(noEnergy);
  assert.equal(t.isFrozen(), false);
});

test('QPT parses TEMP_CPU_MC, serializes 12-col CSV, and stays compatible with 9-col CSV', () => {
  const s1 = C.parseQptStreamFrame('QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:100000\tQPT_RAIL=cpu-l:200000\tTEMP_CPU_MC=41500');
  const s2 = C.parseQptStreamFrame(
    'QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:500000\tQPT_RAIL=cpu-l:800000\tFREQ_CPU0_KHZ=1800000\tFREQ_CPU1_KHZ=2400000\tTEMP_CPU_MC=43250',
  );
  assert.equal(s1.cpuTempC, 41.5);
  assert.equal(s2.cpuTempC, 43.25);

  const delta = C.computeQptDelta(s1, s2);
  assert.equal(delta.cpuTempC, 43.25);
  const stats = C.summarizeQptSession([
    { ...delta, dtMs: 500 },
    { ...delta, dtMs: 500 },
    { cpuMidMw: 500, cpuLargeMw: 700, cpuTotalMw: 1200, gpuMw: 100, nspMw: 0, cpu0FreqKhz: 2000000, cpu1FreqKhz: 2800000, cpuTempC: 45.25, dtMs: 1000 },
  ]);
  assert.equal(stats.avgCpu0Mhz, 1900);
  assert.equal(stats.avgCpu1Mhz, 2600);
  assert.ok(Math.abs(stats.avgCpuTempC - 44.25) < 0.01);

  const rec = C.buildSavedPowerRecord(3, stats, 1700000000000);
  const csv = C.serializePowerRecords({ 3: rec });
  assert.equal(csv.trim().split(',').length, 12);
  const restored = C.deserializePowerRecords(csv);
  assert.equal(restored[3].avgCpu0Mhz, 1900);
  assert.equal(restored[3].avgCpu1Mhz, 2600);
  assert.ok(Math.abs(restored[3].avgCpuTempC - 44.3) < 0.01);

  const legacy = C.deserializePowerRecords('1,3,3,500,700,1200,200,0,1700000000000\n');
  assert.equal(legacy[1].avgCpuTotalMw, 1200);
  assert.equal(legacy[1].avgCpu0Mhz, 0);
  assert.equal(legacy[1].avgCpu1Mhz, 0);
  assert.equal(legacy[1].avgCpuTempC, null);
});

test('SystemProbe identifies abnormal boot_reason and pstore_crash', () => {
  const normal = C.parseSystemProbe('boot_reason=reboot,userrequested\npstore_crash=none\n');
  assert.equal(normal.isAbnormalBoot, false);
  assert.equal(normal.hasPstoreCrash, false);

  const panic = C.parseSystemProbe('boot_reason=kernel_panic\npstore_crash=console-ramoops-0\n');
  assert.equal(panic.isAbnormalBoot, true);
  assert.equal(panic.hasPstoreCrash, true);
});

const liveFile = process.env.VOLTSET_LIVE_STATUS_FILE;
test('End-to-end live status snapshot parity (when VOLTSET_LIVE_STATUS_FILE is provided)', { skip: !liveFile }, async () => {
  const raw = fs.readFileSync(liveFile, 'utf8');
  const snap = await C.buildDeviceSnapshot(raw);
  assert.equal(snap.socModel, 'SM8850');
  assert.equal(snap.isSm8850, true);
  assert.ok(snap.pdpCdb && snap.pdpCdb.sets.length >= 7);
  assert.ok(snap.pdpHardwareLimits && snap.pdpHardwareLimits.isComplete);
  assert.ok(snap.scmiPoints.length >= 50);
  assert.ok(snap.qualityReport && snap.qualityReport.score > 1000);
  assert.ok(snap.systemProbe.qfpromAging);
  assert.equal(snap.systemProbe.qfpromAging.clus0FusedDelta, -2);
  assert.equal(snap.systemProbe.qfpromAging.clus1FusedDelta, 8);
  assert.deepEqual(snap.systemProbe.qptRails, ['cpu-m', 'cpu-l', 'gpu', 'nsp']);
  assert.equal(snap.compatibility.level, 'COMPATIBLE');
  assert.equal(snap.compatibility.passedCount, snap.compatibility.totalCount);
});

test('pdp_cdb distinguishes explicit zero offsets from missing, empty, or unknown records', () => {
  function record(set = 1, mode = 3) {
    const b = Buffer.alloc(13);
    b.writeUInt32LE(set);
    b[4] = mode;
    return b;
  }
  function cfdb(blobs) {
    let pos = 16 + blobs.length * 16;
    const b = Buffer.alloc(pos + blobs.reduce((n, [_, v]) => n + v.length, 0));
    b.writeUInt32LE(0x0003dbcf);
    b.writeUInt32LE(blobs.length, 4);
    blobs.forEach(([hash, v], i) => {
      const start = 16 + i * 16;
      b.writeUInt32LE(hash, start);
      b.writeUInt32LE(pos, start + 4);
      b.writeUInt32LE(v.length * 256 + 2, start + 8);
      v.copy(b, pos);
      pos += v.length;
    });
    return b;
  }
  function cfdbEntries(entries) {
    const blobBytes = entries.reduce((n, [, t, v]) => n + (t === 2 ? v.length : 0), 0);
    let pos = 16 + entries.length * 16;
    const b = Buffer.alloc(pos + blobBytes);
    b.writeUInt32LE(0x0003dbcf);
    b.writeUInt32LE(entries.length, 4);
    entries.forEach(([hash, type, v], i) => {
      const start = 16 + i * 16;
      b.writeUInt32LE(hash, start);
      if (type === 0) {
        b.writeUInt32LE(v || 0, start + 4);
        b.writeUInt32LE(4 * 256, start + 8);
      } else {
        b.writeUInt32LE(pos, start + 4);
        b.writeUInt32LE(v.length * 256 + type, start + 8);
        v.copy(b, pos);
        pos += v.length;
      }
    });
    return b;
  }
  const little = 0x0e675698;
  const big = 0x7ac09099;
  const overrideHash = 0xb47a3c0b;
  const zero = cfdb([[little, record()], [big, record()]]);
  const decoded = C.parsePdpCdb(zero);
  assert.ok(decoded.sets.every((s) => s.clus0.isNoOp && s.clus1.isNoOp));
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()]])), /PDP1.*布局未识别/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, record(1, 99)]])), /PDP1.*模式无法识别/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, Buffer.alloc(0)]])), /PDP1.*表为空/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, Buffer.alloc(5)]])), /PDP1.*表为空/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, Buffer.alloc(14)]])), /PDP1.*记录尾部/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, record()], [big, record()]])), /PDP1.*布局未识别/);
  assert.throws(() => C.parsePdpCdb(cfdb([[little, record()], [big, Buffer.concat([record(), Buffer.from([1])])]])), /PDP1.*记录尾部/);

  const emptyTable = C.parsePdpCdb(cfdbEntries([
    [little, 2, Buffer.alloc(13)],
    [big, 2, Buffer.alloc(13)],
    [overrideHash, 0, 0],
  ]));
  assert.equal(emptyTable.overrideSetId, 0);
  assert.equal(emptyTable.clus0Records.length, 0);
  assert.equal(emptyTable.clus1Records.length, 0);
  assert.ok(emptyTable.sets.every((s) => s.clus0.isNoOp && s.clus1.isNoOp));

  const base = Array.from({ length: 12 }, (_, i) => ({
    domain: i < 6 ? 0 : 1, freqKhz: 384000 + i * 100000, levelIndex: i % 6,
    voltageMv: 800, exactFormulaMatch: true,
  }));
  const cdt = { state: 'STOCK', key7Enabled: false };
  for (const hints of [[], [1], [7]]) {
    const result = C.inferRunningSetDetailed(decoded.sets, base, base, {}, cdt, hints);
    assert.equal(result.setId, null);
    assert.match(result.summary, /无偏移候选无法区分/);
  }
  const emptyInferred = C.inferRunningSetDetailed(emptyTable.sets, base, base, {}, cdt, [1]);
  assert.equal(emptyInferred.setId, null);
  assert.match(emptyInferred.summary, /无偏移候选无法区分/);

  const compat = C.evaluateCompatibility({
    socModel: 'SM8850',
    isSm8850: true,
    pageSizeBytes: 4096,
    debugfsPath: '/sys/kernel/debug',
    debugfsPrivateNs: false,
    adjBackend: 'DEBUGFS',
    adjAvailable: true,
    adjSetNodePresent: true,
    adjError: null,
    sdamCpussIndex: 1,
    sdamGlobalIndex: 1,
    reg7151Hex: '99',
    pdpCdbPath: '/dev/block/by-name/pdp_cdb_b',
    pdpCdb: emptyTable,
    pdpCdbError: null,
    pdpFwPath: null,
    pdpHardwareLimits: null,
    pdpFwError: null,
    cdtStatus: cdt,
    scmiModuleAsset: null,
    scmiSource: 'ENERGY_MODEL',
    scmiError: null,
    scmiPoints: base,
  });
  assert.equal(compat.level, 'UNSUPPORTED');
  const cdbItem = compat.items.find((i) => i.id === 'pdp_cdb');
  assert.equal(cdbItem.status, 'FAIL');
  assert.match(cdbItem.summary, /原厂固件未配置任何 OEM 调压条目（空表）/);
  const lockItem = compat.items.find((i) => i.id === 'override_lock');
  assert.equal(lockItem.status, 'PASS');
  assert.match(lockItem.summary, /未锁定（0）/);
});

test('parseCprRails parses SM8850 rails, deltas, and Key 7 hint parity', () => {
  const raw = [
    'SLOT=_a',
    'SOC_MODEL=SM8850',
    'SOC_REV=2.0',
    'CDT_KEY7=1',
    'CPR_OK version=2 engine=v253 chip_ver=0x20000 cpr_rev=1 hash=552E44CBF4D549A99BA5B0C9F38B977A cpr_bin_entries=287 qfprom_regions=1 elapsed_us=35902',
    'RAIL id=0x104 name=VDDA func=1 aging=0 step_uv=4000 modes=2',
    'MODE id=0x104 idx=0 corner=14 vlvl=128 stock_hi=628 stock_lo=628 key7_hi=604 key7_lo=604 slt_uv=-25000',
    'MODE id=0x104 idx=1 corner=18 vlvl=256 stock_hi=668 stock_lo=668 key7_hi=656 key7_lo=656 slt_uv=-25000',
    'RAIL id=0x103 name=GFX func=4 aging=1 step_uv=4000 modes=2',
    'MODE id=0x103 idx=0 corner=3 vlvl=50 stock_hi=500 stock_lo=476 key7_hi=488 key7_lo=464 slt_uv=-10000',
    'MODE id=0x103 idx=1 corner=27 vlvl=452 stock_hi=1012 stock_lo=996 key7_hi=1000 key7_lo=984 slt_uv=-10000',
    'CPR_END elapsed_us=36530',
  ].join('\n');
  const parsed = C.parseCprRails(raw);
  assert.equal(parsed.slot, '_a');
  assert.equal(parsed.engine, 'v253');
  assert.equal(parsed.key7Active, true);
  assert.equal(parsed.affectedRailCount, 2);
  assert.equal(parsed.rails[0].minDeltaMv, -24);
  assert.equal(parsed.rails[0].maxDeltaMv, -12);
  assert.equal(parsed.rails[1].isClosedLoop, true);
  assert.equal(C.describeCprRail(0x104, 'VDDA').code, 'EBI');
  assert.equal(C.parseCprRails(raw, false).key7Active, false);
});

test('parseCprRails matches shared golden contract fixture', () => {
  const raw = fs.readFileSync(new URL('../../shared-fixtures/cpr-rails-golden.txt', import.meta.url), 'utf8');
  const expected = JSON.parse(
    fs.readFileSync(new URL('../../shared-fixtures/cpr-rails-expected.json', import.meta.url), 'utf8'),
  );
  const parsed = C.parseCprRails(raw);
  assert.equal(parsed.slot, expected.slot);
  assert.equal(parsed.socModel, expected.socModel);
  assert.equal(parsed.socRev, expected.socRev);
  assert.equal(parsed.engine, expected.engine);
  assert.equal(parsed.cprRev, expected.cprRev);
  assert.equal(parsed.cprHash, expected.cprHash);
  assert.equal(parsed.cprBinEntries, expected.cprBinEntries);
  assert.equal(parsed.qfpromRegions, expected.qfpromRegions);
  assert.equal(parsed.elapsedUs, expected.elapsedUs);
  assert.equal(parsed.key7Active, expected.key7Active);
  assert.equal(parsed.affectedRailCount, expected.affectedRailCount);
  assert.equal(C.parseCprRails(raw, false).key7Active, false);

  assert.equal(parsed.rails.length, expected.rails.length);
  expected.rails.forEach((expRail, idx) => {
    const actual = parsed.rails[idx];
    assert.equal(actual.id, expRail.id);
    assert.equal(actual.rawName, expRail.rawName);
    assert.equal(C.describeCprRail(actual.id, actual.rawName).code, expRail.code);
    assert.equal(actual.funcId, expRail.funcId);
    assert.equal(actual.isClosedLoop, expRail.isClosedLoop);
    assert.equal(actual.hasAgingSensor, expRail.hasAgingSensor);
    assert.equal(actual.stepUv, expRail.stepUv);
    assert.equal(actual.affectedLevels, expRail.affectedLevels);
    assert.equal(actual.minDeltaMv, expRail.minDeltaMv);
    assert.equal(actual.maxDeltaMv, expRail.maxDeltaMv);
    assert.equal(actual.minStockMv, expRail.minStockMv);
    assert.equal(actual.maxStockMv, expRail.maxStockMv);
    assert.equal(actual.minKey7Mv, expRail.minKey7Mv);
    assert.equal(actual.maxKey7Mv, expRail.maxKey7Mv);
    assert.equal(actual.levels.length, expRail.levels.length);
    expRail.levels.forEach((expLevel, lIdx) => {
      assert.deepEqual(actual.levels[lIdx], expLevel);
    });
  });
});

test('applyBaselineToSnapshot recomputes estimates, SCMI inference, diff rows, and rejects incomplete clusters', async () => {
  const fixturesDir = new URL('../../shared-fixtures/', import.meta.url);
  const rawStatus = fs.readFileSync(new URL('status-golden.txt', fixturesDir), 'utf8');
  const parsedOut = C.parseBackendOutput(rawStatus);
  const baselineCsv = parsedOut.blocks.BASELINE;
  assert.ok(baselineCsv, 'status-golden.txt must contain BASELINE block');

  const golden = await C.buildDeviceSnapshot(rawStatus);
  const withoutBaseline = C.enrichSnapshotHelpers({
    ...golden,
    baselineSource: 'NONE',
    baselinePoints: null,
    setEstimates: {},
    voltageDiffRows: [],
    bootSet: C.computeBootSetStatus({
      firstSdamIndex: golden.bootSet.firstSdamIndex,
      previousTargetIndex: golden.bootSet.previousTargetIndex,
      stagedThisBootIndex: golden.bootSet.stagedThisBootIndex,
      firmwareIndex: golden.bootSet.firmwareIndex,
    }),
  });

  const recomputed = C.applyBaselineToSnapshot(withoutBaseline, baselineCsv);
  assert.equal(recomputed.baselineSource, 'VOLTSET');
  assert.equal(recomputed.bootSet.scmiInferredIndex, golden.bootSet.scmiInferredIndex);
  assert.equal(recomputed.bootSet.scmiAmbiguousAcrossDriftModels, golden.bootSet.scmiAmbiguousAcrossDriftModels);
  assert.equal(recomputed.bootCpussIndex, golden.bootCpussIndex);
  assert.deepEqual(recomputed.setEstimates, golden.setEstimates);
  assert.deepEqual(recomputed.voltageDiffRows, golden.voltageDiffRows);
  assert.deepEqual(recomputed.compatibility, golden.compatibility);

  const onlyDomain0Csv = baselineCsv
    .split(/\r?\n/)
    .filter((line) => !line.startsWith('1,'))
    .join('\n');
  assert.throws(() => C.applyBaselineToSnapshot(withoutBaseline, onlyDomain0Csv), /原厂基线缺少完整的 CPU 集群数据/);
});

test('Release update parser matches Kotlin SemVer, URL allowlist, and digest rules', () => {
  assert.ok(C.compareSemVer('v0.6.13', '0.6.12') > 0);
  assert.equal(C.compareSemVer('v0.6.12', '0.6.12 (KSU WebUI)'), 0);
  assert.ok(C.compareSemVer('v0.6.12', 'v0.6.12-beta.1') > 0);
  assert.ok(C.compareSemVer('0.6.12-beta.10', '0.6.12-beta.2') > 0);
  assert.ok(C.compareSemVer('0.6.12-alpha', '0.6.12-beta') < 0);
  assert.equal(C.compareSemVer('1.2', '1.2.0'), 0);
  assert.equal(C.compareSemVer('0.6.12+build.1', '0.6.12+build.9'), 0);
  assert.ok(C.compareSemVer('0.6.11', '0.6.12') < 0);

  assert.equal(C.isTrustedReleaseUrl('https://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13'), true);
  assert.equal(C.isTrustedReleaseUrl('https://objects.githubusercontent.com/github-production-release-asset/1'), true);
  assert.equal(C.isTrustedReleaseUrl('https://release-assets.githubusercontent.com/asset/1'), true);
  assert.equal(C.isTrustedReleaseUrl('http://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13'), false);
  assert.equal(C.isTrustedReleaseUrl('https://github.com/evil-org/VoltSet/releases/download/v0.6.13/VoltSet.apk'), false);
  assert.equal(C.isTrustedReleaseUrl('https://evil.example.com/VoltSet.apk'), false);
  assert.equal(C.isTrustedReleaseUrl('https://user:pass@github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13'), false);
  assert.equal(C.isTrustedReleaseUrl('javascript:alert(1)'), false);

  const digestApk = '5236fcdfcd794431af673f955d444d157efac166d6f9d933e3e42fd20f4ddbb8';
  const digestZip = '667a61fab4b8fc4e884835f511d8fb1fe331a11b3cadfd3b87e44bb26bd740b9';
  const payload = JSON.stringify({
    tag_name: 'v0.6.13',
    name: 'VoltSet v0.6.13',
    draft: false,
    prerelease: false,
    published_at: '2026-12-25T10:00:00Z',
    html_url: 'https://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13',
    body: '## 更新\n- 支持检查更新',
    assets: [
      { name: 'evil.apk', browser_download_url: 'https://evil.example.com/evil.apk', size: 100 },
      {
        name: 'VoltSet-0.6.13.apk',
        browser_download_url: 'https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-0.6.13.apk',
        size: 3499122,
        digest: `sha256:${digestApk.toUpperCase()}`,
      },
      {
        name: 'VoltSet-KSU-v0.6.13.zip',
        browser_download_url: 'https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-KSU-v0.6.13.zip',
        size: 909366,
        digest: `sha256:${digestZip}`,
      },
    ],
  });

  const newer = C.parseGitHubRelease(payload, 'v0.6.12 (KSU WebUI)');
  assert.equal(newer.hasUpdate, true);
  assert.equal(newer.tagName, 'v0.6.13');
  assert.equal(newer.apkAsset.name, 'VoltSet-0.6.13.apk');
  assert.equal(newer.apkAsset.sha256, digestApk);
  assert.equal(newer.ksuZipAsset.name, 'VoltSet-KSU-v0.6.13.zip');
  assert.equal(newer.ksuZipAsset.sha256, digestZip);
  assert.equal(C.parseGitHubRelease(payload, '0.6.13').hasUpdate, false);
  assert.equal(C.parseGitHubRelease(payload, '__VOLTSET_VERSION__ (KSU WebUI)').hasUpdate, false);
  assert.throws(() => C.parseGitHubRelease(JSON.stringify({ tag_name: 'v0.6.13', draft: true }), '0.6.12'), /草稿/);
  assert.throws(() => C.parseGitHubRelease(JSON.stringify({ tag_name: 'v0.6.13-rc1', prerelease: true }), '0.6.12'), /预发布/);
});
