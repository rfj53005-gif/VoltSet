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
  assert.ok(Math.abs(delta.gpuMw - 42) < 0.01);

  const stats = C.summarizeQptSession([
    { cpuMidMw: 400, cpuLargeMw: 600, cpuTotalMw: 1000, gpuMw: 200, nspMw: 0, dtMs: 1000 },
    { cpuMidMw: 700, cpuLargeMw: 900, cpuTotalMw: 1600, gpuMw: 400, nspMw: 0, dtMs: 2000 },
  ]);
  assert.equal(stats.sampleCount, 2);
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

  // CDT Key 7 active or corrupt CDT must refuse inference.
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, sltCdt), null);
  assert.equal(C.inferRunningSetFromScmi(snap.pdpCdb.sets, liveSet6, snap.baselinePoints, snap.setEstimates, corruptCdt), null);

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
    bootSet: C.computeBootSetStatus({ firstSdamIndex: 1, previousTargetIndex: 6, stagedThisBootIndex: null, firmwareIndex: null, scmiInferredIndex: 6 }),
  });
  const report = C.formatTextReport(scmiSnap, 'v0.6.2');
  assert.match(report, /开机档推定=6\(SCMI实测\)/);
  assert.match(report, /SCMI核对=6/);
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
    enabled: true, targetSet: 6, pdpCdbSha256: hash,
  });
  assert.deepEqual(C.parseAutoRestoreConfig(cfgText), { enabled: true, targetSet: 6, pdpCdbSha256: null });
  assert.deepEqual(C.parseAutoRestoreConfig(''), { enabled: false, targetSet: null, pdpCdbSha256: null });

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

test('QPT parses TEMP_CPU_MC, serializes 12-col CSV, and stays compatible with 9-col CSV', () => {
  const s1 = C.parseQptStreamFrame('QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:100000\tTEMP_CPU_MC=41500');
  const s2 = C.parseQptStreamFrame(
    'QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:500000\tFREQ_CPU0_KHZ=1800000\tFREQ_CPU1_KHZ=2400000\tTEMP_CPU_MC=43250',
  );
  assert.equal(s1.cpuTempC, 41.5);
  assert.equal(s2.cpuTempC, 43.25);

  const delta = C.computeQptDelta(s1, s2);
  assert.equal(delta.cpuTempC, 43.25);
  const stats = C.summarizeQptSession([
    delta,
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
