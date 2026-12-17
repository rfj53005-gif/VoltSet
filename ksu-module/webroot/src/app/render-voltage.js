  function formatMw(v) {
    return v !== null && v !== undefined ? `${Math.round(v)} mW` : '-- mW';
  }

  function updateQptDisplay() {
    const get = (id) => document.getElementById(id);
    const card = get('qptMonitor');
    if (!card) return;

    const instant = state.qptMonitoring ? state.qptInstant : null;
    const raw = state.qptMonitoring ? state.qptLastSample : null;
    const session = state.qptSession;
    const bootSetId = powerRecordSetIndex();
    const available = state.snapshot?.systemProbe?.qptRails?.length > 0;
    const monitoring = state.qptMonitoring;
    const stopping = Boolean(qptTask && !monitoring);
    const writeText = (id, value) => {
      const node = get(id);
      if (node.textContent !== value) node.textContent = value;
    };

    card.classList.toggle('highlight', monitoring);
    const toggle = get('qptToggleBtn');
    toggle.disabled = stopping || (!monitoring && !available);
    toggle.classList.toggle('primary', !monitoring);
    writeText('qptToggleBtn', monitoring ? '停止监测' : stopping ? '正在停止…' : '开始监测');

    let subtitle = available
      ? '按需开启 QPT · 停止监测后恢复开关'
      : '未在本机检测到可用的 QPT powercap 功耗轨';
    if (session) {
      const tempSuffix =
        raw?.cpuTempC != null
          ? ` · ${raw.cpuTempC.toFixed(1)}°C`
          : '';
      subtitle = `已采样 ${session.sampleCount} 次 · ${Math.round(session.elapsedSec)}s${bootSetId ? ` · Set ${bootSetId}` : ''}${tempSuffix}`;
      if (!monitoring) subtitle = '监测已停止 · ' + subtitle;
    } else if (monitoring) {
      subtitle = '正在开启遥测并等待首次双点采样…';
    }
    writeText('qptSubtitle', subtitle);
    get('qptNotice').hidden = !state.qptError;
    writeText('qptError', state.qptError || '');

    const freq = (value, scale) => value > 0 ? `${Math.trunc(value / scale)} MHz` : '--';
    get('qptReadings').hidden = !monitoring;
    writeText('qptMidPower', formatMw(instant?.cpuMidMw));
    writeText('qptLargePower', formatMw(instant?.cpuLargeMw));
    writeText('qptGpuPower', formatMw(instant?.gpuMw));
    writeText('qptCpuPower', formatMw(instant?.cpuTotalMw));
    writeText('qptMidFreq', freq(raw?.cpu0FreqKhz, 1000));
    writeText('qptLargeFreq', freq(raw?.cpu1FreqKhz, 1000));
    writeText('qptGpuFreq', freq(raw?.gpuFreqHz, 1000000));
    const tempNote =
      raw?.cpuTempC != null
        ? `SoC ${raw.cpuTempC.toFixed(1)}°C`
        : 'SoC 硬件能量差值';
    writeText('qptCpuNote', instant?.nspMw >= 1 ? `NSP ${Math.round(instant.nspMw)} mW` : tempNote);

    const history = state.qptIntervals.slice(-60);
    const sparkWrap = get('qptSparklineWrap');
    const cpuVals = history.map((s) => s.cpuTotalMw);
    const gpuVals = history.map((s) => s.gpuMw);
    const measured = [...cpuVals, ...gpuVals].filter(Number.isFinite);
    if (sparkWrap) sparkWrap.hidden = history.length < 2 || !measured.length;
    if (history.length >= 2 && measured.length) {
      const peakMw = Math.max(...measured);
      const scaleMw = Math.max(100, peakMw);
      writeText('qptSparklinePeak', `峰值 ${Math.round(peakMw)} mW`);
      const buildPath = (vals) =>
        vals
          .map((v, i) => {
            if (!Number.isFinite(v)) return '';
            const x = ((i * 300) / Math.max(1, vals.length - 1)).toFixed(1);
            const y = (60 - Math.max(0, Math.min(1, v / scaleMw)) * 56).toFixed(1);
            return `${Number.isFinite(vals[i - 1]) ? 'L' : 'M'}${x},${y}`;
          })
          .join(' ');
      get('qptCpuPath')?.setAttribute?.('d', buildPath(cpuVals));
      get('qptGpuPath')?.setAttribute?.('d', buildPath(gpuVals));
    }

    get('qptStats').hidden = !session;
    if (session) {
      writeText('qptAverage',
        `本轮均值：CPU 合计 ${formatMw(session.avgCpuTotalMw)}（中核 ${formatMw(session.avgCpuMidMw)} / 大核 ${formatMw(
          session.avgCpuLargeMw
        )}） · GPU ${formatMw(session.avgGpuMw)}`);
      const canSavePower = currentPowerRecord(0) !== null;
      get('qptSaveBtn').disabled = !canSavePower;
      writeText('qptSaveHint', canSavePower ? '' : powerRecordHint());
      writeText('qptSaveBtn', bootSetId ? `记录为 Set ${bootSetId} 均功耗` : '档位待确认');
    }
  }

  function renderPowerTab() {
    const records = Object.values(state.savedPowerRecords).sort((a, b) => a.setId - b.setId);
    const baseRec = state.savedPowerRecords[1];

    const recordsHtml = records.length
      ? `
        <div class="card">
          <div class="row-between">
            <div class="title-sm">各档位实测均功耗对比</div>
            <button type="button" class="ghost" id="qptClearRecordsBtn">清空</button>
          </div>
          ${records
            .map((r) => {
              let deltaBadge = '';
              if (r.setId !== 1 && baseRec && baseRec.avgCpuTotalMw > 0) {
                const dm = r.avgCpuTotalMw - baseRec.avgCpuTotalMw;
                const pct = ((dm * 100.0) / baseRec.avgCpuTotalMw).toFixed(1);
                const sign = dm > 0 ? '+' : '';
                const cls = dm < 0 ? 'chip good' : dm > 0 ? 'chip warn' : 'chip';
                deltaBadge = `<span class="${cls} tnum">${sign}${dm} mW (${sign}${pct}%)</span>`;
              }
              const extraParts = [];
              if (r.avgCpu0Mhz > 0 || r.avgCpu1Mhz > 0) extraParts.push(`均频 ${r.avgCpu0Mhz}/${r.avgCpu1Mhz} MHz`);
              if (r.avgCpuTempC !== null && r.avgCpuTempC !== undefined) extraParts.push(`${r.avgCpuTempC.toFixed(1)}°C`);
              const extraHtml = extraParts.length
                ? `<div class="label-xs tnum">${esc(extraParts.join(' · '))}</div>`
                : '';
              return `
                <div class="subbox row-between" style="flex-direction:row;align-items:center">
                  <div>
                    <div class="title-sm tnum">Set ${r.setId} · CPU ${r.avgCpuTotalMw} mW (${r.elapsedSec}s)</div>
                    <div class="label-xs tnum">中核 ${r.avgCpuMidMw} · 大核 ${r.avgCpuLargeMw} · GPU ${r.avgGpuMw} mW</div>
                    ${extraHtml}
                  </div>
                  <div class="row">
                    ${deltaBadge}
                    <button type="button" class="ghost qpt-del-btn" data-set-id="${r.setId}">删除</button>
                  </div>
                </div>
              `;
            })
            .join('')}
        </div>
      `
      : `<div class="card"><div class="title-sm">跨档位功耗对比</div><div class="muted">先在某个档位（如 Set 1）开启监测至少 3 秒并点击「记录为 Set 1 均功耗」，切换到 Set 6 重启后再固定相同负载记录一次，即可直接查看 mW 与百分比差异。</div></div>`;

    return `
      <div class="card" id="qptMonitor">
        <div class="row-between">
          <div>
            <div class="title-md">硬件实时功耗 (QPT)</div>
            <div class="muted tnum" id="qptSubtitle"></div>
          </div>
          <button type="button" id="qptToggleBtn"></button>
        </div>
        <div id="qptNotice" hidden><div class="banner warn" id="qptError"></div></div>
        <div id="qptReadings" hidden>
          <div class="grid-2">
            <div class="subbox">
              <div class="label-xs">中核 cpu-m</div>
              <div class="val-lg tnum" id="qptMidPower"></div>
              <div class="label-xs tnum" id="qptMidFreq"></div>
            </div>
            <div class="subbox">
              <div class="label-xs">大核 cpu-l</div>
              <div class="val-lg tnum" id="qptLargePower"></div>
              <div class="label-xs tnum" id="qptLargeFreq"></div>
            </div>
            <div class="subbox">
              <div class="label-xs">GPU</div>
              <div class="val-lg tnum" id="qptGpuPower"></div>
              <div class="label-xs tnum" id="qptGpuFreq"></div>
            </div>
            <div class="subbox primary">
              <div class="label-xs">CPU 合计 (中核 + 大核)</div>
              <div class="val-lg tnum" id="qptCpuPower"></div>
              <div class="label-xs tnum" id="qptCpuNote"></div>
            </div>
          </div>
          <div class="sparkline-box" id="qptSparklineWrap" style="margin-top:10px" hidden>
            <div class="row-between">
              <span class="label-xs" style="color:var(--primary);font-weight:600">CPU / GPU 实时功耗曲线</span>
              <span class="label-xs tnum" id="qptSparklinePeak"></span>
            </div>
            <svg class="sparkline-svg" viewBox="0 0 300 64" preserveAspectRatio="none" aria-hidden="true">
              <path id="qptGpuPath" fill="none" stroke="var(--good-accent)" stroke-width="1.6" stroke-opacity="0.7" d=""></path>
              <path id="qptCpuPath" fill="none" stroke="var(--primary)" stroke-width="2" d=""></path>
            </svg>
          </div>
        </div>
        <div id="qptStats" hidden>
          <div class="subbox">
            <div class="tnum" style="font-size:13px;font-weight:600" id="qptAverage"></div>
            <div class="muted" id="qptSaveHint"></div>
            <div class="row-between" style="margin-top:6px">
              <button type="button" class="ghost" id="qptResetBtn">重置统计</button>
              <button type="button" id="qptSaveBtn" disabled></button>
            </div>
          </div>
        </div>
      </div>
      ${recordsHtml}
    `;
  }

  function renderVoltageTab(snap, controlsEnabled) {
    const out = [];
    const rows = snap.voltageDiffRows || [];
    const pdp0 = C.summarizeByCluster(rows, 0);
    const pdp1 = C.summarizeByCluster(rows, 1);

    if (snap.isSm8850) {
      const qr = snap.qualityReport;
      out.push(`
        <div class="card primary-hero">
          <div class="row-between">
            <div class="title-md">体质电压表</div>
            ${qr ? '<button type="button" class="ghost" style="color:inherit" id="copyQualityBtn">复制结果</button>' : ''}
          </div>
          ${
            qr
              ? `<div class="row wrap" style="gap:18px">
                  <div><div style="font-size:12px;opacity:.85">综合参考分</div><div class="val-lg tnum" style="font-size:26px">${qr.score}</div></div>
                  ${qr.clusters
                    .map(
                      (cl) =>
                        `<div><div style="font-size:12px;opacity:.85">PDP${cl.domain} · C=${cl.coefficient}</div><div class="val-lg tnum" style="font-size:26px">${cl.score}</div></div>`
                    )
                    .join('')}
                </div>
                <div style="font-size:12px;opacity:.9">两次读取一致 · ${qr.points.length} 个频点 · ${
                  snap.scmiSource === 'ENERGY_MODEL' ? 'debugfs/energy_model 零模块' : 'qcom-scmi-ro.ko'
                }。分数随计划电压变化，仅供参考。</div>`
              : `<div style="font-size:13px">${snap.scmiError ? '读取 SCMI 计划电压后可查看体质参考分。' : '两次读表需通过校验才显示分数，可刷新重试。'}</div>`
          }
        </div>
      `);
    }

    const baseBadge =
      snap.baselineSource === 'VOLTSET'
        ? '<span class="chip good">VoltSet 原厂基线</span>'
        : snap.baselineSource === 'SUNTUNER'
        ? '<span class="chip good">已复用 SunTuner 基线</span>'
        : '<span class="chip warn">暂无原厂基线</span>';

    const bootText =
      snap.bootSet.firmwareIndex != null
        ? `固件锁定 Set ${snap.bootSet.firmwareIndex}`
        : snap.bootSet.inferredFromScmi && snap.bootCpussIndex !== null
        ? `本次开机 Set ${snap.bootCpussIndex}（SCMI 实测确认）`
        : snap.bootCpussIndex !== null
        ? `本次开机推定 Set ${snap.bootCpussIndex}`
        : '本次开机档待确认';
    const srcText = snap.scmiSource === 'ENERGY_MODEL' ? ' · energy_model 零模块' : snap.scmiSource === 'KERNEL_MODULE' ? ' · 内核模块' : '';
    const cprh = C.assessCprhDrift(snap.bootCpussIndex, rows);

    out.push(`
      <div class="card">
        <div class="row-between">
          <div>
            <div class="title-md">SCMI 计划电压对比</div>
            <div class="muted">${esc(bootText + srcText)}</div>
          </div>
          ${baseBadge}
        </div>
        <div class="grid-2">
          <div class="subbox">
            <div class="label-xs">小核 PDP0 (CPU0–5)</div>
            <div class="val-md tnum ${pdp0.minDeltaMv < 0 ? 'good-text' : ''}">${
              pdp0.minDeltaMv !== null ? esc(C.formatRange(pdp0.minDeltaMv, pdp0.maxDeltaMv)) : `共 ${pdp0.totalBins} 档`
            }</div>
            <div class="label-xs tnum">${pdp0.loweredBins > 0 || pdp0.unchangedBins > 0 || pdp0.raisedBins > 0 ? `降压 ${pdp0.loweredBins}/${pdp0.totalBins} 档` : '等待基线对比'}</div>
          </div>
          <div class="subbox">
            <div class="label-xs">大核 PDP1 (CPU6–7)</div>
            <div class="val-md tnum ${pdp1.minDeltaMv < 0 ? 'good-text' : ''}">${
              pdp1.minDeltaMv !== null ? esc(C.formatRange(pdp1.minDeltaMv, pdp1.maxDeltaMv)) : `共 ${pdp1.totalBins} 档`
            }</div>
            <div class="label-xs tnum">${pdp1.loweredBins > 0 || pdp1.unchangedBins > 0 || pdp1.raisedBins > 0 ? `降压 ${pdp1.loweredBins}/${pdp1.totalBins} 档` : '等待基线对比'}</div>
          </div>
        </div>
        ${
          cprh.isLikelyCprhDrift
            ? `<div class="banner info">Set 1 检测到 ${cprh.affectedBins} 个频点出现 ${esc(
                C.formatRange(cprh.minDeltaMv, cprh.maxDeltaMv)
              )} 偏移：这是每次冷启 PDP0 CPRH 老化传感器重测并在 4 mV 步进取整引起的正常校准波动，可点击下方按钮以本次冷启刷新原厂基线。</div>`
            : ''
        }
        ${
          snap.canSaveStockBaseline
            ? `<button type="button" class="full" id="captureBaselineBtn" ${controlsEnabled ? '' : 'disabled'}>${
                snap.baselineSource === 'VOLTSET' ? '刷新 Set 1 原厂基线（以本次冷启为准）' : '在 Set 1 采集并保存为 VoltSet 原厂基线'
              }</button>`
            : snap.baselineSource === 'NONE'
            ? '<div class="muted">提示：切换回 Set 1 并重启后刷新，应用会自动保存原厂 SCMI 基线用于对比实际降压幅度。</div>'
            : ''
        }
      </div>
    `);

    if (snap.scmiError) {
      out.push(`<div class="card warn-box"><div class="title-sm">未能读取 SCMI 电压表</div><div style="font-size:13px">${esc(snap.scmiError)}<br>内核：${esc(snap.kernelRelease)}</div></div>`);
      return out.join('');
    }

    if (state.cprRails || state.cprRailsError) {
      if (state.cprRails) {
        const cr = state.cprRails;
        const badge = cr.key7Active
          ? `<span class="chip good tnum">Key 7 生效 · ${cr.affectedRailCount}/${cr.rails.length} 轨降压</span>`
          : `<span class="chip tnum">原厂熔丝 · ${cr.rails.length} 轨</span>`;
        const railItems = cr.rails
          .map((rail) => {
            const desc = C.describeCprRail(rail.id, rail.rawName);
            const deltaStr = !cr.key7Active
              ? `${rail.minStockMv}–${rail.maxStockMv} mV`
              : rail.affectedLevels === 0
              ? '无变化'
              : rail.minDeltaMv === rail.maxDeltaMv
              ? C.formatSignedMv(rail.minDeltaMv)
              : C.formatRange(rail.minDeltaMv, rail.maxDeltaMv);
            const cls = !cr.key7Active || rail.affectedLevels === 0 ? 'chip tnum' : desc.risk ? 'chip warn tnum' : 'chip good tnum';
            const rowsHtml = rail.levels
              .map(
                (l) =>
                  `<div class="detail-row tnum"><span class="mono">vlvl ${l.vlvl}</span><span>${
                    cr.key7Active ? `${l.stockLoMv}–${l.stockHiMv} → ${l.key7LoMv}–${l.key7HiMv} mV` : `${l.stockLoMv}–${l.stockHiMv} mV`
                  }</span><span class="${l.deltaHiMv < 0 ? 'good-text' : 'muted'}">${
                    cr.key7Active && l.deltaHiMv !== 0 ? C.formatSignedMv(l.deltaHiMv) : '—'
                  }</span></div>`
              )
              .join('');
            return `
              <details class="subbox" style="padding:8px 10px">
                <summary class="row-between" style="cursor:pointer;list-style:none">
                  <span><strong class="mono">${esc(desc.code)}</strong> · ${esc(desc.title)}</span>
                  <span class="${cls}">${esc(deltaStr)}</span>
                </summary>
                <div class="muted" style="font-size:12px;margin-top:4px">${esc(desc.short)} · ${rail.levels.length} 档 · ${
                  rail.isClosedLoop ? '闭环' : '开环'
                }</div>
                <div style="margin-top:6px">${rowsHtml}</div>
              </details>
            `;
          })
          .join('');
        out.push(`
          <div class="card">
            <div class="row-between">
              <div>
                <div class="title-md">系统电源轨计划</div>
                <div class="muted" style="font-size:12px">xbl${esc(cr.slot)} + QFPROM（${esc(cr.engine || 'CPR')} · ${(
                  cr.elapsedUs / 1000
                ).toFixed(1)} ms）；不含 CPU OEM Set</div>
              </div>
              ${badge}
            </div>
            <div style="display:flex;flex-direction:column;gap:8px">${railItems}</div>
          </div>
        `);
      } else {
        out.push(
          `<div class="card warn-box"><div class="title-sm">未能读取系统电源轨</div><div style="font-size:13px">${esc(
            state.cprRailsError
          )}</div></div>`
        );
      }
    }

    const filtered = state.clusterFilter === null ? rows : rows.filter((r) => r.domain === state.clusterFilter);
    const maxMv = Math.max(1, ...rows.map((r) => Math.max(r.currentMv, r.baselineMv || 0)));

    out.push(`
      <div class="filter-chips">
        <button type="button" class="filter-chip ${state.clusterFilter === null ? 'active' : ''}" data-filter="all">全部 (${rows.length})</button>
        <button type="button" class="filter-chip ${state.clusterFilter === 0 ? 'active' : ''}" data-filter="0">小核 PDP0 (${pdp0.totalBins})</button>
        <button type="button" class="filter-chip ${state.clusterFilter === 1 ? 'active' : ''}" data-filter="1">大核 PDP1 (${pdp1.totalBins})</button>
      </div>
    `);

    if (filtered.length) {
      const tableRows = [];
      filtered.forEach((r, idx) => {
        if (state.clusterFilter === null && (idx === 0 || filtered[idx - 1].domain !== r.domain)) {
          tableRows.push(`<div class="table-group">${r.domain === 0 ? 'PDP0 · CPU0–5' : 'PDP1 · CPU6–7'}</div>`);
        }
        const d = r.deltaMv;
        let pill = `<span class="chip tnum">${r.expectedCdbCxMv !== null ? `目标 ${C.formatSignedMv(r.expectedCdbCxMv)}` : '--'}</span>`;
        let barCls = 'bar-fill';
        if (d !== null && d !== undefined) {
          if (d < 0) {
            pill = `<span class="chip good tnum">${d} mV</span>`;
            barCls = 'bar-fill good';
          } else if (d > 0) {
            pill = `<span class="chip warn tnum">+${d} mV</span>`;
            barCls = 'bar-fill warn';
          } else {
            pill = '<span class="chip tnum">0 mV</span>';
          }
        }
        const pct = Math.min(100, Math.max(5, (r.currentMv * 100) / maxMv)).toFixed(1);
        tableRows.push(`
          <div class="table-row">
            <div class="table-cols tnum">
              <span class="mono" style="font-weight:600">${esc(C.formatFreqMhz(r.freqKhz))}</span>
              <span class="right muted">${r.baselineMv ?? '--'}</span>
              <span class="right" style="font-weight:600">${r.currentMv} mV</span>
              <span class="right">${pill}</span>
            </div>
            <div class="bar-track"><div class="${barCls}" style="width:${pct}%"></div></div>
          </div>
        `);
      });

      out.push(`
        <div class="card table-card">
          <div class="table-head">
            <span>频率</span><span class="right">原厂</span><span class="right">当前</span><span class="right">基线差值</span>
          </div>
          ${tableRows.join('')}
        </div>
      `);
    }

    return out.join('');
  }
