  // ---- Silicon Calibration ----
  function parseQfpromAging(raw) {
    const clean = raw && String(raw).trim();
    if (!clean || clean === 'none') return null;
    const parts = clean.split(',').map((s) => s.trim());
    if (parts.length < 3) return null;
    const parseHex = (p) => {
      const hex = p.replace(/^0[xX]/, '');
      if (!/^[0-9a-fA-F]+$/.test(hex)) return null;
      return Number.parseInt(hex, 16) >>> 0;
    };
    const a10 = parseHex(parts[0]);
    const a20 = parseHex(parts[1]);
    const a24 = parseHex(parts[2]);
    if (a10 === null || a20 === null || a24 === null) return null;

    const mag0 = (a10 >>> 12) & 0x7f;
    const clus0FusedDelta = (a10 & 0x80000) !== 0 ? -mag0 : mag0;
    const mag1 = (((a24 << 6) & 0xff) | (a20 >>> 26)) & 0x7f;
    const clus1FusedDelta = (a24 & 0x2) !== 0 ? -mag1 : mag1;
    const hex8 = (n) => `0x${(n >>> 0).toString(16).padStart(8, '0')}`;
    return {
      rawA10: a10,
      rawA20: a20,
      rawA24: a24,
      clus0FusedDelta,
      clus1FusedDelta,
      formattedHex: `${hex8(a10)} / ${hex8(a20)} / ${hex8(a24)}`,
    };
  }

  function parseSocInfo(raw) {
    const clean = raw && String(raw).trim();
    if (!clean || clean === 'none') return null;
    const kv = {};
    for (const token of clean.split(/\s+/)) {
      const eq = token.indexOf('=');
      if (eq > 0) {
        const k = token.slice(0, eq).trim();
        const v = token.slice(eq + 1).trim();
        if (v) kv[k] = v;
      }
    }
    const parsed = {
      chipId: kv.chip || null,
      foundryId: kv.foundry || null,
      featureCode: kv.feature || null,
      pcode: kv.pcode || null,
      oemVariant: kv.oem || null,
      pmicRev: kv.pmic_rev || null,
    };
    if (!parsed.chipId && !parsed.foundryId && !parsed.featureCode && !parsed.pcode && !parsed.oemVariant && !parsed.pmicRev) {
      return null;
    }
    return parsed;
  }

  function assessCprhDrift(bootCpussIndex, diffRows) {
    const nonZero = (diffRows || []).map((r) => r.deltaMv).filter((d) => d !== null && d !== undefined && d !== 0);
    if (bootCpussIndex !== 1 || !nonZero.length) {
      return { isLikelyCprhDrift: false, affectedBins: 0, minDeltaMv: 0, maxDeltaMv: 0 };
    }
    const matchesCprhStep = nonZero.every((d) => Math.abs(d) <= 8 && d % 4 === 0);
    return {
      isLikelyCprhDrift: matchesCprhStep,
      affectedBins: nonZero.length,
      minDeltaMv: Math.min(...nonZero),
      maxDeltaMv: Math.max(...nonZero),
    };
  }

  // ---- SystemProbeParser ----
  function cleanScalar(raw) {
    if (raw === undefined || raw === null) return null;
    const t = String(raw).trim();
    return t && t !== 'none' ? t : null;
  }

  function splitCsvBalanced(raw) {
    const clean = cleanScalar(raw);
    if (!clean) return [];
    const items = [];
    let depth = 0;
    let start = 0;
    for (let i = 0; i < clean.length; i++) {
      const ch = clean[i];
      if (ch === '(') depth++;
      else if (ch === ')' && depth > 0) depth--;
      else if (ch === ',' && depth === 0) {
        const item = cleanScalar(clean.slice(start, i));
        if (item) items.push(item);
        start = i + 1;
      }
    }
    const tail = cleanScalar(clean.slice(start));
    if (tail) items.push(tail);
    return items;
  }

  function parseSystemProbe(probeBlock, adjDirPath = null, regmapNode = null) {
    const kv = {};
    if (probeBlock && String(probeBlock).trim()) {
      for (const line of String(probeBlock).split(/\r?\n/)) {
        const eq = line.indexOf('=');
        if (eq > 0) kv[line.slice(0, eq).trim()] = line.slice(eq + 1).trim();
      }
    }
    const info = {
      adjDirPath: cleanScalar(adjDirPath),
      regmapNode: cleanScalar(regmapNode),
      vadjPlatformDevice: cleanScalar(kv.vadj_platform_dev),
      vadjDriver: cleanScalar(kv.vadj_driver),
      vadjSpmiParent: cleanScalar(kv.vadj_spmi_parent),
      vadjDtPath: cleanScalar(kv.vadj_dt_path),
      vadjModuleLoaded: kv.vadj_module_loaded === '1',
      vadjModuleFiles: splitCsvBalanced(kv.vadj_module_files),
      debugfsMounts: splitCsvBalanced(kv.debugfs_mounts),
      debugfsVoltNodes: splitCsvBalanced(kv.debugfs_volt_nodes),
      pdpCdtPartitions: splitCsvBalanced(kv.pdp_cdt_partitions),
      byNameDirs: splitCsvBalanced(kv.by_name_dirs),
      scmiDrivers: splitCsvBalanced(kv.scmi_drivers),
      scmiDeviceCount: Math.max(0, Number.parseInt(kv.scmi_device_count || '0', 10) || 0),
      cpufreqPolicies: splitCsvBalanced(kv.cpufreq_policies),
      energyModelDomains: splitCsvBalanced(kv.energy_model_domains),
      socInfo: cleanScalar(kv.socinfo),
      qfpromAging: parseQfpromAging(kv.qfprom_aging),
      qptRails: splitCsvBalanced(kv.qpt_rails),
      sdam2NvmemPath: cleanScalar(kv.sdam2_nvmem),
      sdam2Pmic: cleanScalar(kv.sdam2_pmic),
      bootReason: cleanScalar(kv.boot_reason),
      pstoreCrash: cleanScalar(kv.pstore_crash),
    };
    const reasonLower = (info.bootReason || '').toLowerCase();
    info.isAbnormalBoot = /(watchdog|wdog|wdt|panic|crash|lockup|fatal)/.test(reasonLower);
    info.hasPstoreCrash = Boolean(info.pstoreCrash);
    info.hasAnyData = Boolean(
      info.adjDirPath ||
        info.regmapNode ||
        info.vadjPlatformDevice ||
        info.vadjModuleLoaded ||
        info.vadjModuleFiles.length ||
        info.debugfsMounts.length ||
        info.debugfsVoltNodes.length ||
        info.pdpCdtPartitions.length ||
        info.byNameDirs.length ||
        info.scmiDrivers.length ||
        info.scmiDeviceCount > 0 ||
        info.cpufreqPolicies.length ||
        info.energyModelDomains.length ||
        info.socInfo ||
        info.qfpromAging ||
        info.qptRails.length ||
        info.sdam2NvmemPath ||
        info.sdam2Pmic ||
        info.bootReason ||
        info.pstoreCrash
    );
    return info;
  }

  // ---- CompatibilityChecker ----
  function evaluateCompatibility(input) {
    const items = [];
    const socUpper = String(input.socModel || '').trim().toUpperCase();
    if (input.isSm8850) {
      items.push({
        id: 'soc',
        title: 'SoC 平台与架构',
        status: 'PASS',
        summary: `已适配平台（${input.socModel}）`,
        detail: '已验证 SM8850 XBL -> PMK8850 SDAM2 (0x7151) -> PDP OEM_VOLTAGE_ADJUSTMENTS 链路与 SCMI 电压系数。',
        blocking: false,
      });
    } else if (/^(SM|QCS|SD|QCM)/.test(socUpper)) {
      items.push({
        id: 'soc',
        title: 'SoC 平台与架构',
        status: 'WARN',
        summary: `非 SM8850 高通平台（${input.socModel}）`,
        detail: 'CPU OEM Set 调压的验证范围为 SM8850。非 SM8850 的 SCMI 信息仅供只读诊断；电压表可读不代表支持 OEM Set 调压。',
        blocking: false,
      });
    } else {
      items.push({
        id: 'soc',
        title: 'SoC 平台与架构',
        status: 'WARN',
        summary: `未知或非高通平台（${input.socModel}）`,
        detail: '未能识别为 SM8850，具体能否调压仍以下方内核接口与 pdp_cdb 分区实测结果为准。',
        blocking: false,
      });
    }

    if (input.adjAvailable && input.adjSetNodePresent) {
      const dbgPath = input.debugfsPath || '/sys/kernel/debug';
      const adjLoc = input.adjDirPath || dbgPath;
      let summary;
      let detail;
      if (input.adjBackend === 'NVMEM') {
        summary = `sysfs nvmem 兜底直通（CPUSS=${input.sdamCpussIndex ?? '?'} / Global=${input.sdamGlobalIndex ?? '?'}）`;
        detail = `未检测到 debugfs/qcom_voltage_adj，已通过已校验的 PMK8850 sdam@7100 (${input.adjDirPath || '/sys/bus/nvmem/devices/spmi_sdam2/nvmem'}) 偏移 0x51 读写 0x7151（不依赖 debugfs 与 qcom_voltage_adj 驱动）。`;
      } else if (input.debugfsPrivateNs) {
        summary = `读写节点完整（私有 NS 挂载，CPUSS=${input.sdamCpussIndex ?? '?'} / Global=${input.sdamGlobalIndex ?? '?'}）`;
        detail = `系统 init 未默认挂载 debugfs，已通过私有 mount namespace 临时挂载至 ${dbgPath}（不污染全局挂载表），在 ${adjLoc} 找到 get_overrides 与 set_overrides。`;
      } else {
        summary = `读写节点完整（CPUSS=${input.sdamCpussIndex ?? '?'} / Global=${input.sdamGlobalIndex ?? '?'}）`;
        detail = `已在 ${adjLoc} 找到 get_overrides 与 set_overrides，具备切换 Set 的内核前提。`;
      }
      items.push({ id: 'adj', title: '内核 qcom_voltage_adj 接口', status: 'PASS', summary, detail, blocking: true });
    } else if (input.adjAvailable && !input.adjSetNodePresent) {
      items.push({
        id: 'adj',
        title: '内核 qcom_voltage_adj 接口',
        status: 'FAIL',
        summary: '缺少 set_overrides 写节点',
        detail: '已读取到 get_overrides，但缺少 set_overrides，当前内核不允许修改 SDAM 调压索引。',
        blocking: true,
      });
    } else {
      items.push({
        id: 'adj',
        title: '内核 qcom_voltage_adj 接口',
        status: 'FAIL',
        summary: '未检测到 qcom_voltage_adj 接口',
        detail: input.adjError || '内核 debugfs 未暴露 qcom_voltage_adj 驱动节点，通常表示厂商内核已裁剪此功能。',
        blocking: true,
      });
    }

    const rmNode = input.regmapNode || '0-00';
    const regHexClean = input.reg7151Hex ? input.reg7151Hex.trim() : null;
    const regByte = regHexClean && /^[0-9a-fA-F]+$/.test(regHexClean) ? Number.parseInt(regHexClean, 16) : null;
    const expectedByte =
      input.sdamCpussIndex !== null && input.sdamGlobalIndex !== null
        ? (((input.sdamCpussIndex & 0x7) << 4) | (input.sdamGlobalIndex & 0x7) | 0x88)
        : null;
    const nibbleMatches =
      regByte !== null &&
      input.sdamCpussIndex !== null &&
      input.sdamGlobalIndex !== null &&
      ((regByte & 0x80) !== 0 || (regByte & 0x70) === 0) &&
      ((regByte & 0x08) !== 0 || (regByte & 0x07) === 0) &&
      ((regByte & 0x80) !== 0 ? (regByte >>> 4) & 0x7 : 0) === input.sdamCpussIndex &&
      ((regByte & 0x08) !== 0 ? regByte & 0x7 : 0) === input.sdamGlobalIndex;
    if (regByte !== null && expectedByte !== null && regByte === expectedByte) {
      items.push({
        id: 'reg7151',
        title: 'PMIC SDAM 寄存器 (0x7151)',
        status: 'PASS',
        summary: `0x${regHexClean.toUpperCase()}（与 get_overrides 完全一致）`,
        detail: `PMIC regmap ${rmNode} 寄存器 0x7151 实时字节校验匹配目标格式 (CPUSS/Global valid 位均置 1)。`,
        blocking: false,
      });
    } else if (regByte !== null && nibbleMatches) {
      items.push({
        id: 'reg7151',
        title: 'PMIC SDAM 寄存器 (0x7151)',
        status: 'PASS',
        summary: `0x${regHexClean.toUpperCase()}（已清零/未置位，与 get_overrides 一致）`,
        detail: `PMIC regmap ${rmNode} 寄存器 0x7151 当前部分或全部 valid 位为 0（固件默认或启动后重置），与读回索引一致。`,
        blocking: false,
      });
    } else if (regByte !== null && expectedByte !== null) {
      items.push({
        id: 'reg7151',
        title: 'PMIC SDAM 寄存器 (0x7151)',
        status: 'WARN',
        summary: `0x${regHexClean.toUpperCase()} 与预期 0x${expectedByte.toString(16).toUpperCase().padStart(2, '0')} 不同`,
        detail: `此机型的 PMIC regmap (${rmNode}) 地址或位掩码布局可能与 Xiaomi SM8850 不同，切换档位后请通过 SCMI 或负载实测确认是否实际生效。`,
        blocking: false,
      });
    } else if (regByte !== null) {
      items.push({
        id: 'reg7151',
        title: 'PMIC SDAM 寄存器 (0x7151)',
        status: 'PASS',
        summary: `0x${regHexClean.toUpperCase()}`,
        detail: `已读取 PMIC regmap ${rmNode} SDAM 寄存器字节。`,
        blocking: false,
      });
    } else {
      items.push({
        id: 'reg7151',
        title: 'PMIC SDAM 寄存器 (0x7151)',
        status: 'WARN',
        summary: `regmap/${rmNode}/registers 不可读`,
        detail: `无法直接交叉核对 PMIC ${rmNode} 0x7151 寄存器字节（该接口对 qcom_voltage_adj 本身工作非必需）。`,
        blocking: false,
      });
    }

    const sets = input.pdpCdb ? input.pdpCdb.sets : [];
    const nonZeroSets = sets.filter((s) => !s.clus0.isNoOp || !s.clus1.isNoOp);
    const undervoltSets = sets.filter(
      (s) => s.clus0.minCxMv < 0 || s.clus1.minCxMv < 0 || s.clus0.minMxMv < 0 || s.clus1.minMxMv < 0
    );
    const minCx = sets.length ? Math.min(...sets.map((s) => Math.min(s.clus0.minCxMv, s.clus1.minCxMv))) : null;
    if (!input.pdpCdb) {
      items.push({
        id: 'pdp_cdb',
        title: 'pdp_cdb 固件调压表',
        status: 'FAIL',
        summary: '缺失或无法解析 pdp_cdb 分区',
        detail: input.pdpCdbError || '未找到或无法按 ELF32/CFDB v3 解码 pdp_cdb 分区，无法确定是否存在 OEM 电压档位。',
        blocking: true,
      });
    } else if (!nonZeroSets.length) {
      const isEmptyTable =
        !(input.pdpCdb.clus0Records && input.pdpCdb.clus0Records.length) &&
        !(input.pdpCdb.clus1Records && input.pdpCdb.clus1Records.length);
      items.push({
        id: 'pdp_cdb',
        title: 'pdp_cdb 固件调压表',
        status: 'FAIL',
        summary: isEmptyTable ? '原厂固件未配置任何 OEM 调压条目（空表）' : '所有 Set 档位均为 0 mV',
        detail: isEmptyTable
          ? `已解出 ${input.pdpCdbPath || 'pdp_cdb'}（ELF32/CFDB v3 结构完整），但 PDP0/PDP1 OEM_VOLTAGE_ADJUSTMENTS 仅含零终止符、无任何调压规则，说明厂商未在该固件中内置 OEM Set 降压档位。`
          : `已解出 ${input.pdpCdbPath || 'pdp_cdb'}：已识别档位的有效 CX/MX 偏移均为 0 mV。相同电压曲线不能凭 SCMI 确认唯一运行档位。`,
        blocking: true,
      });
    } else if (!undervoltSets.length) {
      items.push({
        id: 'pdp_cdb',
        title: 'pdp_cdb 固件调压表',
        status: 'WARN',
        summary: `仅发现非负/加压配置 (${nonZeroSets.length} 组)`,
        detail: '分区中存在非 0 条目，但没有负值 CX/MX 降压配置，不适合用于降压目的。',
        blocking: false,
      });
    } else {
      items.push({
        id: 'pdp_cdb',
        title: 'pdp_cdb 固件调压表',
        status: 'PASS',
        summary: `${undervoltSets.length} 组可用降压档位（最低 CX ${minCx ?? 0} mV）`,
        detail: `已成功解码 ${input.pdpCdbPath || 'pdp_cdb'}（共 ${sets.length} 个 Set），包含真实有效的 CX/MX 偏移规则。`,
        blocking: true,
      });
    }

    const lockVal = input.pdpCdb ? input.pdpCdb.overrideSetId : null;
    if (!input.pdpCdb) {
      items.push({
        id: 'override_lock',
        title: 'pdp_cdb 强制覆盖锁',
        status: 'WARN',
        summary: '未能检测（依赖 pdp_cdb）',
        detail: '需先成功解析 pdp_cdb 后才能确认 OEM_VOLTAGE_ADJUSTMENTS_SET_OVERRIDE 状态。',
        blocking: false,
      });
    } else if (lockVal === null || lockVal === 0) {
      items.push({
        id: 'override_lock',
        title: 'pdp_cdb 强制覆盖锁',
        status: 'PASS',
        summary: `未锁定（${lockVal ?? 0}），由 SDAM 控制`,
        detail: `OEM_VOLTAGE_ADJUSTMENTS_SET_OVERRIDE = ${lockVal ?? 0}，固件会响应 qcom_voltage_adj 写入的 Set 索引。`,
        blocking: true,
      });
    } else {
      items.push({
        id: 'override_lock',
        title: 'pdp_cdb 强制覆盖锁',
        status: 'FAIL',
        summary: `固件强锁 Set ${lockVal}（禁止外部切换）`,
        detail: `pdp_cdb 已硬编码 OEM_VOLTAGE_ADJUSTMENTS_SET_OVERRIDE = ${lockVal}，固件启动时会无视 SDAM 写入的档位。`,
        blocking: true,
      });
    }

    const cdt = input.cdtStatus;
    if (cdt.key7Enabled) {
      items.push({
        id: 'cdt_key7',
        title: 'CDT Key 7 叠加风险检测',
        status: 'WARN',
        summary: `已启用 CDT Key 7=${cdt.key7Value}（危险叠加）`,
        detail: '当前 CDT 分区开启了 SLT+ACD 降压，它会与 OEM Set 在固件层累加（双重降压），建议先还回原厂 CDT 再切换高档位。',
        blocking: false,
      });
    } else if (cdt.state === 'EMPTY' || cdt.state === 'STOCK') {
      items.push({
        id: 'cdt_key7',
        title: 'CDT Key 7 叠加风险检测',
        status: 'PASS',
        summary: '未启用（安全）',
        detail: cdt.detail,
        blocking: false,
      });
    } else {
      items.push({
        id: 'cdt_key7',
        title: 'CDT Key 7 叠加风险检测',
        status: 'WARN',
        summary: 'CDT 状态未知或异常',
        detail: cdt.detail,
        blocking: false,
      });
    }

    const pageLabel = input.pageSizeBytes ? `${Math.trunc(input.pageSizeBytes / 1024)}K 页` : '未知页大小';
    if (!input.scmiError && input.scmiPoints.length && input.scmiPoints.every((p) => p.exactFormulaMatch)) {
      const isEm = input.scmiSource === 'ENERGY_MODEL';
      items.push({
        id: 'scmi',
        title: 'SCMI 实时电压读表（可选）',
        status: 'PASS',
        summary: isEm
          ? `正常 · ${input.scmiPoints.length} 个频点（energy_model 零模块，公式 100% 吻合）`
          : `正常 · ${input.scmiPoints.length} 个频点（${pageLabel}，公式 100% 吻合）`,
        detail: isEm
          ? `已直接从内核 debugfs/energy_model 读取 SCMI 功率表（无需加载 .ko 模块，原生兼容 ${pageLabel} 与任意内核版本），可用 Set 1 原厂基线精确检验实际 mV 变化。`
          : `内置模块 ${input.scmiModuleAsset || 'qcom-scmi-ro.ko'} 工作正常，可用 Set 1 原厂基线精确检验实际 mV 变化。`,
        blocking: false,
      });
    } else if (!input.scmiError && input.scmiPoints.length) {
      const exactCount = input.scmiPoints.filter((p) => p.exactFormulaMatch).length;
      items.push({
        id: 'scmi',
        title: 'SCMI 实时电压读表（可选）',
        status: 'WARN',
        summary: `已读取 ${input.scmiPoints.length} 个频点（${exactCount}/${input.scmiPoints.length} 公式吻合）`,
        detail: `电压表可读（来源：${input.scmiSource === 'ENERGY_MODEL' ? 'debugfs/energy_model' : input.scmiModuleAsset || 'SCMI 模块'}），但当前平台的功率系数可能与 SM8850 不同，部分反推 mV 数值仅供参考，不影响调压功能本身。`,
        blocking: false,
      });
    } else {
      const pageHint =
        input.pageSizeBytes && input.pageSizeBytes !== 4096
          ? `当前内核为 ${pageLabel}，内置模块仅针对 4K 页 GKI 编译；`
          : '';
      items.push({
        id: 'scmi',
        title: 'SCMI 实时电压读表（可选）',
        status: 'WARN',
        summary: '无法读取 SCMI 电压表（不影响调压）',
        detail: `${pageHint}未找到可用的 debugfs/energy_model，且回退模块 ${input.scmiModuleAsset || '无'} 不可用，原因：${input.scmiError || '无快照数据'}。这仅影响「SCMI 电压」实测对比，不影响切换 Set 档位。`,
        blocking: false,
      });
    }

    const fw = input.pdpHardwareLimits;
    const fw0 = fw && fw.clus0;
    const fw1 = fw && fw.clus1;
    if (fw && fw0 && fw1) {
      items.push({
        id: 'pdp_fw',
        title: 'pdp 固件硬件限位表（可选）',
        status: 'PASS',
        summary: `已匹配双簇 floor/ceil（PDP0 ${fw0.limitsByFreqKhz.size} 档 / PDP1 ${fw1.limitsByFreqKhz.size} 档）`,
        detail: `已从 ${input.pdpFwPath || 'pdp'}（${fw.totalDcvsTablesFound} 张 DCVS 表）按本机频点自动匹配硬件上下限，首页支持按个体体质预估各 Set 实降范围。`,
        blocking: false,
      });
    } else if (fw && (fw0 || fw1)) {
      const desc = [
        fw0 ? `PDP0 ${fw0.limitsByFreqKhz.size} 档` : null,
        fw1 ? `PDP1 ${fw1.limitsByFreqKhz.size} 档` : null,
      ]
        .filter(Boolean)
        .join(' / ');
      items.push({
        id: 'pdp_fw',
        title: 'pdp 固件硬件限位表（可选）',
        status: 'WARN',
        summary: `仅部分匹配（${desc}）`,
        detail:
          input.pdpFwError ||
          `已读取 ${input.pdpFwPath || 'pdp'}，仅部分集群完成唯一匹配，未匹配集群不影响 Set 切换，但切换前无法预估其钳位范围。`,
        blocking: false,
      });
    } else {
      items.push({
        id: 'pdp_fw',
        title: 'pdp 固件硬件限位表（可选）',
        status: 'WARN',
        summary: '未匹配到本机硬件限位（不影响调压）',
        detail:
          input.pdpFwError ||
          `未能从 ${input.pdpFwPath || 'pdp'} 匹配本机双簇 floor/ceil 表。这仅影响切换 Set 前的「本机预计实降范围」推算，不影响切换 Set 或 SCMI 实测。`,
        blocking: false,
      });
    }

    const hasBlockingFailure = items.some((i) => i.blocking && i.status === 'FAIL');
    const nonPassingCount = items.filter((i) => i.status !== 'PASS').length;
    const passedCount = items.filter((i) => i.status === 'PASS').length;
    let level;
    let headline;
    let subheadline;
    if (hasBlockingFailure) {
      const blockers = items.filter((i) => i.blocking && i.status === 'FAIL').map((i) => i.title).join('、');
      level = 'UNSUPPORTED';
      headline = '不支持本机 OEM Set 调压';
      subheadline = `存在阻塞性不兼容项：${blockers}`;
    } else if (nonPassingCount > 0) {
      level = 'PARTIAL';
      headline = `可用于调压（有 ${nonPassingCount} 项提示）`;
      subheadline = '核心条件已具备，建议先查看下方黄色提醒项后再温和测试。';
    } else {
      const maxSet = sets.length ? Math.max(...sets.map((s) => s.setId)) : 7;
      level = 'COMPATIBLE';
      headline = `完全兼容（${items.length}/${items.length} 项通过）`;
      subheadline = `支持调节 Set 1–${maxSet}，并可实时读取 SCMI 电压对比。`;
    }
    return {
      level,
      headline,
      subheadline,
      items,
      passedCount,
      totalCount: items.length,
      usableUndervoltSetCount: undervoltSets.length,
      minCxOffsetMv: minCx,
    };
  }

  function formatTextReport(snapshot, appVersion) {
    const compat = snapshot.compatibility;
    const lines = [];
    lines.push(`VoltSet ${appVersion} 设备兼容性检测报告`);
    lines.push(`结论: [${compat.level}] ${compat.headline}`);
    lines.push(`摘要: ${compat.subheadline}`);
    lines.push(`机型: ${snapshot.deviceModel} (${snapshot.deviceName}) | SoC: ${snapshot.socModel} | Slot: ${snapshot.slotSuffix || 'none'}`);
    lines.push(`内核: ${snapshot.kernelRelease} | 页大小: ${snapshot.pageSizeBytes ?? 'unknown'} B`);
    lines.push(`debugfs: ${snapshot.debugfsPath || 'none'}${snapshot.debugfsPrivateNs ? ' (private-ns)' : ''}`);
    lines.push(`SDAM: ${snapshot.sdamCpussIndex ?? '?'}/${snapshot.sdamGlobalIndex ?? '?'} 0x7151=${snapshot.reg7151Hex || '--'}`);
    const scmiSummarySuffix = snapshot.bootSet.scmiInferenceSummary ? `(${snapshot.bootSet.scmiInferenceSummary})` : '';
    lines.push(
      `开机档推定=${snapshot.bootSet.runningIndex ?? '?'}${snapshot.bootSet.inferredFromScmi ? '(SCMI实测)' : ''} 固件锁档=${snapshot.bootSet.firmwareIndex ?? '—'} ` +
        `本次首次读回=${snapshot.bootSet.firstSdamIndex ?? '?'} 上次启动写入=${snapshot.bootSet.previousTargetIndex ?? '—'} ` +
        `SCMI核对=${snapshot.bootSet.scmiInferredIndex ?? '—'}${scmiSummarySuffix} 当前待重启=${snapshot.pendingSetIndex ?? '—'}`
    );
    lines.push('');
    lines.push('[分项检测结果]');
    for (const item of compat.items) {
      lines.push(`- [${item.status}] ${item.title}: ${item.summary}`);
      lines.push(`  ${item.detail}`);
    }
    const probe = snapshot.systemProbe;
    if (probe && probe.hasAnyData) {
      lines.push('');
      lines.push('[全机只读自动探测]');
      const adjStr =
        snapshot.adjBackend === 'DEBUGFS'
          ? 'debugfs/qcom_voltage_adj'
          : snapshot.adjBackend === 'NVMEM'
          ? 'sysfs spmi_sdam2/nvmem (sdam@7100+0x51)'
          : 'none';
      lines.push(`调压读写通道: ${adjStr}`);
      lines.push(`debugfs 挂载点: ${probe.debugfsMounts.join(', ') || 'none'}`);
      lines.push(`qcom_voltage_adj 目录: ${probe.adjDirPath || 'none'}`);
      lines.push(`debugfs 调压节点: ${probe.debugfsVoltNodes.join(', ') || 'none'}`);
      const devSummary = probe.vadjPlatformDevice
        ? `${probe.vadjPlatformDevice} (driver=${probe.vadjDriver || 'unknown'}, spmi=${probe.vadjSpmiParent || 'unknown'})`
        : 'none';
      lines.push(`平台设备/驱动: ${devSummary}`);
      lines.push(`设备树路径: ${probe.vadjDtPath || 'none'}`);
      lines.push(`内核模块: ${probe.vadjModuleLoaded ? '已加载' : '未加载'} | 磁盘: ${probe.vadjModuleFiles.join(', ') || 'none'}`);
      lines.push(`PMIC regmap 节点: ${probe.regmapNode || 'none'}`);
      lines.push(
        `PMK8850 SDAM2 nvmem: ${
          probe.sdam2NvmemPath ? (probe.sdam2Pmic ? `${probe.sdam2NvmemPath} (${probe.sdam2Pmic})` : probe.sdam2NvmemPath) : 'none'
        }`
      );
      lines.push(`GPT 发现分区(pdp/cdt): ${probe.pdpCdtPartitions.join(', ') || 'none'}`);
      lines.push(`by-name 目录: ${probe.byNameDirs.join(', ') || 'none'}`);
      lines.push(`SCMI 接口: ${probe.scmiDeviceCount} 个设备 | ${probe.scmiDrivers.join(', ') || 'none'}`);
      lines.push(`CPU 调频簇: ${probe.cpufreqPolicies.join(', ') || 'none'}`);
      lines.push(
        `电压表来源: ${
          snapshot.scmiSource === 'ENERGY_MODEL'
            ? 'debugfs/energy_model (零内核模块)'
            : snapshot.scmiSource === 'KERNEL_MODULE'
            ? 'qcom-scmi-ro.ko'
            : 'none'
        }`
      );
      lines.push(`energy_model 域: ${probe.energyModelDomains.join(', ') || 'none'}`);
      lines.push(`硅片信息 (socinfo): ${probe.socInfo || 'none'}`);
      lines.push(
        `QFPROM 老化熔丝 (0xA10/0xA20): ${
          probe.qfpromAging
            ? `clus0=${probe.qfpromAging.clus0FusedDelta}, clus1=${probe.qfpromAging.clus1FusedDelta} (${probe.qfpromAging.formattedHex})`
            : 'none'
        }`
      );
      lines.push(`QPT 硬件功耗轨: ${probe.qptRails.join(', ') || 'none'}`);
      lines.push(`启动原因 (boot_reason): ${probe.bootReason || 'none'}`);
      lines.push(`内核崩溃记录 (pstore): ${probe.pstoreCrash || 'none'}`);
    }
    const sets = snapshot.pdpCdb ? snapshot.pdpCdb.sets : [];
    if (sets.length) {
      lines.push('');
      lines.push('[pdp_cdb 档位摘要]');
      for (const s of sets) {
        lines.push(
          `Set ${s.setId} (${s.tag}): ` +
            `PDP0 CX ${s.clus0.minCxMv}..${s.clus0.maxCxMv} MX ${s.clus0.minMxMv}..${s.clus0.maxMxMv} | ` +
            `PDP1 CX ${s.clus1.minCxMv}..${s.clus1.maxCxMv} MX ${s.clus1.minMxMv}..${s.clus1.maxMxMv}`
        );
      }
    }
    const fwLimits = snapshot.pdpHardwareLimits;
    const setEstimates = snapshot.setEstimates || {};
    if (fwLimits || Object.keys(setEstimates).length || snapshot.pdpFwPath) {
      lines.push('');
      lines.push('[pdp 硬件限位与本机预计范围]');
      lines.push(
        `分区: ${snapshot.pdpFwPath || 'none'} | DCVS 表: ${fwLimits ? fwLimits.totalDcvsTablesFound : 0} | ` +
          `PDP0=${fwLimits && fwLimits.clus0 ? fwLimits.clus0.limitsByFreqKhz.size : 0} 档 ` +
          `PDP1=${fwLimits && fwLimits.clus1 ? fwLimits.clus1.limitsByFreqKhz.size : 0} 档`
      );
      if (snapshot.pdpFwError) lines.push(`说明: ${snapshot.pdpFwError}`);
      const pdp0Measured = summarizeByCluster(snapshot.voltageDiffRows || [], 0);
      const pdp1Measured = summarizeByCluster(snapshot.voltageDiffRows || [], 1);
      for (const s of sets) {
        const est = setEstimates[s.setId];
        if (!est) continue;
        const c0Str = est.clus0
          ? `${est.clus0.minDeltaMv}..${est.clus0.maxDeltaMv} mV (下限${est.clus0.floorClampedBins} 单调${est.clus0.monotonicityClampedBins})`
          : '—';
        const c1Str = est.clus1
          ? `${est.clus1.minDeltaMv}..${est.clus1.maxDeltaMv} mV (下限${est.clus1.floorClampedBins} 单调${est.clus1.monotonicityClampedBins})`
          : '—';
        const measSuffix =
          s.setId === snapshot.bootCpussIndex && (pdp0Measured.minDeltaMv !== null || pdp1Measured.minDeltaMv !== null)
            ? ` | 实测 PDP0=${pdp0Measured.minDeltaMv}..${pdp0Measured.maxDeltaMv} PDP1=${pdp1Measured.minDeltaMv}..${pdp1Measured.maxDeltaMv}`
            : '';
        lines.push(`Set ${s.setId}: 本机预计 PDP0=${c0Str} | PDP1=${c1Str}${measSuffix}`);
      }
    }
    return lines.join('\n');
  }
