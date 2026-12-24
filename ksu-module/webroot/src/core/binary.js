  const CFDB_MAGIC = 0x0003dbcf;
  const CFDB_HEADER_SIZE = 16;
  const CFDB_ENTRY_SIZE = 16;
  const DCVS_RECORD_SIZE = 0x9c;
  const SENTINEL_CORNER = 0x7fffffff;
  const PDP_CDB_RECORD_SIZE = 13;
  const HASH_OVERRIDE = 0xb47a3c0b;
  const HASH_CLUS0 = 0x0e675698;
  const HASH_CLUS1 = 0x7ac09099;

  function u16Le(bytes, offset) {
    return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
  }

  function i16Le(bytes, offset) {
    const v = u16Le(bytes, offset);
    return (v & 0x8000) !== 0 ? v - 0x10000 : v;
  }

  function u32Le(bytes, offset) {
    return (
      (bytes[offset] & 0xff) |
      ((bytes[offset + 1] & 0xff) << 8) |
      ((bytes[offset + 2] & 0xff) << 16) |
      ((bytes[offset + 3] & 0xff) << 24)
    ) >>> 0;
  }

  function parseBackendOutput(output) {
    const values = Object.create(null);
    const blocks = Object.create(null);
    let activeBlock = null;
    let linesBuf = [];
    for (const rawLine of String(output || '').split(/\r?\n/)) {
      if (activeBlock !== null) {
        if (rawLine === `${activeBlock}_END`) {
          blocks[activeBlock] = linesBuf.join('\n') + (linesBuf.length ? '\n' : '');
          linesBuf = [];
          activeBlock = null;
        } else {
          linesBuf.push(rawLine);
        }
      } else {
        const eq = rawLine.indexOf('=');
        if (eq > 0) {
          values[rawLine.slice(0, eq)] = rawLine.slice(eq + 1);
        } else if (rawLine.endsWith('_BEGIN')) {
          activeBlock = rawLine.slice(0, -'_BEGIN'.length);
        }
      }
    }
    return { values, blocks };
  }

  function base64ToBytes(b64) {
    const clean = String(b64 || '').replace(/\s+/g, '');
    if (!clean) return new Uint8Array(0);
    if (typeof Buffer === 'function' && typeof process !== 'undefined' && process.versions && process.versions.node) {
      return new Uint8Array(Buffer.from(clean, 'base64'));
    }
    const bin = atob(clean);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  }

  async function gunzipBytes(bytes) {
    if (typeof process !== 'undefined' && process.versions && process.versions.node) {
      // eslint-disable-next-line global-require
      const zlib = require('zlib');
      return new Uint8Array(zlib.gunzipSync(bytes));
    }
    if (typeof DecompressionStream === 'function') {
      const ds = new DecompressionStream('gzip');
      const stream = new Blob([bytes]).stream().pipeThrough(ds);
      const buf = await new Response(stream).arrayBuffer();
      return new Uint8Array(buf);
    }
    throw new Error('当前环境缺少 gzip 解压支持');
  }

  async function decodeBlockBytes(blocks, gzKey, rawKey) {
    if (blocks[gzKey]) {
      const compressed = base64ToBytes(blocks[gzKey]);
      return gunzipBytes(compressed);
    }
    if (blocks[rawKey]) {
      return base64ToBytes(blocks[rawKey]);
    }
    return null;
  }

  // ---- CFDB v3 ----
  function locateCfdb(bytes, label) {
    if (u32Le(bytes, 0) === CFDB_MAGIC) {
      return { cfdbOffset: 0, cfdbLength: bytes.length };
    }
    if (
      bytes.length < 52 ||
      bytes[0] !== 0x7f ||
      bytes[1] !== 0x45 ||
      bytes[2] !== 0x4c ||
      bytes[3] !== 0x46 ||
      bytes[4] !== 1 ||
      bytes[5] !== 1
    ) {
      throw new Error(`无法识别的 ${label} 格式（非 ELF32 LE 且非 CFDB）`);
    }
    const phoff = u32Le(bytes, 28);
    const phentsize = u16Le(bytes, 42);
    const phnum = u16Le(bytes, 44);
    if (phentsize < 32 || phoff + phnum * phentsize > bytes.length) {
      throw new Error('ELF32 Program Header 越界');
    }
    for (let i = 0; i < phnum; i++) {
      const ph = phoff + i * phentsize;
      const pType = u32Le(bytes, ph);
      if (pType !== 1) continue;
      const offset = u32Le(bytes, ph + 4);
      const filesz = u32Le(bytes, ph + 16);
      if (filesz < CFDB_HEADER_SIZE || offset + filesz > bytes.length) continue;
      if (u32Le(bytes, offset) === CFDB_MAGIC) {
        return { cfdbOffset: offset, cfdbLength: filesz };
      }
    }
    throw new Error('ELF32 中未找到包含 CFDB v3 的 PT_LOAD 段');
  }

  function parseCfdb(bytes, label, maxEntryCount = 16384) {
    if (!bytes || bytes.length < CFDB_HEADER_SIZE) {
      throw new Error(`${label} 数据长度不足 (${bytes ? bytes.length : 0} B)`);
    }
    const { cfdbOffset, cfdbLength } = locateCfdb(bytes, label);
    if (cfdbOffset < 0 || cfdbLength < CFDB_HEADER_SIZE || cfdbOffset + cfdbLength > bytes.length) {
      throw new Error(`CFDB 段边界异常 (offset=${cfdbOffset}, len=${cfdbLength}, total=${bytes.length})`);
    }
    if (u32Le(bytes, cfdbOffset) !== CFDB_MAGIC) {
      throw new Error('缺少 CFDB v3 魔数');
    }
    const entryCount = u32Le(bytes, cfdbOffset + 4);
    if (entryCount > maxEntryCount) {
      throw new Error(`CFDB 目录项数量异常 (${entryCount})`);
    }
    if (CFDB_HEADER_SIZE + entryCount * CFDB_ENTRY_SIZE > cfdbLength) {
      throw new Error('CFDB 目录表超出段长度');
    }
    const entries = [];
    for (let i = 0; i < entryCount; i++) {
      const base = cfdbOffset + CFDB_HEADER_SIZE + i * CFDB_ENTRY_SIZE;
      const hash = u32Le(bytes, base);
      const valueOrOffset = u32Le(bytes, base + 4);
      const typeAndSize = u32Le(bytes, base + 8);
      entries.push({
        hash,
        valueOrOffset,
        type: typeAndSize & 0xff,
        size: typeAndSize >>> 8,
      });
    }
    return {
      entries,
      sliceBlob(entry) {
        const rel = entry.valueOrOffset;
        if (entry.size < 0 || rel + entry.size > cfdbLength) {
          throw new Error(`CFDB Blob 越界 (rel=${rel}, size=${entry.size})`);
        }
        return bytes.subarray(cfdbOffset + rel, cfdbOffset + rel + entry.size);
      },
    };
  }

  // ---- pdp_cdb ----
  function adjustModeFromCode(code) {
    if (code === 1) return 'FREQ';
    if (code === 2) return 'PSTATE';
    if (code === 3) return 'ALL';
    return 'UNKNOWN';
  }

  function parseRecords(blob, label) {
    const out = [];
    let pos = 0;
    while (pos + PDP_CDB_RECORD_SIZE <= blob.length) {
      const setId = u32Le(blob, pos);
      if (setId === 0) break;
      if (setId > 0x7fffffff) throw new Error(`${label} OEM Set 编号无法识别（偏移 ${pos}）`);
      const rawModeCode = blob[pos + 4] & 0xff;
      const mode = adjustModeFromCode(rawModeCode);
      if (mode === 'UNKNOWN') throw new Error(`${label} OEM Set 条目模式无法识别（偏移 ${pos}，mode=${rawModeCode}）`);
      const value = u32Le(blob, pos + 5);
      const cxMv = i16Le(blob, pos + 9);
      const mxMv = i16Le(blob, pos + 11);
      out.push({
        setId,
        mode,
        rawModeCode,
        value,
        cxMv,
        mxMv,
      });
      pos += PDP_CDB_RECORD_SIZE;
    }
    const validEmptyTable = out.length === 0 && blob.length >= PDP_CDB_RECORD_SIZE && blob.length % PDP_CDB_RECORD_SIZE === 0;
    const validTail = !blob.subarray(pos).some((v) => v !== 0);
    if ((!out.length && !validEmptyTable) || !validTail) {
      throw new Error(`${label} OEM Set 表为空或包含无法识别的记录尾部`);
    }
    return out;
  }

  function summarizeClusterSet(cluster, records) {
    let allCx = 0;
    let allMx = 0;
    const specifics = new Map();
    for (const rec of records) {
      if (rec.mode === 'ALL') {
        allCx += rec.cxMv;
        allMx += rec.mxMv;
      } else if (rec.mode === 'FREQ' || rec.mode === 'PSTATE') {
        const key = `${rec.mode}:${rec.value}`;
        const prev = specifics.get(key);
        if (!prev) {
          specifics.set(key, { mode: rec.mode, value: rec.value, cx: rec.cxMv, mx: rec.mxMv });
        } else {
          prev.cx += rec.cxMv;
          prev.mx += rec.mxMv;
        }
      }
    }
    const modeOrder = { FREQ: 1, PSTATE: 2 };
    const entries = Array.from(specifics.values())
      .sort((a, b) => (modeOrder[a.mode] - modeOrder[b.mode]) || (a.value - b.value))
      .map((item) => ({
        mode: item.mode,
        value: item.value,
        rawDeltaCxMv: item.cx,
        rawDeltaMxMv: item.mx,
        effectiveCxMv: allCx + item.cx,
        effectiveMxMv: allMx + item.mx,
      }));
    let minCx = allCx;
    let maxCx = allCx;
    let minMx = allMx;
    let maxMx = allMx;
    for (const e of entries) {
      if (e.effectiveCxMv < minCx) minCx = e.effectiveCxMv;
      if (e.effectiveCxMv > maxCx) maxCx = e.effectiveCxMv;
      if (e.effectiveMxMv < minMx) minMx = e.effectiveMxMv;
      if (e.effectiveMxMv > maxMx) maxMx = e.effectiveMxMv;
    }
    return {
      cluster,
      allCxMv: allCx,
      allMxMv: allMx,
      entries,
      minCxMv: minCx,
      maxCxMv: maxCx,
      minMxMv: minMx,
      maxMxMv: maxMx,
      isUniform: entries.length === 0,
      isNoOp: minCx === 0 && maxCx === 0 && minMx === 0 && maxMx === 0,
      predictedCxOffsetForFreq(freqKhz) {
        const exact = entries.find((e) => e.mode === 'FREQ' && e.value === freqKhz);
        return exact ? exact.effectiveCxMv : allCx;
      },
      predictedCxOffsetForBin(freqKhz, levelIndex) {
        let delta = allCx;
        for (const e of entries) {
          if (e.mode === 'FREQ' && e.value === freqKhz) delta += e.rawDeltaCxMv;
          else if (e.mode === 'PSTATE' && e.value === levelIndex) delta += e.rawDeltaCxMv;
        }
        return delta;
      },
    };
  }

  function parsePdpCdb(bytes) {
    const doc = parseCfdb(bytes, 'pdp_cdb', 4096);
    let overrideSetId = null;
    for (const entry of doc.entries) {
      if (entry.hash === HASH_OVERRIDE && entry.type === 0) overrideSetId = entry.valueOrOffset;
    }
    function readCluster(hash, label) {
      const entries = doc.entries.filter((e) => e.hash === hash);
      if (entries.length !== 1 || entries[0].type !== 2) {
        throw new Error(`${label} OEM Set 表缺失或布局未识别`);
      }
      return parseRecords(doc.sliceBlob(entries[0]), label);
    }
    const clus0Records = readCluster(HASH_CLUS0, 'PDP0');
    const clus1Records = readCluster(HASH_CLUS1, 'PDP1');
    const idSet = new Set([1, 2, 3, 4, 5, 6, 7]);
    for (const r of clus0Records) if (r.setId > 0) idSet.add(r.setId);
    for (const r of clus1Records) if (r.setId > 0) idSet.add(r.setId);
    const observedIds = Array.from(idSet).sort((a, b) => a - b);

    const sets = observedIds.map((setId) => {
      const c0 = summarizeClusterSet(0, clus0Records.filter((r) => r.setId === setId));
      const c1 = summarizeClusterSet(1, clus1Records.filter((r) => r.setId === setId));
      let tag = 'CURVE';
      if (setId === 1 || (c0.isNoOp && c1.isNoOp)) tag = 'DEFAULT';
      else if (c0.isUniform && c1.isUniform) tag = 'UNIFORM';
      return {
        setId,
        clus0: c0,
        clus1: c1,
        tag,
        isAggressive: Math.min(c0.minCxMv, c1.minCxMv) <= -20,
        predictedCxOffsetForFreq(cluster, freqKhz) {
          if (cluster === 0) return c0.predictedCxOffsetForFreq(freqKhz);
          if (cluster === 1) return c1.predictedCxOffsetForFreq(freqKhz);
          return null;
        },
        predictedCxOffsetForBin(cluster, freqKhz, levelIndex) {
          if (cluster === 0) return c0.predictedCxOffsetForBin(freqKhz, levelIndex);
          if (cluster === 1) return c1.predictedCxOffsetForBin(freqKhz, levelIndex);
          return null;
        },
      };
    });
    return { overrideSetId, clus0Records, clus1Records, sets };
  }

  // ---- pdp firmware limits ----
  function parseDcvsBlob(blob) {
    const count = Math.floor(blob.length / DCVS_RECORD_SIZE);
    if (count < 2) return null;
    const tailOffset = (count - 1) * DCVS_RECORD_SIZE;
    if (u32Le(blob, tailOffset) !== SENTINEL_CORNER) return null;
    const entries = [];
    for (let i = 0; i < count - 1; i++) {
      const base = i * DCVS_RECORD_SIZE;
      const corner = u32Le(blob, base);
      if (corner < 1 || corner > 2048) return null;
      const flags = [];
      for (let bit = 0; bit < 8; bit++) {
        const rawFlag = blob[base + 6 + bit] & 0xff;
        if (rawFlag !== 0 && rawFlag !== 1) return null;
        flags.push(rawFlag === 1);
      }
      const freqKhz = u32Le(blob, base + 0x10);
      if (freqKhz < 100000 || freqKhz > 7000000) return null;
      const cxCeilMv = i16Le(blob, base + 0x7c);
      const cxFloorMv = i16Le(blob, base + 0x7e);
      if (cxFloorMv < 300 || cxFloorMv > 1600 || cxCeilMv < cxFloorMv || cxCeilMv > 1600) return null;
      const olvAcdMarginMv = i16Le(blob, base + 0x84);
      const mxCeilMv = i16Le(blob, base + 0x8c);
      const mxFloorMv = i16Le(blob, base + 0x8e);
      entries.push({
        corner,
        enableFlags: flags,
        limit: { freqKhz, cxFloorMv, cxCeilMv, olvAcdMarginMv, mxFloorMv, mxCeilMv },
      });
    }
    return { entries };
  }

  function parsePdpFirmware(bytes) {
    const doc = parseCfdb(bytes, 'pdp', 16384);
    const seen = new Set();
    const tables = [];
    for (const entry of doc.entries) {
      if (entry.type !== 2 || entry.size < 2 * DCVS_RECORD_SIZE || entry.size % DCVS_RECORD_SIZE !== 0) continue;
      if (seen.has(entry.valueOrOffset)) continue;
      seen.add(entry.valueOrOffset);
      const table = parseDcvsBlob(doc.sliceBlob(entry));
      if (table) tables.push(table);
    }
    if (!tables.length) {
      throw new Error('pdp 固件中未找到有效的 DCVS 硬件限位表');
    }
    return tables;
  }

  function buildLimitCandidate(matchedEntries, sortedPoints, extraCount) {
    let inBounds = 0;
    for (let i = 0; i < matchedEntries.length; i++) {
      const lim = matchedEntries[i].limit;
      const mv = sortedPoints[i].voltageMv;
      if (mv > 0 && mv >= lim.cxFloorMv && mv <= lim.cxCeilMv) inBounds++;
    }
    const limits = matchedEntries.map((e) => e.limit);
    return {
      limits,
      signature: limits.map((l) => `${l.cxFloorMv}:${l.cxCeilMv}`).join('|'),
      inBoundsCount: inBounds,
      extraCount,
    };
  }

  function resolveUnambiguous(candidates, domain, exactTableMatch) {
    if (!candidates.length) return null;
    const minExtra = Math.min(...candidates.map((c) => c.extraCount));
    const narrowest = candidates.filter((c) => c.extraCount === minExtra);
    const bestInBounds = Math.max(...narrowest.map((c) => c.inBoundsCount));
    const top = narrowest.filter((c) => c.inBoundsCount === bestInBounds);
    const sig = top[0].signature;
    if (top.some((c) => c.signature !== sig)) return null;
    const limitsByFreqKhz = new Map();
    for (const lim of top[0].limits) limitsByFreqKhz.set(lim.freqKhz, lim);
    return { domain, exactTableMatch, limitsByFreqKhz };
  }

  function matchClusterLimits(tables, domain, clusterPoints) {
    if (!clusterPoints.length || !tables.length) return null;
    const sortedPoints = clusterPoints.slice().sort((a, b) => a.freqKhz - b.freqKhz);
    const targetFreqs = sortedPoints.map((p) => p.freqKhz);
    const targetKey = targetFreqs.join(',');

    const exactCandidates = [];
    for (const table of tables) {
      for (let flexId = 0; flexId < 8; flexId++) {
        const active = table.entries.filter((e) => e.enableFlags[flexId]);
        if (active.map((e) => e.limit.freqKhz).join(',') !== targetKey) continue;
        exactCandidates.push(buildLimitCandidate(active, sortedPoints, 0));
      }
    }
    const exactResolved = resolveUnambiguous(exactCandidates, domain, true);
    if (exactResolved) return exactResolved;
    if (exactCandidates.length) return null;

    const subsetCandidates = [];
    for (const table of tables) {
      for (let flexId = 0; flexId < 8; flexId++) {
        const active = table.entries.filter((e) => e.enableFlags[flexId]);
        if (active.length < targetFreqs.length) continue;
        const byFreq = new Map();
        for (const e of active) byFreq.set(e.limit.freqKhz, e);
        const matched = targetFreqs.map((f) => byFreq.get(f)).filter(Boolean);
        if (matched.length !== targetFreqs.length) continue;
        subsetCandidates.push(buildLimitCandidate(matched, sortedPoints, active.length - targetFreqs.length));
      }
    }
    return resolveUnambiguous(subsetCandidates, domain, false);
  }

  function matchDeviceLimits(tables, baselinePoints, livePoints) {
    const pointsFor = (domain) => {
      const base = (baselinePoints || []).filter((p) => p.domain === domain);
      if (base.length) return base;
      return livePoints.filter((p) => p.domain === domain);
    };
    const clus0 = matchClusterLimits(tables, 0, pointsFor(0));
    const clus1 = matchClusterLimits(tables, 1, pointsFor(1));
    return {
      totalDcvsTablesFound: tables.length,
      clus0,
      clus1,
      isComplete: Boolean(clus0 && clus1),
    };
  }

  // ---- CDT ----
  function inspectCdt(bytes) {
    if (!bytes || !bytes.length) {
      return {
        state: 'UNAVAILABLE',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: '未能读取 CDT 分区',
      };
    }
    let allZero = true;
    for (let i = 0; i < bytes.length; i++) {
      if (bytes[i] !== 0) {
        allZero = false;
        break;
      }
    }
    if (allZero) {
      return {
        state: 'EMPTY',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: 'CDT 分区全零（原厂默认，Key 7 未开启）',
      };
    }
    const hasMagic = bytes.length >= 18 && bytes[0] === 0x43 && bytes[1] === 0x44 && bytes[2] === 0x54 && bytes[3] === 0x00;
    if (!hasMagic) {
      return { state: 'CORRUPT', version: null, key7Value: null, keyPairs: [], key7Enabled: false, detail: 'CDT 头魔数无效' };
    }
    const off0 = u16Le(bytes, 14);
    const size0 = u16Le(bytes, 16);
    if (off0 < 18 || size0 < 6 || off0 + size0 > bytes.length) {
      return {
        state: 'CORRUPT',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: `CDT Platform Info 块越界 (off=${off0}, size=${size0})`,
      };
    }
    const version = bytes[off0] & 0xff;
    if (version === 6 && size0 === 9) {
      return {
        state: 'STOCK',
        version,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: '原厂精简 v6 CDT（9 字节，Key 7 未开启）',
      };
    }
    if (version < 3 || version > 6) {
      return {
        state: 'CORRUPT',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: `不支持的 CDT 版本 (v${version})`,
      };
    }
    const hdrLen = version === 3 ? 6 : version === 6 ? 10 : 7;
    if (size0 < hdrLen) {
      return {
        state: 'CORRUPT',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: `CDT v${version} 块头长度不足 (${size0} < ${hdrLen})`,
      };
    }
    const keyCount = bytes[off0 + hdrLen - 1] & 0xff;
    if (hdrLen + keyCount * 2 > size0) {
      return {
        state: 'CORRUPT',
        version: null,
        key7Value: null,
        keyPairs: [],
        key7Enabled: false,
        detail: `CDT v${version} 键值数组越界 (keyCount=${keyCount}, size=${size0})`,
      };
    }
    const pairs = [];
    let key7Value = null;
    for (let i = 0; i < keyCount; i++) {
      const k = bytes[off0 + hdrLen + i * 2] & 0xff;
      const v = bytes[off0 + hdrLen + i * 2 + 1] & 0xff;
      pairs.push([k, v]);
      if (k === 7 && (v !== 0 || key7Value === null)) key7Value = v;
    }
    if (key7Value !== null && key7Value !== 0) {
      return {
        state: 'SLT_ENABLED',
        version,
        key7Value,
        keyPairs: pairs,
        key7Enabled: true,
        detail: `检测到 CDT v${version} Key 7=${key7Value}（SLT+ACD 已开启，将与 OEM Set 叠加！）`,
      };
    }
    return {
      state: 'STOCK',
      version,
      key7Value,
      keyPairs: pairs,
      key7Enabled: false,
      detail: `原厂 v${version} CDT（Key 7=${key7Value !== null ? key7Value : '无'}，未开启）`,
    };
  }
