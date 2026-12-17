  const RAIL_DESCRIPTORS = {
    0x104: { code: 'EBI', category: '内存与总线', title: '内存接口', short: 'DDR 内存控制器与高速接口', risk: true },
    0x103: { code: 'GFX', category: 'GPU 图形域', title: 'GPU 图形核心', short: 'Adreno GPU 图形渲染核心', risk: false },
    0x10a: { code: 'MXG', category: 'GPU 图形域', title: 'GPU 缓存存储', short: 'GPU 内部高速缓存与阵列', risk: false },
    0x101: { code: 'CX', category: '内存与总线', title: '芯片数字核心', short: 'SoC 公共数字逻辑与总线', risk: false },
    0x100: { code: 'MX', category: '内存与总线', title: '芯片内部存储', short: 'SoC 内部 SRAM 缓存阵列', risk: false },
    0x107: { code: 'MXC', category: '内存与总线', title: '独立存储核心', short: '独立高速缓存与存储核心', risk: false },
    0x106: { code: 'MMCX', category: '显示、媒体与 AI', title: '显示与多媒体', short: '屏幕显示、相机 ISP 与编解码', risk: false },
    0x108: { code: 'NSP1', category: '显示、媒体与 AI', title: 'AI 引擎主域', short: 'Hexagon NPU 与 AI 算力主域', risk: false },
    0x109: { code: 'NSP2', category: '显示、媒体与 AI', title: 'AI 矩阵引擎', short: 'NPU 张量矩阵加速单元', risk: false },
    0x102: { code: 'MSS', category: '基带与低功耗待机', title: '蜂窝通信基带', short: '5G / 4G 蜂窝通信基带', risk: false },
    0x401: { code: 'LCX', category: '基带与低功耗待机', title: '待机音频与传感', short: '熄屏音频、计步与语音唤醒', risk: false },
    0x400: { code: 'LMX', category: '基带与低功耗待机', title: '待机音频/传感缓存', short: '待机音频与传感专用缓存', risk: false },
  };

  function describeCprRail(id, rawName) {
    return RAIL_DESCRIPTORS[id] || {
      code: rawName || `0x${Number(id).toString(16)}`,
      category: '内存与总线',
      title: '系统电源轨',
      short: '从本机 XBL 固件表解析出的 SoC CPR 电源轨',
      risk: false,
    };
  }

  function parseKvTokens(str) {
    const map = Object.create(null);
    for (const token of String(str || '').trim().split(/\s+/)) {
      const eq = token.indexOf('=');
      if (eq > 0) map[token.slice(0, eq)] = token.slice(eq + 1);
    }
    return map;
  }

  function parseCprRails(raw, key7ActiveHint = null) {
    let slot = '';
    let socModel = '';
    let socRev = '';
    let engine = '';
    let cprRev = -1;
    let cprHash = '';
    let cprBinEntries = 0;
    let qfpromRegions = 0;
    let elapsedUs = 0;
    let sawOk = false;
    let parsedKey7 = null;
    const railsById = new Map();

    for (const lineRaw of String(raw || '').split(/\r?\n/)) {
      const line = lineRaw.trim();
      if (!line) continue;
      if (line.startsWith('SLOT=')) slot = line.slice(5).trim();
      else if (line.startsWith('SLOT ')) slot = line.slice(5).trim();
      else if (line.startsWith('SOC_MODEL=')) socModel = line.slice(10).trim();
      else if (line.startsWith('SOC_MODEL ')) socModel = line.slice(10).trim();
      else if (line.startsWith('SOC_REV=')) socRev = line.slice(8).trim();
      else if (line.startsWith('SOC_REV ')) socRev = line.slice(8).trim();
      else if (line.startsWith('CDT_KEY7=')) {
        const v = line.slice(9).trim();
        if (v === 'off' || v === '0') parsedKey7 = false;
        else if (/^\d+$/.test(v) && Number(v) !== 0) parsedKey7 = true;
      } else if (line.startsWith('CPR_OK ')) {
        const kv = parseKvTokens(line.slice(7));
        const rev = Number(kv.cpr_rev);
        if (!Number.isInteger(rev) || rev < 0) throw new Error('Invalid cpr_rev');
        engine = kv.engine || '';
        cprRev = rev;
        cprHash = kv.hash || '';
        cprBinEntries = Number(kv.cpr_bin_entries || 0);
        qfpromRegions = Number(kv.qfprom_regions || 0);
        elapsedUs = Number(kv.elapsed_us || 0);
        sawOk = true;
      } else if (line.startsWith('RAIL ')) {
        const kv = parseKvTokens(line.slice(5));
        const id = kv.id?.startsWith('0x') || kv.id?.startsWith('0X') ? Number.parseInt(kv.id.slice(2), 16) : Number(kv.id);
        if (!Number.isInteger(id) || !kv.name) throw new Error('Invalid rail header');
        railsById.set(id, {
          id,
          rawName: kv.name,
          funcId: Number(kv.func || 0),
          hasAgingSensor: Number(kv.aging || 0) !== 0,
          stepUv: Number(kv.step_uv || 4000),
          expectedModes: Number(kv.modes || 0),
          levels: [],
        });
      } else if (line.startsWith('MODE ')) {
        const kv = parseKvTokens(line.slice(5));
        const id = kv.id?.startsWith('0x') || kv.id?.startsWith('0X') ? Number.parseInt(kv.id.slice(2), 16) : Number(kv.id);
        const rail = railsById.get(id);
        if (!rail) throw new Error(`Mode before rail ${kv.id}`);
        const stockHiMv = Number(kv.stock_hi);
        const stockLoMv = Number(kv.stock_lo);
        const key7HiMv = Number(kv.key7_hi);
        const key7LoMv = Number(kv.key7_lo);
        const vlvl = Number(kv.vlvl);
        if (![stockHiMv, stockLoMv, key7HiMv, key7LoMv, vlvl].every(Number.isFinite)) {
          throw new Error(`Invalid mode row for ${rail.rawName}`);
        }
        rail.levels.push({
          index: Number(kv.idx ?? rail.levels.length),
          cornerId: Number(kv.corner || 0),
          vlvl,
          stockHiMv,
          stockLoMv,
          key7HiMv,
          key7LoMv,
          sltMarginUv: Number(kv.slt_uv || 0),
          deltaHiMv: key7HiMv - stockHiMv,
        });
      } else if (line.startsWith('CPR_END ')) {
        const kv = parseKvTokens(line.slice(8));
        if (kv.elapsed_us !== undefined && Number.isFinite(Number(kv.elapsed_us))) {
          elapsedUs = Number(kv.elapsed_us);
        }
      }
    }

    if (!sawOk || railsById.size === 0) throw new Error('未解析到有效的系统电源轨电压表');
    const rails = Array.from(railsById.values()).map((r) => {
      if (!r.levels.length || r.levels.length !== r.expectedModes) {
        throw new Error(`电源轨 ${r.rawName} 档位数量不完整`);
      }
      const levels = r.levels.slice().sort((a, b) => a.index - b.index);
      const deltas = levels.map((l) => l.deltaHiMv).filter((d) => d !== 0);
      return {
        id: r.id,
        rawName: r.rawName,
        funcId: r.funcId,
        isClosedLoop: r.funcId === 2 || r.funcId === 4,
        hasAgingSensor: r.hasAgingSensor,
        stepUv: r.stepUv,
        levels,
        affectedLevels: deltas.length,
        minDeltaMv: deltas.length ? Math.min(...deltas) : 0,
        maxDeltaMv: deltas.length ? Math.max(...deltas) : 0,
        minStockMv: Math.min(...levels.map((l) => l.stockHiMv)),
        maxStockMv: Math.max(...levels.map((l) => l.stockHiMv)),
        minKey7Mv: Math.min(...levels.map((l) => l.key7HiMv)),
        maxKey7Mv: Math.max(...levels.map((l) => l.key7HiMv)),
      };
    });

    return {
      slot: slot === 'none' ? '' : slot,
      socModel,
      socRev,
      engine,
      cprRev,
      cprHash,
      cprBinEntries,
      qfpromRegions,
      elapsedUs,
      key7Active: key7ActiveHint !== null ? Boolean(key7ActiveHint) : Boolean(parsedKey7),
      rails,
      affectedRailCount: rails.filter((r) => r.affectedLevels > 0).length,
    };
  }
