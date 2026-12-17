  // ---- QPT Power Monitor ----
  function parseRailVoltage(value) {
    const colon = value.indexOf(':');
    if (colon <= 0) return null;
    const validMv = Number.parseInt(value.slice(0, colon).trim(), 10);
    const setMv = Number.parseInt(value.slice(colon + 1).trim(), 10);
    if (!Number.isFinite(validMv) || !Number.isFinite(setMv)) return null;
    if (setMv < 300 || setMv > 1500) return null;
    if (validMv !== 0 && (validMv < 300 || validMv > 1500)) return null;
    return { validMv, setMv };
  }

  function parseQptStreamFrame(line) {
    const match = /^QPT_SAMPLE_NS=([0-9]+)\t/.exec(line);
    if (!match) return null;
    const timestampNs = Number(match[1]);
    if (!Number.isFinite(timestampNs) || timestampNs <= 0) return null;
    const sample = parseQptSample(line.slice(match[0].length).replace(/\t/g, '\n'), timestampNs);
    return (Object.keys(sample.energyUjByRail).length || sample.voltages) ? sample : null;
  }

  function parseQptSample(output, timestampNs) {
    const energyUjByRail = Object.create(null);
    const powerUwByRail = Object.create(null);
    let cpu0FreqKhz = 0;
    let cpu1FreqKhz = 0;
    let gpuFreqHz = 0;
    let cpuTempC = null;
    const voltMap = {};
    let coreStatuses = [];
    for (const rawLine of String(output || '').split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line) continue;
      const eq = line.indexOf('=');
      if (eq <= 0) continue;
      const key = line.slice(0, eq).trim();
      const value = line.slice(eq + 1).trim();
      if (key === 'QPT_RAIL' || key === 'QPT_POWER_UW') {
        const colon = value.indexOf(':');
        if (colon > 0) {
          const rail = value.slice(0, colon).trim();
          const raw = value.slice(colon + 1).trim();
          if (!/^[0-9]+$/.test(raw)) continue;
          const num = Number(raw);
          if (rail && !rail.startsWith('debug-') && Number.isFinite(num) && num >= 0) {
            if (key === 'QPT_RAIL') energyUjByRail[rail] = num;
            else powerUwByRail[rail] = num;
          }
        }
      } else if (key === 'FREQ_CPU0_KHZ') {
        const n = Number.parseInt(value, 10);
        if (Number.isFinite(n) && n > 0) cpu0FreqKhz = n;
      } else if (key === 'FREQ_CPU1_KHZ') {
        const n = Number.parseInt(value, 10);
        if (Number.isFinite(n) && n > 0) cpu1FreqKhz = n;
      } else if (key === 'FREQ_GPU_HZ') {
        const n = Number.parseInt(value, 10);
        if (Number.isFinite(n) && n > 0) gpuFreqHz = n;
      } else if (key === 'TEMP_CPU_MC') {
        const mc = Number(value);
        if (Number.isFinite(mc) && mc >= 1000 && mc <= 130000) cpuTempC = mc / 1000.0;
      } else if (key === 'VOLT_APC0_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.apc0 = v;
      } else if (key === 'VOLT_APC1_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.apc1 = v;
      } else if (key === 'VOLT_AMX0_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.amx0 = v;
      } else if (key === 'VOLT_AMX1_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.amx1 = v;
      } else if (key === 'VOLT_GFX_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.gfx = v;
      } else if (key === 'VOLT_CX_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.cx = v;
      } else if (key === 'VOLT_MX_MV') {
        const v = parseRailVoltage(value); if (v) voltMap.mx = v;
      } else if (key === 'CPU_CORES') {
        const tokens = value.split(',');
        coreStatuses = [];
        for (let i = 0; i < tokens.length && i < 8; i++) {
          const tok = tokens[i].trim().toLowerCase();
          if (tok === 'off') coreStatuses.push({ coreId: i, online: false, loadPct: null });
          else if (tok === 'on') coreStatuses.push({ coreId: i, online: true, loadPct: null });
          else if (/^[0-9]+$/.test(tok)) {
            const pct = Number.parseInt(tok, 10);
            if (pct >= 0 && pct <= 100) coreStatuses.push({ coreId: i, online: true, loadPct: pct });
          }
        }
      }
    }
    const voltages = Object.keys(voltMap).length ? voltMap : null;
    return { timestampNs, energyUjByRail, powerUwByRail, cpu0FreqKhz, cpu1FreqKhz, gpuFreqHz, cpuTempC, voltages, coreStatuses };
  }

  function computeQptDelta(prev, curr) {
    const dtNs = curr.timestampNs - prev.timestampNs;
    if (!Number.isFinite(dtNs) || dtNs < 50000000) return null;
    const railPowerMw = (name) => {
      const e1 = prev.energyUjByRail[name];
      const e2 = curr.energyUjByRail[name];
      if (e1 === undefined || e2 === undefined || e2 < e1) return null;
      if (e2 === e1) {
        const uw = curr.powerUwByRail && curr.powerUwByRail[name];
        if (uw !== undefined && uw > 0) return uw / 1000.0;
      }
      return ((e2 - e1) * 1000000.0) / dtNs;
    };
    const cpuMidMw = railPowerMw('cpu-m');
    const cpuLargeMw = railPowerMw('cpu-l');
    const gpuMw = railPowerMw('gpu');
    const nspMw = railPowerMw('nsp');
    if (cpuMidMw === null && cpuLargeMw === null && gpuMw === null && nspMw === null && !curr.voltages) return null;
    const cpuTotalMw = cpuMidMw === null || cpuLargeMw === null ? null : cpuMidMw + cpuLargeMw;
    const socTotalMw = [cpuMidMw, cpuLargeMw, gpuMw, nspMw].some(Number.isFinite)
      ? (cpuMidMw || 0) + (cpuLargeMw || 0) + (gpuMw || 0) + (nspMw || 0) : null;
    return {
      cpuMidMw,
      cpuLargeMw,
      gpuMw,
      nspMw,
      cpuTotalMw,
      socTotalMw,
      dtMs: Math.trunc(dtNs / 1000000),
      cpu0FreqKhz: curr.cpu0FreqKhz || 0,
      cpu1FreqKhz: curr.cpu1FreqKhz || 0,
      gpuFreqHz: curr.gpuFreqHz || 0,
      cpuTempC: curr.cpuTempC !== undefined ? curr.cpuTempC : null,
      voltages: curr.voltages || null,
      coreStatuses: Array.isArray(curr.coreStatuses) ? curr.coreStatuses : [],
    };
  }

  function createQptSessionTracker(maxSamples = 600) {
    const cap = maxSamples > 0 ? maxSamples : 0;
    const ring = cap > 0 ? new Array(cap) : null;
    let head = 0;
    let count = 0;
    let totalMs = 0;
    let evictions = 0;
    let zeroSocStreak = 0;

    const makeMetric = () => ({ sum: 0, weight: 0 });
    const metrics = {
      cpuMid: makeMetric(),
      cpuLarge: makeMetric(),
      gpu: makeMetric(),
      nsp: makeMetric(),
      cpu0Mhz: makeMetric(),
      cpu1Mhz: makeMetric(),
      cpuTempC: makeMetric(),
    };

    const addVal = (m, v, w) => {
      if (v === null || v === undefined) return;
      m.sum += v * w;
      m.weight += w;
    };
    const subVal = (m, v, w) => {
      if (v === null || v === undefined) return;
      m.weight -= w;
      if (m.weight <= 0) {
        m.weight = 0;
        m.sum = 0;
      } else {
        m.sum = Math.max(0, m.sum - v * w);
      }
    };
    const meanOf = (m) => (m.weight > 0 ? m.sum / m.weight : null);

    let completeCpuSamples = 0;
    const hasCpuPair = (s) =>
      Number.isFinite(s.dtMs) && s.dtMs > 0 &&
      Number.isFinite(s.cpuMidMw) && s.cpuMidMw >= 0 &&
      Number.isFinite(s.cpuLargeMw) && s.cpuLargeMw >= 0;

    const addMetrics = (s) => {
      const w = Math.max(s.dtMs || 0, 1);
      totalMs += w;
      if (hasCpuPair(s)) {
        completeCpuSamples++;
        addVal(metrics.cpuMid, s.cpuMidMw, w);
        addVal(metrics.cpuLarge, s.cpuLargeMw, w);
        addVal(metrics.cpu0Mhz, s.cpu0FreqKhz > 0 ? s.cpu0FreqKhz / 1000.0 : null, w);
        addVal(metrics.cpu1Mhz, s.cpu1FreqKhz > 0 ? s.cpu1FreqKhz / 1000.0 : null, w);
        addVal(metrics.cpuTempC, s.cpuTempC, w);
      }
      addVal(metrics.gpu, s.gpuMw, w);
      addVal(metrics.nsp, s.nspMw, w);
    };

    const subMetrics = (s) => {
      const w = Math.max(s.dtMs || 0, 1);
      totalMs = Math.max(0, totalMs - w);
      if (hasCpuPair(s)) {
        completeCpuSamples--;
        subVal(metrics.cpuMid, s.cpuMidMw, w);
        subVal(metrics.cpuLarge, s.cpuLargeMw, w);
        subVal(metrics.cpu0Mhz, s.cpu0FreqKhz > 0 ? s.cpu0FreqKhz / 1000.0 : null, w);
        subVal(metrics.cpu1Mhz, s.cpu1FreqKhz > 0 ? s.cpu1FreqKhz / 1000.0 : null, w);
        subVal(metrics.cpuTempC, s.cpuTempC, w);
      }
      subVal(metrics.gpu, s.gpuMw, w);
      subVal(metrics.nsp, s.nspMw, w);
    };

    const clearMetrics = () => {
      completeCpuSamples = 0;
      for (const m of Object.values(metrics)) {
        m.sum = 0;
        m.weight = 0;
      }
    };

    const resync = () => {
      totalMs = 0;
      evictions = 0;
      clearMetrics();
      for (let i = 0; i < count; i++) {
        addMetrics(ring[(head + i) % cap]);
      }
    };

    const snapshot = () => {
      if (count === 0) return null;
      const avgCpu0MhzRaw = meanOf(metrics.cpu0Mhz);
      const avgCpu1MhzRaw = meanOf(metrics.cpu1Mhz);
      return {
        sampleCount: count,
        elapsedSec: totalMs / 1000.0,
        avgCpuMidMw: meanOf(metrics.cpuMid),
        avgCpuLargeMw: meanOf(metrics.cpuLarge),
        avgCpuTotalMw: completeCpuSamples ? meanOf(metrics.cpuMid) + meanOf(metrics.cpuLarge) : null,
        completeCpuSamples,
        completeCpuSec: metrics.cpuMid.weight / 1000.0,
        avgGpuMw: meanOf(metrics.gpu),
        avgNspMw: meanOf(metrics.nsp),
        avgCpu0Mhz: avgCpu0MhzRaw !== null ? Math.round(avgCpu0MhzRaw) : 0,
        avgCpu1Mhz: avgCpu1MhzRaw !== null ? Math.round(avgCpu1MhzRaw) : 0,
        avgCpuTempC: meanOf(metrics.cpuTempC),
      };
    };

    return {
      add(sample) {
        if (cap > 0) {
          if (count >= cap) {
            const evicted = ring[head];
            ring[head] = sample;
            head = (head + 1) % cap;
            subMetrics(evicted);
            evictions++;
          } else {
            ring[(head + count) % cap] = sample;
            count++;
          }
          addMetrics(sample);
          if (evictions >= cap) resync();
        } else {
          count++;
          addMetrics(sample);
        }
        zeroSocStreak = Number.isFinite(sample.socTotalMw) && sample.socTotalMw <= 0.001 ? zeroSocStreak + 1 : 0;
        return snapshot();
      },
      snapshot,
      recentHistory(limit = 60) {
        if (!ring || limit <= 0 || count === 0) return [];
        const n = Math.min(count, limit);
        const start = count - n;
        const out = new Array(n);
        for (let i = 0; i < n; i++) out[i] = ring[(head + start + i) % cap];
        return out;
      },
      isFrozen() {
        return zeroSocStreak >= 3;
      },
      clear() {
        head = 0;
        count = 0;
        totalMs = 0;
        evictions = 0;
        zeroSocStreak = 0;
        if (ring) ring.fill(undefined);
        clearMetrics();
      },
    };
  }

  function summarizeQptSession(samples) {
    if (!samples || !samples.length) return null;
    const tracker = createQptSessionTracker(0);
    for (const s of samples) tracker.add(s);
    return tracker.snapshot();
  }

  function buildSavedPowerRecord(setId, stats, recordedAtMs) {
    if (!stats || !Number.isInteger(stats.completeCpuSamples) || stats.completeCpuSamples < 3 ||
        !Number.isFinite(stats.completeCpuSec) || stats.completeCpuSec <= 0 ||
        ![stats.avgCpuMidMw, stats.avgCpuLargeMw, stats.avgCpuTotalMw].every(Number.isFinite)) return null;
    return {
      setId,
      sampleCount: stats.completeCpuSamples,
      elapsedSec: Math.max(1, Math.round(stats.completeCpuSec)),
      avgCpuMidMw: Math.round(stats.avgCpuMidMw),
      avgCpuLargeMw: Math.round(stats.avgCpuLargeMw),
      avgCpuTotalMw: Math.round(stats.avgCpuTotalMw),
      avgGpuMw: Math.round(stats.avgGpuMw || 0),
      avgNspMw: Math.round(stats.avgNspMw || 0),
      recordedAtMs,
      avgCpu0Mhz: stats.avgCpu0Mhz || 0,
      avgCpu1Mhz: stats.avgCpu1Mhz || 0,
      avgCpuTempC: stats.avgCpuTempC !== null && stats.avgCpuTempC !== undefined ? stats.avgCpuTempC : null,
    };
  }

  function serializePowerRecords(recordsMap) {
    return Object.values(recordsMap || {})
      .sort((a, b) => a.setId - b.setId)
      .map((r) => {
        const tempDeci = r.avgCpuTempC !== null && r.avgCpuTempC !== undefined ? Math.round(r.avgCpuTempC * 10) : -1;
        return [
          r.setId,
          r.sampleCount,
          r.elapsedSec,
          r.avgCpuMidMw,
          r.avgCpuLargeMw,
          r.avgCpuTotalMw,
          r.avgGpuMw,
          r.avgNspMw,
          r.recordedAtMs,
          r.avgCpu0Mhz || 0,
          r.avgCpu1Mhz || 0,
          tempDeci,
        ].join(',');
      })
      .join('\n');
  }

  function deserializePowerRecords(raw) {
    const map = {};
    if (!raw || !String(raw).trim()) return map;
    for (const line of String(raw).split(/\r?\n/)) {
      const cols = line.trim().split(',');
      if (cols.length < 9) continue;
      const setId = Number.parseInt(cols[0], 10);
      const sampleCount = Number.parseInt(cols[1], 10);
      const elapsedSec = Number.parseInt(cols[2], 10);
      const mid = Number.parseInt(cols[3], 10);
      const large = Number.parseInt(cols[4], 10);
      const total = Number.parseInt(cols[5], 10);
      const gpu = Number.parseInt(cols[6], 10);
      const nsp = Number.parseInt(cols[7], 10);
      const ts = Number.parseInt(cols[8], 10);
      if (
        !(setId >= 1 && setId <= 7) ||
        !(sampleCount > 0) ||
        !(elapsedSec > 0) ||
        [mid, large, total, gpu, nsp].some((x) => !Number.isFinite(x) || x < 0)
      ) {
        continue;
      }
      const cpu0Mhz = cols.length >= 12 ? Math.max(0, Number.parseInt(cols[9], 10) || 0) : 0;
      const cpu1Mhz = cols.length >= 12 ? Math.max(0, Number.parseInt(cols[10], 10) || 0) : 0;
      const tempDeci = cols.length >= 12 ? Number.parseInt(cols[11], 10) : -1;
      const avgCpuTempC = Number.isFinite(tempDeci) && tempDeci >= 0 ? tempDeci / 10.0 : null;
      map[setId] = {
        setId,
        sampleCount,
        elapsedSec,
        avgCpuMidMw: mid,
        avgCpuLargeMw: large,
        avgCpuTotalMw: total,
        avgGpuMw: gpu,
        avgNspMw: nsp,
        recordedAtMs: Number.isFinite(ts) && ts >= 0 ? ts : 0,
        avgCpu0Mhz: cpu0Mhz,
        avgCpu1Mhz: cpu1Mhz,
        avgCpuTempC,
      };
    }
    return map;
  }
