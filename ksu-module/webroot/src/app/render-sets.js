  // ---- Modals & Set Actions ----
  function closeModal() {
    const backdrop = document.getElementById('modalBackdrop');
    if (backdrop) backdrop.classList.remove('open');
  }

  function renderSetSwitchPreview(target, snapshot) {
    if (!target) return '';
    const scmiIndex = snapshot.bootSet.scmiSwitchReferenceIndex ?? null;
    const running = snapshot.setEstimates?.[scmiIndex ?? snapshot.bootCpussIndex];
    if (!running || target.setId === running.setId) return '';
    const rows = [C.compareClusterEstimates(target.clus0, running.clus0), C.compareClusterEstimates(target.clus1, running.clus1)]
      .filter(Boolean)
      .map((s) => `<div class="tnum">${s.domain === 0 ? '小核' : '大核'} ${esc(C.formatRange(s.minDeltaMv, s.maxDeltaMv))} · 降低 ${s.loweredBins} / 持平 ${s.unchangedBins} / 升高 ${s.raisedBins} 个频点</div>`);
    if (!rows.length) return '';
    const referenceLabel = scmiIndex !== null ? `SCMI 推定的 Set ${running.setId}` : `本次开机 Set ${running.setId}`;
    return `<div class="subbox"><div class="label-xs">相对${referenceLabel} 的同频 CX 变化（估算）</div>${rows.join('')}</div>`;
  }

  function openApplyModal(setId) {
    const snap = state.snapshot;
    if (!snap || state.loading || state.busyAction || state.error || !snap.canSelectSet(setId)) return;
    const target = snap.pdpCdb?.sets.find((s) => s.setId === setId);
    if (!target && setId !== 1) return;
    const globalIdx = snap.sdamGlobalIndex;
    const rawDec = (setId << 4) | globalIdx;
    const targetHex = `0x${(rawDec | 0x88).toString(16).toUpperCase().padStart(2, '0')}`;
    const currentHex = snap.reg7151Hex ? `0x${snap.reg7151Hex.toUpperCase()}` : '--';
    const est = snap.setEstimates?.[setId];
    const estLine =
      est && (est.clus0 || est.clus1)
        ? `<div class="title-sm tnum">相对 Set 1 的 CX 估算：小核 ${
            est.clus0 ? C.formatRange(est.clus0.minDeltaMv, est.clus0.maxDeltaMv) : '--'
          } · 大核 ${est.clus1 ? C.formatRange(est.clus1.minDeltaMv, est.clus1.maxDeltaMv) : '--'}</div>`
        : '';

    const warnHtml =
      snap.cdtStatus.key7Enabled || target?.isAggressive
        ? `<div class="banner danger">
            ${
              snap.cdtStatus.key7Enabled
                ? (setId === 1
                  ? '<div>CDT Key 7 已开启。恢复 Set 1 只会重置 OEM 档位。</div>'
                  : `<div>CDT Key 7 已开启，可能与 Set ${setId} 叠加降压。上面的估算仅覆盖 OEM 档位。</div>`)
                : ''
            }
            ${
              target?.isAggressive
                ? `<div>激进提示：Set ${target.setId} 最大 CX 降压达到 ${Math.min(
                    target.clus0.minCxMv,
                    target.clus1.minCxMv
                  )} mV，建议先从小档位逐步测试稳定性。</div>`
                : ''
            }
          </div>`
        : '';

    const rules = target
      ? `<div class="subbox">
        <div class="label-xs">表定偏移（pdp_cdb）</div>
        <div class="tnum" style="font-size:13px">小核 PDP0：CX ${esc(C.formatRange(target.clus0.minCxMv, target.clus0.maxCxMv))}，MX ${esc(C.formatRange(target.clus0.minMxMv, target.clus0.maxMxMv))}</div>
        <div class="tnum" style="font-size:13px">大核 PDP1：CX ${esc(C.formatRange(target.clus1.minCxMv, target.clus1.maxCxMv))}，MX ${esc(C.formatRange(target.clus1.minMxMv, target.clus1.maxMxMv))}</div>
        ${estLine}
      </div>`
      : '<div class="muted">未读到固件档位表，可恢复默认 CPU 档位 Set 1。</div>';
    const modal = document.getElementById('modalContent');
    modal.innerHTML = `
      <div class="title-md">确认写入 Set ${setId}</div>
      <div class="tnum">CPU 目标为 Set ${setId}，Global 保持 ${globalIdx}。SDAM2 0x7151 将从 ${esc(currentHex)} 变为 ${esc(targetHex)}。</div>
      <div>${setId === 1 ? '将先关闭开机自动写入，再暂存 Set 1。重启后请核对实际档位。' : '如已开启开机自动写入，将在校验通过后同步目标档位。'}</div>
      ${rules}
      ${renderSetSwitchPreview(est, snap)}
      ${warnHtml}
      <div class="muted">注意：SDAM2 在正常重启与断电前都会保持，且 XBL 无死机看门狗自动回退；若新档位不稳定无法进系统，需长按电源硬重启或通过 9008/已备份方式排查。</div>
      <div class="row-between" style="justify-content:flex-end">
        <button id="modalCancel" type="button">取消</button>
        <button id="modalConfirm" class="primary" type="button">确认写入</button>
      </div>
    `;
    document.getElementById('modalBackdrop').classList.add('open');
    document.getElementById('modalCancel').onclick = closeModal;
    document.getElementById('modalConfirm').onclick = async () => {
      closeModal();
      await confirmApplySet(snap, setId);
    };
  }

  async function confirmApplySet(snap, targetSetId) {
    if (snap !== state.snapshot || state.loading || state.busyAction || state.error || !snap.canSelectSet(targetSetId)) {
      showToast('设备状态已变化，请重新确认档位');
      return;
    }
    state.busyAction = `正在写入 Set ${targetSetId}…`;
    render();
    try {
      const args = [
        'set_override',
        snap.bootId,
        targetSetId,
        snap.sdamCpussIndex,
        snap.sdamGlobalIndex,
      ];
      if (targetSetId !== 1 && snap.pdpCdbSha256) args.push(snap.pdpCdbSha256);
      const out = await runBackendSmall(args);
      const { values: kv, blocks } = C.parseBackendOutput(out);
      if (kv.SDAM_CPUSS_IDX !== String(targetSetId) || kv.SDAM_GLOBAL_IDX !== String(snap.sdamGlobalIndex)) {
        throw new Error('写后读数与确认的 CPU / Global 档位不符，请刷新核对');
      }
      if (blocks.AUTO_RESTORE_CONF === undefined) throw new Error('开机自动写入配置未确认，请刷新核对');
      const config = C.parseAutoRestoreConfig(blocks.AUTO_RESTORE_CONF);
      if (targetSetId === 1 && (kv.AUTO_RESTORE_SYNC !== 'disabled' || config.enabled)) {
        throw new Error('未确认关闭开机自动写入，请刷新核对');
      }
      const newCpuss = targetSetId;
      const newGlobal = snap.sdamGlobalIndex;
      const newReg = kv.REG_7151 && kv.REG_7151 !== 'unavailable' ? kv.REG_7151 : null;
      const updated = {
        ...snap,
        bootSet: C.computeBootSetStatus({
          firstSdamIndex: snap.bootSet.firstSdamIndex,
          previousTargetIndex: snap.bootSet.previousTargetIndex,
          stagedThisBootIndex: newCpuss,
          firmwareIndex: snap.bootSet.firmwareIndex,
          scmiInferredIndex: snap.bootSet.scmiInferredIndex ?? null,
          scmiInferenceSummary: snap.bootSet.scmiInferenceSummary ?? null,
          scmiAmbiguousAcrossDriftModels: snap.bootSet.scmiAmbiguousAcrossDriftModels,
          scmiUsedHint: snap.bootSet.scmiUsedHint,
        }),
        sdamCpussIndex: newCpuss,
        sdamGlobalIndex: newGlobal,
        reg7151Hex: newReg,
      };
      updated.compatibility = C.evaluateCompatibility(updated);
      state.snapshot = C.enrichSnapshotHelpers(updated);
      // Use the backend's locked result. Never replay a stale enabled flag after a restore.
      state.autoRestore = config;
      const syncNote = kv.AUTO_RESTORE_SYNC === 'disabled' ? '（已同时关闭开机自动写入）'
        : kv.AUTO_RESTORE_SYNC === 'updated' ? `（开机自动写入已同步为 Set ${newCpuss}）`
        : kv.AUTO_RESTORE_SYNC === 'failed' ? '；未能同步开机目标，请核对开机配置。' : '';
      showToast((state.snapshot.pendingReboot ? `已写入 Set ${newCpuss}，下次开机核对` : `SDAM 已读回 Set ${newCpuss}`) + syncNote);
    } catch (e) {
      state.error = e.message || '写入结果未确认，请刷新核对';
    } finally {
      state.busyAction = null;
      render();
    }
  }

  function openRebootModal() {
    const snap = state.snapshot;
    if (!snap || state.loading || state.busyAction || state.error || !snap.pendingReboot) return;
    const modal = document.getElementById('modalContent');
    modal.innerHTML = `
      <div class="title-md">确认立即重启？</div>
      <div>设备将立即重启。下次打开 VoltSet 时会核对 SDAM 是否仍为 Set ${snap.pendingSetIndex}。</div>
      <div class="row-between" style="justify-content:flex-end">
        <button id="modalCancel" type="button">取消</button>
        <button id="modalConfirm" class="primary" type="button">立即重启</button>
      </div>
    `;
    document.getElementById('modalBackdrop').classList.add('open');
    document.getElementById('modalCancel').onclick = closeModal;
    document.getElementById('modalConfirm').onclick = async () => {
      closeModal();
      if (snap !== state.snapshot || state.loading || state.busyAction || state.error || !snap.pendingReboot) {
        showToast('设备状态已变化，请重新确认重启');
        return;
      }
      state.busyAction = '正在请求重启…';
      render();
      try {
        await runBackendSmall(['reboot', snap.bootId, snap.pendingSetIndex, snap.sdamGlobalIndex]);
        showToast('已请求重启');
      } catch (e) {
        state.error = e.message || '重启请求失败，请刷新后重试';
      } finally {
        state.busyAction = null;
        render();
      }
    };
  }

  async function captureStockBaselineManual() {
    const snap = state.snapshot;
    if (!snap || !snap.canSaveStockBaseline || state.busyAction || state.loading) return;
    const isRefresh = snap.baselineSource === 'VOLTSET';
    state.busyAction = isRefresh ? '正在刷新 Set 1 原厂基线…' : '正在采集 Set 1 原厂基线…';
    render();
    try {
      state.snapshot = await saveBaselineForSnapshot(snap);
      showToast(`${isRefresh ? '已刷新' : '已保存'}原厂基线（${state.snapshot.baselinePoints.length} 个频点）`);
    } catch (e) {
      showToast(e.message || '采集基线失败');
    } finally {
      state.busyAction = null;
      render();
    }
  }

  // ---- Rendering ----
  function renderHeroSetsCard(snap, controlsEnabled, meas0, meas1) {
    const running = snap.bootCpussIndex;
    const sdamIdx = snap.sdamCpussIndex;
    const sdamLabel = sdamIdx === null || sdamIdx === undefined ? '--' : sdamIdx === 0 ? '索引 0' : `Set ${sdamIdx}`;
    const regStr = snap.reg7151Hex ? `0x${snap.reg7151Hex.toUpperCase()}` : '--';
    const liveTitle = running !== null ? `Set ${running}` : snap.bootSet.rebootReadbackMismatch ? '待刷新' : '未确认';
    let liveDetail = '读取固件或开机首次记录中';
    if (snap.bootSet.firmwareIndex != null) liveDetail = 'pdp_cdb 强制覆盖生效中';
    else if (snap.bootSet.inferredFromScmi) liveDetail = 'SCMI 实测确认';
    else if (snap.bootSet.stockResetToZeroAfterSet1 && running === 1) liveDetail = '还原 Set 1 后默认档';
    else if (running !== null) liveDetail = '由本次开机首次 SDAM 读回推定';
    else if (snap.bootSet.firstSdamIndex === 0 && snap.bootSet.previousTargetIndex == null) liveDetail = 'SDAM 初始索引 0';
    else if (snap.bootSet.rebootReadbackMismatch) liveDetail = '重启后 SDAM 与上次写入不一致';

    const cdtChip = snap.cdtStatus.key7Enabled
      ? '<span class="chip danger">CDT Key7 已启用</span>'
      : snap.cdtStatus.state === 'CORRUPT'
      ? '<span class="chip danger">CDT 异常</span>'
      : snap.cdtStatus.state === 'EMPTY' || snap.cdtStatus.state === 'STOCK'
      ? '<span class="chip good">CDT Key7 未开启</span>'
      : '<span class="chip">CDT 未知</span>';

    const cdtBanner =
      snap.cdtStatus.key7Enabled || snap.cdtStatus.state === 'CORRUPT'
        ? `<div class="banner danger">
            <strong>${snap.cdtStatus.key7Enabled ? '警告：CDT Key 7（SLT+ACD）当前已开启！' : '警告：CDT 分区状态异常'}</strong>
            <div style="margin-top:4px">${esc(snap.cdtStatus.detail)}</div>
          </div>`
        : '';

    const prevTarget = snap.bootSet.previousTargetIndex;
    const firstRead = snap.bootSet.firstSdamIndex;
    let readbackNotice = '';
    if (snap.sdamResetAfterBoot && running !== null) {
      const liveLabel = sdamIdx === 0 ? '索引 0' : `Set ${sdamIdx}`;
      const rearmBtn =
        snap.activeBootSet
          ? `<div class="row" style="margin-top:8px"><button type="button" class="primary" id="rearmBootSetBtn" ${
              controlsEnabled && snap.canSelectSet(running) ? '' : 'disabled'
            }>立即补写 Set ${running}（防掉档）</button></div>`
          : '';
      readbackNotice = `<div class="banner warn">
        <strong>Set ${running} 降压已生效，但 SDAM2 已被重置</strong>
        <div style="margin-top:4px">本次开机 SCMI 实测已按 Set ${running} 运行，但 SDAM2 当前读回为 ${liveLabel}；直接再次重启会掉档。建议补写并开启下方「开机自动补写」。</div>
        ${rearmBtn}
      </div>`;
    } else if (snap.bootSet.sdamUnappliedByFirmware) {
      readbackNotice = `<div class="banner warn">注意：SDAM 读回 Set ${firstRead}，但 SCMI 实测电压与原厂 Set 1 一致，本机固件可能未应用 SDAM 档位。</div>`;
    } else if (prevTarget != null && firstRead != null) {
      if (snap.bootSet.rebootReadbackMismatch) {
        const observed = firstRead === 0 ? '索引 0' : `Set ${firstRead}`;
        if (snap.bootSet.inferredFromScmi && running !== null && running >= 2 && running <= 7 && sdamIdx === running) {
          readbackNotice = `<div class="good-text" style="font-size:12px">SCMI 实测 Set ${running} 已生效 · SDAM2 已补写保持 Set ${sdamIdx}</div>`;
        } else if (snap.bootSet.inferredFromScmi && running === 1) {
          readbackNotice = `<div class="banner warn">重启后已掉档：上次写入 Set ${prevTarget}，本次开机 SDAM（${observed}）与 SCMI 实测均回落至 Set 1。可开启下方「开机自动补写」防掉档。</div>`;
        } else {
          readbackNotice = `<div class="banner warn">重启后读回不一致。上次写入 Set ${prevTarget}，本次首次读回 ${observed}。若有原厂基线，将通过 SCMI 实测核对实际生效档位。</div>`;
        }
      } else {
        readbackNotice = snap.bootSet.stockResetToZeroAfterSet1
          ? `<div class="good-text" style="font-size:12px">重启后 SDAM 归零（索引 0，默认 Set 1），与上次还原 Set 1 一致</div>`
          : `<div class="good-text" style="font-size:12px">重启后 SDAM 读回与上次写入一致 · Set ${firstRead}</div>`;
      }
    }

    const hasMeasured = (meas0 && meas0.minDeltaMv !== null) || (meas1 && meas1.minDeltaMv !== null);
    let measuredBox = '';
    if (hasMeasured) {
      const hasLowered = (meas0 && meas0.loweredBins > 0) || (meas1 && meas1.loweredBins > 0);
      const lines = [];
      if (meas0 && meas0.minDeltaMv !== null) {
        lines.push(`<div class="tnum" style="font-size:12px">小核 PDP0：${esc(C.formatRange(meas0.minDeltaMv, meas0.maxDeltaMv))}（降压 ${meas0.loweredBins}/${meas0.totalBins} 档）</div>`);
      }
      if (meas1 && meas1.minDeltaMv !== null) {
        lines.push(`<div class="tnum" style="font-size:12px">大核 PDP1：${esc(C.formatRange(meas1.minDeltaMv, meas1.maxDeltaMv))}（降压 ${meas1.loweredBins}/${meas1.totalBins} 档）</div>`);
      }
      measuredBox = `<div class="${hasLowered ? 'banner good' : 'subbox'}"><div class="label-xs" style="font-weight:600">本机实测 SCMI 降幅</div>${lines.join('')}</div>`;
    } else if (
      snap.baselineSource === 'NONE' &&
      !snap.scmiError &&
      snap.bootSet.firstSdamIndex === 0 &&
      snap.bootSet.previousTargetIndex == null &&
      !snap.overrideLockedByFirmware
    ) {
      measuredBox = `<div class="banner info">检测到出厂默认索引 0：点击下方「还原默认 Set 1」并重启一次，即可自动采集原厂基线，后续每次开机都将支持 SCMI 实测核对。</div>`;
    }

    const pendingBanner = snap.pendingReboot
      ? `<div class="banner warn">
          <div class="row-between">
            <div>
              <strong>已设定下次开机为 Set ${snap.pendingSetIndex}</strong>
              <div style="margin-top:2px">${snap.pendingSetIndex === 1
                ? 'SDAM 写入成功不等于电压已恢复；请完整重启后核对。'
                : `当前硬件仍按 ${running !== null ? `Set ${running}` : '开机原状态'} 运行，需完整重启。`}</div>
            </div>
            <div class="row wrap">
              <button type="button" id="rebootBtn" ${controlsEnabled ? '' : 'disabled'}>立即重启</button>
              ${
                running !== null && snap.activeBootSet
                  ? `<button type="button" id="revertBootSetBtn" ${controlsEnabled && snap.canSelectSet(running) ? '' : 'disabled'}>撤回至 Set ${running}</button>`
                  : ''
              }
            </div>
          </div>
        </div>`
      : '';

    const resetBtn =
      sdamIdx !== null && (sdamIdx !== 1 || snap.needsStockRestage) && !snap.overrideLockedByFirmware
        ? `<button type="button" id="resetSet1Btn" ${controlsEnabled && snap.canSelectSet(1) ? '' : 'disabled'}>${snap.needsStockRestage ? '重新写入默认 Set 1' : '还原默认 Set 1'}</button>`
        : '';

    const abnormalBootBanner =
      snap.systemProbe && (snap.systemProbe.isAbnormalBoot || snap.systemProbe.hasPstoreCrash)
        ? `<div class="banner warn">
            <strong>检测到异常重启或内核崩溃线索</strong>
            ${snap.systemProbe.bootReason ? `<div style="margin-top:4px">上次启动原因：${esc(snap.systemProbe.bootReason)}</div>` : ''}
            ${snap.systemProbe.pstoreCrash ? `<div style="margin-top:2px" class="mono">${esc(snap.systemProbe.pstoreCrash)}</div>` : ''}
          </div>`
        : '';

    return `
      ${cdtBanner}
      ${abnormalBootBanner}
      <div class="card">
        <div class="row-between">
          <div>
            <div class="title-md">CPU 调压状态</div>
            <div class="muted">${esc(snap.deviceModel)} (${esc(snap.deviceName)})</div>
          </div>
          ${cdtChip}
        </div>
        <div class="grid-2">
          <div class="subbox primary">
            <div class="label-xs">当前硬件运行推定</div>
            <div class="val-lg tnum">${esc(liveTitle)}</div>
            <div class="label-xs">${esc(liveDetail)}</div>
          </div>
          <div class="subbox">
            <div class="label-xs">SDAM2 设定 (0x7151)</div>
            <div class="val-lg tnum">${esc(sdamLabel)}</div>
            <div class="label-xs tnum">${esc(regStr)} · Global ${snap.sdamGlobalIndex ?? '--'}</div>
          </div>
        </div>
        ${snap.bootSet.scmiAmbiguousAcrossDriftModels
          ? '<div class="banner warn">SCMI 曲线无法唯一确认开机档位。仅凭此结果，无需重启。</div>'
          : ''}
        ${readbackNotice}
        ${measuredBox}
        ${pendingBanner}
        ${snap.needsStockRestage && !snap.sdamResetAfterBoot
          ? '<div class="banner warn">SDAM 已读回 Set 1，但 SCMI 更符合降压档；不能确认电压已恢复。</div>'
          : ''}
        ${resetBtn ? `<div class="row">${resetBtn}</div>` : ''}
      </div>
    `;
  }

  function formatEstimateMicroNote(estimate) {
    const hasRoundingLoss = (estimate.bins || []).some(
      (b) => !b.clampedByFloor && !b.clampedByMonotonicity && b.deltaMv !== b.cdbOffsetMv
    );
    const notes = [];
    if (estimate.loweredBins > 0 && estimate.loweredBins < estimate.totalBins) {
      notes.push(`降压 ${estimate.loweredBins}/${estimate.totalBins} 档`);
    }
    if (estimate.floorClampedBins > 0) notes.push(`${estimate.floorClampedBins} 档触及下限`);
    if (estimate.monotonicityClampedBins > 0) notes.push(`${estimate.monotonicityClampedBins} 档受单调限位`);
    if (estimate.ceilingRiskBins > 0) notes.push(`${estimate.ceilingRiskBins} 档原厂顶上限`);
    if (notes.length) return notes.join(' · ');
    if (estimate.loweredBins === estimate.totalBins && !hasRoundingLoss) return `全 ${estimate.totalBins} 档按表定生效`;
    if (estimate.loweredBins === estimate.totalBins) return `全 ${estimate.totalBins} 档降压 · 4mV 步进收敛`;
    if ((estimate.bins || []).some((b) => b.cdbOffsetMv < 0)) return `降压 0/${estimate.totalBins} 档 · 4mV 步进收敛`;
    if (estimate.maxDeltaMv > 0) return `无降压频点（共 ${estimate.totalBins} 档）`;
    return `保持原厂（共 ${estimate.totalBins} 档）`;
  }

  function renderClusterSummary(title, summary, measured, estimate) {
    if (measured && measured.minDeltaMv !== null) {
      return `
        <div class="subbox">
          <div class="label-xs">${title}</div>
          <div class="val-md tnum ${measured.minDeltaMv < 0 ? 'good-text' : ''}">实测 ${esc(C.formatRange(measured.minDeltaMv, measured.maxDeltaMv))}</div>
          <div class="label-xs tnum">表定 CX ${esc(C.formatRange(summary.minCxMv, summary.maxCxMv))} · MX ${esc(C.formatRange(summary.minMxMv, summary.maxMxMv))}</div>
          <div class="label-xs tnum">降压 ${measured.loweredBins}/${measured.totalBins} 档</div>
        </div>
      `;
    }
    if (estimate) {
      const prefix = estimate.hasRoundingVariance || estimate.ceilingRiskBins > 0 ? '预计约' : '预计';
      const micro = formatEstimateMicroNote(estimate);
      return `
        <div class="subbox">
          <div class="label-xs">${title}</div>
          <div class="val-md tnum ${estimate.minDeltaMv < 0 ? 'good-text' : ''}">${prefix} ${esc(C.formatRange(estimate.minDeltaMv, estimate.maxDeltaMv))}</div>
          <div class="label-xs tnum">表定 CX ${esc(C.formatRange(summary.minCxMv, summary.maxCxMv))} · MX ${esc(C.formatRange(summary.minMxMv, summary.maxMxMv))}</div>
          <div class="label-xs tnum">${esc(micro)}</div>
        </div>
      `;
    }
    return `
      <div class="subbox">
        <div class="label-xs">${title}</div>
        <div class="val-md tnum ${summary.minCxMv < 0 ? 'good-text' : ''}">表定 CX ${esc(C.formatRange(summary.minCxMv, summary.maxCxMv))}</div>
        <div class="label-xs tnum">表定 MX ${esc(C.formatRange(summary.minMxMv, summary.maxMxMv))}</div>
      </div>
    `;
  }

  function renderClusterDetailBlock(title, summary, estimate) {
    const entriesHtml = summary.entries
      .map((e) => {
        const lbl = e.mode === 'FREQ' ? C.formatFreqMhz(e.value) : e.mode === 'PSTATE' ? `P-State #${e.value}` : `#${e.value}`;
        return `
          <div class="detail-row tnum">
            <span class="mono">${esc(lbl)}</span>
            <span class="muted" style="font-size:11px">叠加 ${esc(C.formatSignedMv(e.rawDeltaCxMv))}/${esc(C.formatSignedMv(e.rawDeltaMxMv))}</span>
            <strong class="${e.effectiveCxMv < 0 ? 'good-text' : ''}">CX ${esc(C.formatSignedMv(e.effectiveCxMv))} · MX ${esc(C.formatSignedMv(e.effectiveMxMv))}</strong>
          </div>
        `;
      })
      .join('');

    const limited = (estimate ? estimate.bins : []).filter((b) => b.deltaMv !== b.cdbOffsetMv || b.atStockCeiling);
    const limitedHtml = limited.length
      ? `<div class="muted" style="font-size:12px;font-weight:600;margin-top:6px">本机受限频点预览 (${limited.length} 档)</div>` +
        limited
          .map((b) => {
            const r = [];
            if (b.clampedByFloor) r.push(`触及下限 ${b.floorMv}`);
            if (b.clampedByMonotonicity) r.push('单调限位');
            if (b.atStockCeiling) r.push(`原厂顶上限 ${b.ceilMv}`);
            if (!r.length) r.push(b.cdbOffsetMv % 4 !== 0 && b.deltaMv !== b.cdbOffsetMv ? '4mV 对齐' : '步进收敛');
            return `<div class="detail-row tnum"><span class="mono">${esc(C.formatFreqMhz(b.freqKhz))}</span><span class="${
              b.deltaMv < 0 ? 'good-text' : ''
            }">${b.baselineMv}→${b.estimatedMv} (${esc(C.formatSignedMv(b.deltaMv))})</span><span class="warn-text" style="font-size:11px">${esc(
              r.join('·')
            )}</span></div>`;
          })
          .join('')
      : '';

    return `
      <div>
        <div class="title-sm" style="margin-bottom:4px">${title}</div>
        <div class="detail-row subbox tnum" style="flex-direction:row;justify-content:space-between">
          <span>全局基底 ALL</span>
          <strong>CX ${esc(C.formatSignedMv(summary.allCxMv))} / MX ${esc(C.formatSignedMv(summary.allMxMv))}</strong>
        </div>
        ${entriesHtml}
        ${limitedHtml}
      </div>
    `;
  }

  function renderAutoRestoreCard(snap, controlsEnabled) {
    const sets = (snap.pdpCdb ? snap.pdpCdb.sets : []).filter((s) => s.setId >= 2 && s.setId <= 7);
    const defaultTarget =
      state.autoRestore.targetSet ||
      (snap.sdamCpussIndex >= 2 && snap.sdamCpussIndex <= 7 ? snap.sdamCpussIndex : null) ||
      (snap.bootCpussIndex >= 2 && snap.bootCpussIndex <= 7 ? snap.bootCpussIndex : null) ||
      (sets.length ? sets[sets.length - 1].setId : 2);

    const cdtKey7Risk = Boolean(snap.cdtStatus && snap.cdtStatus.key7Enabled);
    let hardBlockReason = null;
    if (!snap.canWriteOverrides) hardBlockReason = '缺少 SDAM 写入权限或接口';
    else if (snap.overrideLockedByFirmware) hardBlockReason = 'pdp_cdb 固件已强制锁档';
    else if (!['EMPTY', 'STOCK', 'SLT_ENABLED'].includes(snap.cdtStatus.state)) hardBlockReason = '无法确认 CDT 分区状态';
    else if (!snap.pdpCdbSha256) hardBlockReason = '缺少 pdp_cdb 指纹';
    else if (snap.compatibility.level === 'UNSUPPORTED') hardBlockReason = '当前设备兼容性检测未通过';
    else if (!sets.length) hardBlockReason = '未检测到 Set 2..7 档位';

    const ar = state.autoRestore;
    const needsReview = ar.enabled && (!ar.pdpCdbSha256 || ar.pdpCdbSha256 !== snap.pdpCdbSha256);
    const chipHtml = ar.enabled
      ? `<span class="chip ${needsReview || ar.allowCdtKey7 ? 'warn' : 'good'} tnum">${
          needsReview ? '待确认' : ar.allowCdtKey7 ? '已开启(含CDT风险)' : '已开启'
        } · Set ${ar.targetSet}</span>`
      : '<span class="chip">已关闭</span>';
    const cdtRiskBanner =
      !hardBlockReason && cdtKey7Risk
        ? `<div class="banner danger">${
            ar.enabled && !ar.allowCdtKey7
              ? '检测到 CDT Key 7 开启：当前未授权高风险忽略 CDT，开机自动补写会被跳过。可手动确认强制开启，或先恢复原厂 CDT；开启 CDT 期间原厂基线采集与 SCMI 核对仍保持禁用。'
              : '高风险提示：检测到 CDT Key 7 开启（叠加降压危险）。默认禁止开机自动补写，需点击下方“高风险开启自动写”并二次确认；开启 CDT 期间原厂基线采集与 SCMI 核对仍保持禁用。'
          }</div>`
        : '';

    const optionsHtml = sets
      .map((s) => `<option value="${s.setId}" ${s.setId === defaultTarget ? 'selected' : ''}>Set ${s.setId}</option>`)
      .join('');

    const st = state.autoRestoreStatus;
    const lastLine = st && st.detail
      ? `<div class="subbox"><div class="label-xs">上次开机执行（${esc(st.time || '--')}）</div><div style="font-size:12px">${esc(st.detail)}</div></div>`
      : '';

    return `
      <div class="card">
        <div class="row-between">
          <div>
            <div class="title-sm">每次开机自动补写 Set（开机 + 延迟复检）</div>
            <div class="muted" style="font-size:12px">针对红米/小米等机型重启或断电后重置 SDAM2 导致的掉档（兼容 KSU/APatch/Magisk）</div>
          </div>
          ${chipHtml}
        </div>
        ${hardBlockReason ? `<div class="banner warn">${esc(hardBlockReason)}</div>` : cdtRiskBanner}
        ${needsReview ? '<div class="banner warn">pdp_cdb 指纹缺失或已变化。确认目标档位后，关闭再开启自动写入。</div>' : ''}
        <div class="row-between">
          <div class="row">
            <span class="muted">目标档位</span>
            <select id="autoRestoreSelect" ${!controlsEnabled || Boolean(hardBlockReason) || needsReview ? 'disabled' : ''}>
              ${optionsHtml}
            </select>
          </div>
          <button type="button" id="autoRestoreToggleBtn" class="${ar.enabled ? '' : cdtKey7Risk ? 'danger' : 'primary'}" ${
            !controlsEnabled || (!ar.enabled && Boolean(hardBlockReason)) ? 'disabled' : ''
          }>${ar.enabled ? '关闭开机自动写' : cdtKey7Risk ? '高风险开启自动写' : '开启开机自动写'}</button>
        </div>
        ${lastLine}
        <div class="muted" style="font-size:12px">开机完成后核对固件、CDT 和重启原因，SDAM2 掉档时才补写并回读。写入在下次重启生效，由你决定何时重启。</div>
      </div>
    `;
  }

  function renderSetsTab(snap, controlsEnabled) {
    const meas0 = snap.voltageDiffRows && snap.voltageDiffRows.length ? C.summarizeByCluster(snap.voltageDiffRows, 0) : null;
    const meas1 = snap.voltageDiffRows && snap.voltageDiffRows.length ? C.summarizeByCluster(snap.voltageDiffRows, 1) : null;
    const out = [renderHeroSetsCard(snap, controlsEnabled, meas0, meas1), renderAutoRestoreCard(snap, controlsEnabled)];
    const cdbOverride = snap.pdpCdb ? snap.pdpCdb.overrideSetId : null;
    if (cdbOverride != null && cdbOverride !== 0) {
      out.push(
        `<div class="card warn-box"><div class="title-sm">固件 pdp_cdb 已强制锁定 Set ${cdbOverride}</div><div style="font-size:13px">检测到 OEM_VOLTAGE_ADJUSTMENTS_SET_OVERRIDE = ${cdbOverride}（非 0），固件会优先使用该档位而非 SDAM 0x7151。</div></div>`
      );
    }
    if (snap.adjAvailable === false) {
      out.push(
        `<div class="card warn-box"><div class="title-sm">未检测到 qcom_voltage_adj 内核接口</div><div style="font-size:13px">${esc(snap.adjError || '当前内核 debugfs 未暴露 qcom_voltage_adj，仅可查看 pdp_cdb 与 SCMI 只读信息。')}</div></div>`
      );
    }
    if (snap.pdpCdbError && !snap.pdpCdb) {
      out.push(`<div class="card warn-box"><div class="title-sm">无法解析 pdp_cdb 固件档位</div><div style="font-size:13px">${esc(snap.pdpCdbError)}</div></div>`);
    }
    const sets = snap.pdpCdb ? snap.pdpCdb.sets : [];

    for (const p of sets) {
      const bootLabel =
        p.setId === snap.bootCpussIndex
          ? snap.bootSet.firmwareIndex != null
            ? '固件锁定'
            : snap.bootSet.inferredFromScmi
            ? 'SCMI 实测生效'
            : '本次开机推定'
          : null;
      const isSdam = p.setId === snap.sdamCpussIndex;
      const isPending = isSdam && snap.pendingReboot;
      const est = snap.setEstimates ? snap.setEstimates[p.setId] : null;
      const tagChip =
        p.tag === 'DEFAULT'
          ? '<span class="chip">原厂默认</span>'
          : p.tag === 'UNIFORM'
          ? '<span class="chip good">全频均匀</span>'
          : '<span class="chip secondary">分频曲线</span>';
      const cardCls = isPending ? 'card pending' : bootLabel || isSdam ? 'card highlight' : 'card';
      const canExpand =
        p.clus0.entries.length ||
        p.clus1.entries.length ||
        p.clus0.allCxMv ||
        p.clus1.allCxMv ||
        p.clus0.allMxMv ||
        p.clus1.allMxMv ||
        est;

      const totalEntries = p.clus0.entries.length + p.clus1.entries.length;
      const openAttr = state.expandedSets.has(p.setId) ? 'open' : '';

      out.push(`
        <div class="${cardCls}">
          <div class="row wrap">
            <span class="title-md tnum" style="font-size:18px">Set ${p.setId}</span>
            ${tagChip}
            ${p.isAggressive ? '<span class="chip danger">激进</span>' : ''}
            ${bootLabel ? `<span class="chip primary">${bootLabel}</span>` : ''}
            ${isSdam ? `<span class="chip warn">${isPending ? '待重启' : 'SDAM 读回'}</span>` : ''}
          </div>
          <div class="grid-2">
            ${renderClusterSummary('小核 PDP0 (CPU0–5)', p.clus0, bootLabel ? meas0 : null, est ? est.clus0 : null)}
            ${renderClusterSummary('大核 PDP1 (CPU6–7)', p.clus1, bootLabel ? meas1 : null, est ? est.clus1 : null)}
          </div>
          ${
            canExpand
              ? `<details class="set-details" data-set-id="${p.setId}" ${openAttr}>
                  <summary>查看 pdp_cdb ${totalEntries > 0 ? `分频规则 ${totalEntries} 条` : '规则明细'}</summary>
                  <div class="detail-list">
                    ${renderSetSwitchPreview(est, snap)}
                    ${renderClusterDetailBlock('小核 PDP0 明细', p.clus0, est ? est.clus0 : null)}
                    ${renderClusterDetailBlock('大核 PDP1 明细', p.clus1, est ? est.clus1 : null)}
                  </div>
                </details>`
              : ''
          }
          ${
            !isSdam
              ? `<div class="row" style="justify-content:flex-end">
                  <button type="button" class="primary apply-set-btn" data-set-id="${p.setId}" ${
                    controlsEnabled && snap.canSelectSet(p.setId) ? '' : 'disabled'
                  }>设为下次开机</button>
                </div>`
              : ''
          }
        </div>
      `);
    }
    return out.join('');
  }
