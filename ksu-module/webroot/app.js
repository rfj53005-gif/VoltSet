(function () {
  'use strict';

  const C = window.VoltSetCore;
  const APP_VERSION = 'v0.6.6 (KSU WebUI)';
  const RESOLVE_BUNDLE =
    'MOD=/data/adb/modules/voltset; [ -r "$MOD/backend/voltset.sh" ] || MOD=/data/adb/modules_update/voltset; BUNDLE="$MOD/backend"; SH="$BUNDLE/voltset.sh"';
  const POWER_RECORDS_FILE = '/data/adb/voltset/persistent/power-records.csv';
  const AUTO_RESTORE_CONF = '/data/adb/voltset/persistent/auto-restore.conf';
  const AUTO_RESTORE_STATUS = '/data/adb/voltset/persistent/auto-restore.status';
  const LOCAL_STORAGE_KEY = 'voltset_ksu_power_records_v1';
  const CHUNK_SIZE = 65536;
  const MAX_STATUS_BASE64_BYTES = 16 * 1024 * 1024;

  const state = {
    tab: 'sets',
    loading: false,
    busyAction: null,
    error: null,
    snapshot: null,
    cprRails: null,
    cprRailsError: null,
    clusterFilter: null,
    expandedSets: new Set(),
    autoRestore: C.parseAutoRestoreConfig(''),
    autoRestoreStatus: null,
    qptMonitoring: false,
    qptInstant: null,
    qptSession: null,
    qptError: null,
    savedPowerRecords: {},
    qptLastSample: null,
    qptIntervals: [],
  };

  let execSeq = 0;
  let toastTimer = null;
  let qptTask = null;
  const qptTracker = C.createQptSessionTracker(600);

  function esc(str) {
    return String(str === undefined || str === null ? '' : str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function showToast(msg) {
    const el = document.getElementById('toast');
    if (!el || !msg) return;
    el.textContent = msg;
    el.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.remove('show'), 3200);
  }

  function ksuExec(command, timeoutMs = 45000) {
    return new Promise((resolve, reject) => {
      if (!window.ksu || typeof window.ksu.exec !== 'function') {
        reject(new Error('请从 KernelSU 管理器打开此 WebUI 页面'));
        return;
      }
      const cb = `__voltsetKsuCb_${++execSeq}`;
      const timer = setTimeout(() => {
        delete window[cb];
        reject(new Error('KernelSU 命令执行超时'));
      }, timeoutMs);
      window[cb] = (errno, stdout, stderr) => {
        clearTimeout(timer);
        delete window[cb];
        resolve({ errno: Number(errno), stdout: String(stdout || ''), stderr: String(stderr || '') });
      };
      try {
        window.ksu.exec(command, '{}', cb);
      } catch (e) {
        clearTimeout(timer);
        delete window[cb];
        reject(e);
      }
    });
  }

  function extractBackendError(res, fallback) {
    const combined = `${res.stdout}\n${res.stderr}`.trim();
    const errs = combined
      .split(/\r?\n/)
      .filter((l) => l.startsWith('ERROR '))
      .map((l) => l.slice(6).trim())
      .filter(Boolean);
    if (errs.length) return errs.join('\n');
    return combined || `${fallback} (errno=${res.errno})`;
  }

  async function runBackendSmall(args, timeoutMs = 20000) {
    const quoted = args.map((a) => `'${String(a).replace(/'/g, `'\\''`)}'`).join(' ');
    const cmd = `${RESOLVE_BUNDLE}; [ -r "$SH" ] || { echo "ERROR 未找到后端脚本 $SH" >&2; exit 1; }; /system/bin/sh "$SH" "$BUNDLE" ${quoted}`;
    const res = await ksuExec(cmd, timeoutMs);
    if (res.errno !== 0) {
      throw new Error(extractBackendError(res, 'Root 后端执行失败'));
    }
    return res.stdout;
  }

  async function runBackendStatusChunked() {
    // The backend resets session/ on a new boot. Each request owns a separate directory outside it.
    const dirRes = await ksuExec(
      'umask 077; mkdir -p /data/adb/voltset && mktemp -d /data/adb/voltset/webui-status.XXXXXXXX',
      5000
    );
    const dir = dirRes.stdout.trim();
    if (dirRes.errno !== 0 || !/^\/data\/adb\/voltset\/webui-status\.[a-zA-Z0-9]{8}$/.test(dir)) {
      throw new Error('无法创建 WebUI 状态临时目录');
    }
    const tmpTxt = `${dir}/status.txt`;
    const tmpB64 = `${dir}/status.b64`;
    const prepCmd =
      `${RESOLVE_BUNDLE}; [ -r "$SH" ] || { echo "ERROR 未找到后端脚本 $SH" >&2; exit 1; }; ` +
      `umask 077; /system/bin/timeout -k 2s 50s /system/bin/sh "$SH" "$BUNDLE" status > '${tmpTxt}' && ` +
      `base64 -w 0 '${tmpTxt}' > '${tmpB64}' && rm -f '${tmpTxt}' && wc -c < '${tmpB64}'`;
    try {
      const prep = await ksuExec(prepCmd, 60000);
      if (prep.errno !== 0) {
        throw new Error(extractBackendError(prep, '读取状态失败'));
      }
      const totalBytes = Number(prep.stdout.trim());
      if (!Number.isSafeInteger(totalBytes) || totalBytes <= 0 || totalBytes > MAX_STATUS_BASE64_BYTES) {
        throw new Error('后端状态输出大小异常');
      }
      const chunks = [];
      const count = Math.ceil(totalBytes / CHUNK_SIZE);
      for (let i = 0; i < count; i++) {
        const readRes = await ksuExec(`dd if='${tmpB64}' bs=${CHUNK_SIZE} skip=${i} count=1 2>/dev/null`, 15000);
        const expectedBytes = Math.min(CHUNK_SIZE, totalBytes - i * CHUNK_SIZE);
        if (readRes.errno !== 0 || readRes.stdout.length !== expectedBytes) {
          throw new Error('分块读取状态失败');
        }
        chunks.push(readRes.stdout);
      }
      const bytes = C.base64ToBytes(chunks.join(''));
      return new TextDecoder('utf-8').decode(bytes);
    } finally {
      await ksuExec(`rm -f '${tmpTxt}' '${tmpB64}'; rmdir '${dir}'`, 5000).catch(() => {});
    }
  }

  async function loadSavedPowerRecords() {
    try {
      const res = await ksuExec(`cat '${POWER_RECORDS_FILE}' 2>/dev/null || true`, 5000);
      if (res.errno === 0 && res.stdout.trim()) {
        const parsed = C.deserializePowerRecords(res.stdout);
        state.savedPowerRecords = parsed;
        try {
          localStorage.setItem(LOCAL_STORAGE_KEY, C.serializePowerRecords(parsed));
        } catch (_) {}
        return;
      }
    } catch (_) {}
    try {
      const cached = localStorage.getItem(LOCAL_STORAGE_KEY);
      if (cached) state.savedPowerRecords = C.deserializePowerRecords(cached);
    } catch (_) {}
  }

  async function persistSavedPowerRecords(records) {
    state.savedPowerRecords = records;
    const csv = C.serializePowerRecords(records);
    try {
      localStorage.setItem(LOCAL_STORAGE_KEY, csv);
    } catch (_) {}
    try {
      const b64 = csv ? btoa(csv) : '';
      await runBackendSmall(['write_power_records', b64], 10000);
      return true;
    } catch (err) {
      const msg = err && err.message ? err.message : '同步档位功耗记录失败';
      if (typeof console !== 'undefined' && typeof console.error === 'function') {
        console.error('[VoltSet] persistSavedPowerRecords failed:', err);
      }
      showToast(`保存功耗记录失败：${msg}`);
      return false;
    }
  }

  async function saveBaselineForSnapshot(snap) {
    const out = await runBackendSmall(['save_baseline', snap.bootId], 25000);
    const parsed = C.parseBackendOutput(out);
    const csv = parsed.blocks.BASELINE;
    if (!csv) throw new Error('未能取回已保存的原厂基线内容');
    const coeff = snap.qualityReport ? snap.qualityReport.coefficients : {};
    const points = C.parseScmiCsv(csv, snap.isSm8850, coeff);
    if (!points.some((p) => p.domain === 0) || !points.some((p) => p.domain === 1)) {
      throw new Error('原厂基线缺少完整的 CPU 集群数据');
    }
    const estimates = C.estimateAllSets(snap.pdpCdb ? snap.pdpCdb.sets : [], points, snap.pdpHardwareLimits);
    const firstSdamHint =
      snap.bootSet.firstSdamIndex === 0
        ? 1
        : snap.bootSet.firstSdamIndex >= 1 && snap.bootSet.firstSdamIndex <= 7
        ? snap.bootSet.firstSdamIndex
        : null;
    const scmiHints = Array.from(
      new Set([snap.bootSet.previousTargetIndex, firstSdamHint].filter((x) => x !== null && x !== undefined))
    );
    const scmiInference = C.inferRunningSetDetailed(
      snap.pdpCdb ? snap.pdpCdb.sets : [],
      snap.scmiPoints,
      points,
      estimates,
      snap.cdtStatus,
      scmiHints
    );
    const updatedBootSet = C.computeBootSetStatus({
      firstSdamIndex: snap.bootSet.firstSdamIndex,
      previousTargetIndex: snap.bootSet.previousTargetIndex,
      stagedThisBootIndex: snap.bootSet.stagedThisBootIndex,
      firmwareIndex: snap.bootSet.firmwareIndex,
      scmiInferredIndex: scmiInference.setId,
      scmiInferenceSummary: scmiInference.summary,
      scmiAmbiguousAcrossDriftModels: Boolean(scmiInference.ambiguousAcrossDriftModels),
      scmiUsedHint: Boolean(scmiInference.usedHint),
    });
    const activeSet =
      updatedBootSet.runningIndex !== null && snap.pdpCdb
        ? snap.pdpCdb.sets.find((s) => s.setId === updatedBootSet.runningIndex) || null
        : null;
    const updated = {
      ...snap,
      bootSet: updatedBootSet,
      baselineSource: 'VOLTSET',
      baselinePoints: points,
      voltageDiffRows: C.diffScmi(snap.scmiPoints, points, activeSet),
      setEstimates: estimates,
    };
    updated.compatibility = C.evaluateCompatibility(updated);
    return C.enrichSnapshotHelpers(updated);
  }

  async function loadAutoRestoreState() {
    try {
      const confRes = await ksuExec(`cat '${AUTO_RESTORE_CONF}' 2>/dev/null || true`, 5000);
      if (confRes.errno === 0) state.autoRestore = C.parseAutoRestoreConfig(confRes.stdout);
    } catch (_) {}
    try {
      const stRes = await ksuExec(`cat '${AUTO_RESTORE_STATUS}' 2>/dev/null || true`, 5000);
      if (stRes.errno === 0) state.autoRestoreStatus = C.parseAutoRestoreStatus(stRes.stdout);
    } catch (_) {}
  }

  async function saveAutoRestoreConfig(enabled, targetSet, allowCdtKey7 = false) {
    const cleanTarget = Number.isInteger(targetSet) && targetSet >= 2 && targetSet <= 7 ? targetSet : null;
    const snap = state.snapshot;
    const pdpCdbSha256 = enabled && snap ? snap.pdpCdbSha256 : null;
    if (enabled && (!cleanTarget || !pdpCdbSha256)) {
      throw new Error('缺少可核对的 pdp_cdb 设备状态，请刷新后重试');
    }
    const effectiveAllowCdt = Boolean(enabled && allowCdtKey7);
    const args = enabled
      ? ['set_auto_restore', '1', cleanTarget, snap.bootId, pdpCdbSha256, ...(effectiveAllowCdt ? ['allow_cdt'] : [])]
      : ['set_auto_restore', '0', cleanTarget ?? ''];
    await runBackendSmall(args);
    const cfg = { enabled, targetSet: cleanTarget, pdpCdbSha256, allowCdtKey7: effectiveAllowCdt };
    state.autoRestore = cfg;
    showToast(
      cfg.enabled && cfg.allowCdtKey7
        ? `已高风险开启开机自动写入（含 CDT Key 7）：每次开机写入 Set ${cfg.targetSet}`
        : cfg.enabled
        ? `已开启开机自动写入：每次开机写入 Set ${cfg.targetSet}`
        : '已关闭开机自动写入'
    );
  }

  async function refresh() {
    if (state.loading || state.busyAction) return;
    state.loading = true;
    state.error = null;
    render();
    try {
      await loadSavedPowerRecords();
      await loadAutoRestoreState();
      const raw = await runBackendStatusChunked();
      let snap = await C.buildDeviceSnapshot(raw);
      if (snap.canSaveStockBaseline && snap.baselineSource !== 'VOLTSET') {
        try {
          snap = await saveBaselineForSnapshot(snap);
        } catch (_) {}
      }
      state.snapshot = snap;
      state.error = null;
      try {
        const railsRaw = await runBackendSmall(['cpr_rails'], 20000);
        state.cprRails = C.parseCprRails(railsRaw, snap.cdtStatus?.key7Enabled ?? null);
        state.cprRailsError = null;
      } catch (railsErr) {
        state.cprRails = null;
        state.cprRailsError = railsErr.message || '系统电源轨读取失败';
      }
    } catch (e) {
      state.error = e.message || '读取设备状态失败';
    } finally {
      state.loading = false;
      render();
    }
  }

  // ---- QPT Power Monitoring ----
  async function startQptMonitor() {
    if (qptTask) return;
    const task = { stopped: false, stop: null };
    qptTask = task;
    state.qptMonitoring = true;
    resetQptSession();
    try {
      if (typeof window.ksu?.spawn === 'function') {
        await streamQpt(task);
      } else {
        await pollQptForOlderHost(task);
      }
    } catch (error) {
      if (!task.stopped) state.qptError = error.message || '读取硬件功耗失败';
    } finally {
      qptTask = null;
      clearLiveQpt();
      updateQptDisplay();
    }
  }

  async function streamQpt(task) {
    const prep = await ksuExec(
      'umask 077; mkdir -p /data/adb/voltset && ' +
      'mktemp /data/adb/voltset/qpt-web.XXXXXXXX',
      5000
    );
    const lease = prep.stdout.trim();
    if (prep.errno !== 0 || !/^\/data\/adb\/voltset\/qpt-web\.[a-zA-Z0-9]{8}$/.test(lease)) {
      throw new Error('无法创建 QPT 监测会话');
    }
    let release;
    const releaseLease = () => release ??= ksuExec(`rm -f '${lease}'`, 4000).catch(() => {});
    try {
      if (task.stopped) return;
      await new Promise((resolve, reject) => {
        const cb = `__voltsetQptCb_${++execSeq}`;
        let heartbeat;
        let watchdog;
        let errorDetail;
        let finished = false;
        let refreshingLease = false;
        const finish = (error) => {
          if (finished) return;
          finished = true;
          clearInterval(heartbeat);
          clearTimeout(watchdog);
          delete window[cb];
          if (error && !task.stopped) reject(error);
          else resolve();
        };
        const expectFrame = (timeoutMs) => {
          clearTimeout(watchdog);
          watchdog = setTimeout(() => finish(new Error('QPT 采样超时')), timeoutMs);
        };
        const exit = (code) => finish(new Error(errorDetail || `QPT 采样已中断（${code}）`));
        const fail = (error) => finish(new Error(errorDetail || error?.message || '无法启动 QPT 采样'));
        window[cb] = {
          stdout: {
            emit(event, data) {
              if (event !== 'data' || task.stopped || finished) return;
              for (const line of String(data).split(/\r?\n/)) {
                const sample = C.parseQptStreamFrame(line);
                if (sample) {
                  expectFrame(7000);
                  acceptQptSample(sample);
                }
              }
            },
          },
          stderr: {
            emit(event, data) {
              if (event === 'data') errorDetail = String(data).trim().replace(/^ERROR /, '');
            },
          },
          emit(event, value) {
            if (event === 'exit') exit(value);
            else if (event === 'error') fail(value);
          },
          exit,
          error: fail,
        };
        heartbeat = setInterval(async () => {
          if (refreshingLease || finished || task.stopped) return;
          refreshingLease = true;
          try {
            const res = await ksuExec(`touch -c '${lease}'`, 4000);
            if (res.errno !== 0) throw new Error('QPT 采样会话续期失败');
          } catch (error) {
            finish(error);
          } finally {
            refreshingLease = false;
          }
        }, 5000);
        task.stop = () => {
          clearInterval(heartbeat);
          releaseLease();
          expectFrame(4000);
        };
        expectFrame(10000);
        const command = `${RESOLVE_BUNDLE}; /system/bin/sh "$SH" "$BUNDLE" power_stream '${lease}'`;
        try {
          window.ksu.spawn(command, '[]', '{}', cb);
        } catch (error) {
          finish(error);
        }
      });
    } finally {
      task.stop = null;
      await releaseLease();
    }
  }

  async function pollQptForOlderHost(task) {
    const response = await runBackendSmall(['power_enable'], 8000);
    const ownsEnable = C.parseBackendOutput(response).values.QPT_CHANGED === '1';
    try {
      while (!task.stopped) {
        const out = await runBackendSmall(['power_sample'], 6000);
        if (task.stopped) break;
        acceptQptSample(C.parseQptSample(out, Math.round(performance.now() * 1000000)));
        await new Promise((resolve) => {
          const timer = setTimeout(resolve, 1000);
          task.stop = () => {
            clearTimeout(timer);
            resolve();
          };
        });
        task.stop = null;
      }
    } finally {
      if (ownsEnable) await runBackendSmall(['power_disable'], 5000);
    }
  }

  function acceptQptSample(sample) {
    const previous = state.qptLastSample;
    state.qptLastSample = sample;
    const delta = previous ? C.computeQptDelta(previous, sample) : null;
    state.qptInstant = delta;
    if (!delta) {
      state.qptError = null;
      updateQptDisplay();
      return;
    }
    if (state.qptIntervals.length >= 60) state.qptIntervals.shift();
    state.qptIntervals.push(delta);
    state.qptSession = qptTracker.add(delta);
    state.qptError = qptTracker.isFrozen() ? 'QPT 硬件计数器未增长（当前固件可能未启用实时功耗遥测）' : null;
    updateQptDisplay();
  }

  function clearLiveQpt() {
    state.qptMonitoring = false;
    state.qptInstant = null;
    state.qptLastSample = null;
  }

  function stopQptMonitor() {
    if (!qptTask || qptTask.stopped) return;
    qptTask.stopped = true;
    clearLiveQpt();
    qptTask.stop?.();
    updateQptDisplay();
  }

  function toggleQptMonitor() {
    if (state.qptMonitoring) stopQptMonitor();
    else startQptMonitor();
  }

  function resetQptSession() {
    state.qptLastSample = null;
    state.qptIntervals = [];
    qptTracker.clear();
    state.qptInstant = null;
    state.qptSession = null;
    state.qptError = null;
    updateQptDisplay();
  }

  function powerRecordSetIndex() {
    if (state.loading || state.busyAction || state.error || state.snapshot?.cdtStatus?.key7Enabled) return null;
    return state.snapshot?.bootSet?.powerRecordSetIndex ?? null;
  }

  function powerRecordHint() {
    if (state.loading || state.busyAction || state.error || !state.snapshot) return '设备状态未确认，请刷新后再记录';
    if (state.snapshot.cdtStatus?.key7Enabled) return 'CDT Key 7 已开启，SCMI 无法核对档位，仅显示功耗';
    return powerRecordSetIndex() ? '至少需要 3 个中核和大核功耗都有效的采样区间' : 'SCMI 未唯一确认当前档位，仅显示功耗，不写入历史';
  }

  function currentPowerRecord(recordedAtMs) {
    const id = powerRecordSetIndex();
    const stats = state.qptSession;
    return id && stats && stats.sampleCount >= 3 ? C.buildSavedPowerRecord(id, stats, recordedAtMs) : null;
  }

  async function saveCurrentPowerRecord() {
    const rec = currentPowerRecord(Date.now());
    if (!rec) {
      showToast(powerRecordHint());
      return;
    }
    const setId = rec.setId;
    const next = { ...state.savedPowerRecords, [setId]: rec };
    const synced = await persistSavedPowerRecords(next);
    if (synced) showToast(`已记录 Set ${setId} CPU 均功耗：${rec.avgCpuTotalMw} mW`);
    render();
  }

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

  function renderCompatTab(snap) {
    const rep = snap.compatibility;
    const heroCls = rep.level === 'COMPATIBLE' ? 'banner good' : rep.level === 'PARTIAL' ? 'banner warn' : 'banner danger';
    const probe = snap.systemProbe;
    const soc = probe ? C.parseSocInfo(probe.socInfo) : null;
    const qf = probe ? probe.qfpromAging : null;
    const fmtDelta = (v) => (v > 0 ? `+${v}` : String(v));

    const siliconCard =
      soc || qf
        ? `
          <div class="card">
            <div class="title-sm">芯片体质与 CPRH 老化校准</div>
            ${
              soc
                ? `<div class="grid-2">
                    ${soc.chipId ? `<div class="subbox"><div class="label-xs">Chip ID</div><div class="val-md tnum">${esc(soc.chipId)}</div></div>` : ''}
                    ${soc.foundryId ? `<div class="subbox"><div class="label-xs">Foundry</div><div class="val-md tnum">${esc(soc.foundryId)}</div></div>` : ''}
                    ${soc.pcode ? `<div class="subbox"><div class="label-xs">PCode</div><div class="val-md tnum">${esc(soc.pcode)}</div></div>` : ''}
                    ${soc.pmicRev ? `<div class="subbox"><div class="label-xs">PMIC Rev</div><div class="val-md tnum">${esc(soc.pmicRev)}</div></div>` : ''}
                    ${soc.featureCode ? `<div class="subbox"><div class="label-xs">Feature</div><div class="val-md tnum">${esc(soc.featureCode)}</div></div>` : ''}
                    ${soc.oemVariant ? `<div class="subbox"><div class="label-xs">OEM</div><div class="val-md tnum">${esc(soc.oemVariant)}</div></div>` : ''}
                  </div>`
                : ''
            }
            ${
              qf
                ? `<div class="grid-2">
                    <div class="subbox"><div class="label-xs">小核 PDP0 老化熔丝</div><div class="val-md tnum">${esc(fmtDelta(qf.clus0FusedDelta))}</div></div>
                    <div class="subbox"><div class="label-xs">大核 PDP1 老化熔丝</div><div class="val-md tnum">${esc(fmtDelta(qf.clus1FusedDelta))}</div></div>
                  </div>
                  <div class="label-xs mono">原始熔丝 0xA10/0xA20/0xA24：${esc(qf.formattedHex)}</div>
                  <div class="muted" style="font-size:12px">说明：每次冷启时 PDP0 CPRH 会重测片上老化环形振荡器、减去上述出厂熔丝参考值并截断在 0..+15 mV 后四舍五入至 4 mV 步进；因此即使固定 Set 1，不同冷启间也属正常范围内的 ±4 mV 波动。</div>`
                : ''
            }
          </div>
        `
        : '';

    const probeCard =
      probe && probe.hasAnyData
        ? `
          <div class="card">
            <details ${rep.level === 'UNSUPPORTED' ? 'open' : ''}>
              <summary>全机只读自动探测（${probe.pdpCdtPartitions.length} 个分区 · ${probe.cpufreqPolicies.length} 个 CPU 簇）</summary>
              <div class="detail-list">
                <div class="probe-item"><span class="label-xs">qcom_voltage_adj 目录</span><span class="mono">${esc(probe.adjDirPath || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">平台设备 / 驱动</span><span class="mono">${esc(
                  probe.vadjPlatformDevice
                    ? `${probe.vadjPlatformDevice} (driver=${probe.vadjDriver || 'unknown'}, spmi=${probe.vadjSpmiParent || 'unknown'})`
                    : '未发现'
                )}</span></div>
                <div class="probe-item"><span class="label-xs">设备树路径</span><span class="mono">${esc(probe.vadjDtPath || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">内核模块</span><span class="mono">${
                  probe.vadjModuleLoaded ? '已加载' : '未加载'
                } | ${esc(probe.vadjModuleFiles.join(', ') || '磁盘未发现 *voltage_adj*.ko')}</span></div>
                <div class="probe-item"><span class="label-xs">PMIC regmap / SDAM2 nvmem</span><span class="mono">${esc(probe.regmapNode || '未命中')} | ${esc(probe.sdam2NvmemPath || '未发现')}${probe.sdam2Pmic ? ` (${esc(probe.sdam2Pmic)})` : ''}</span></div>
                <div class="probe-item"><span class="label-xs">debugfs 挂载与节点</span><span class="mono">${esc(
                  probe.debugfsMounts.join(', ') || '未挂载'
                )}${probe.debugfsVoltNodes.length ? `\n${esc(probe.debugfsVoltNodes.join('\n'))}` : ''}</span></div>
                <div class="probe-item"><span class="label-xs">GPT 发现分区 (pdp/cdt)</span><span class="mono">${esc(probe.pdpCdtPartitions.join(', ') || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">by-name 目录</span><span class="mono">${esc(probe.byNameDirs.join(', ') || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">SCMI 接口</span><span class="mono">${probe.scmiDeviceCount} 个设备${
                  probe.scmiDrivers.length ? ` | ${esc(probe.scmiDrivers.join(', '))}` : ''
                }</span></div>
                <div class="probe-item"><span class="label-xs">CPU 调频簇</span><span class="mono">${esc(probe.cpufreqPolicies.join(', ') || '未读取')}</span></div>
                <div class="probe-item"><span class="label-xs">energy_model 零模块域</span><span class="mono">${esc(probe.energyModelDomains.join(', ') || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">硅片信息 (qcom_socinfo)</span><span class="mono">${esc(probe.socInfo || '未读取')}</span></div>
                <div class="probe-item"><span class="label-xs">QFPROM 老化熔丝</span><span class="mono">${
                  qf ? `clus0=${fmtDelta(qf.clus0FusedDelta)}, clus1=${fmtDelta(qf.clus1FusedDelta)} (${qf.formattedHex})` : '未读取'
                }</span></div>
                <div class="probe-item"><span class="label-xs">QPT 硬件功耗轨</span><span class="mono">${esc(probe.qptRails.join(', ') || '未发现')}</span></div>
                <div class="probe-item"><span class="label-xs">启动原因 (boot_reason)</span><span class="mono">${esc(probe.bootReason || '未读取')}</span></div>
                <div class="probe-item"><span class="label-xs">内核崩溃日志 (pstore)</span><span class="mono">${esc(probe.pstoreCrash || '无异常记录')}</span></div>
              </div>
            </details>
          </div>
        `
        : '';

    return `
      <div class="card">
        <div class="${heroCls}">
          <div class="title-md">${esc(rep.headline)}</div>
          <div style="font-size:13px;margin-top:3px">${esc(rep.subheadline)}</div>
        </div>
        <div class="grid-2" style="grid-template-columns:1fr 1fr 0.7fr">
          <div class="subbox"><div class="label-xs">SoC</div><div class="title-sm tnum">${esc(snap.socModel)}</div></div>
          <div class="subbox"><div class="label-xs">机型</div><div class="title-sm tnum">${esc(snap.deviceModel)}</div></div>
          <div class="subbox"><div class="label-xs">内核页</div><div class="title-sm tnum">${snap.pageSizeBytes ? `${Math.trunc(snap.pageSizeBytes / 1024)}K` : '--'}</div></div>
        </div>
        <div class="label-xs mono">内核：${esc(snap.kernelRelease)}</div>
        <div class="grid-2">
          <button type="button" id="compatRefreshBtn" ${state.loading || state.busyAction ? 'disabled' : ''}>重新检测</button>
          <button type="button" class="primary" id="copyCompatBtn">复制检测报告</button>
        </div>
      </div>
      <div class="card">
        <div class="title-sm">分项兼容性检测（${rep.passedCount}/${rep.totalCount} 项通过）</div>
        <div>
          ${rep.items
            .map((it) => {
              const b =
                it.status === 'PASS'
                  ? '<span class="chip good">通过</span>'
                  : it.status === 'WARN'
                  ? '<span class="chip warn">注意</span>'
                  : '<span class="chip danger">不兼容</span>';
              return `
                <div class="check-item">
                  <div class="row-between"><span class="title-sm">${esc(it.title)}</span>${b}</div>
                  <div style="font-size:13px;font-weight:600" class="tnum">${esc(it.summary)}</div>
                  <div class="muted" style="font-size:12px">${esc(it.detail)}</div>
                </div>
              `;
            })
            .join('')}
        </div>
      </div>
      ${siliconCard}
      ${probeCard}
    `;
  }

  function render() {
    const busy = state.loading || Boolean(state.busyAction);
    const bar = document.getElementById('progressBar');
    if (bar) bar.classList.toggle('active', busy);
    const refreshBtn = document.getElementById('refreshBtn');
    if (refreshBtn) refreshBtn.disabled = busy;
    const sub = document.getElementById('topbarSub');
    if (sub) {
      sub.textContent =
        state.busyAction ||
        (state.loading
          ? '正在检测设备状态…'
          : state.snapshot
          ? `${state.snapshot.socModel} · ${state.snapshot.deviceModel}`
          : 'SM8850 OEM 调压');
    }

    document.querySelectorAll('.nav-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.tab === state.tab);
    });

    const main = document.getElementById('mainContent');
    if (!main) return;
    const snap = state.snapshot;
    if (!snap) {
      if (state.loading) {
        main.innerHTML = '<div class="empty-center">正在通过 KernelSU 读取档位和电压表…</div>';
      } else {
        main.innerHTML = `<div class="card danger-box"><div class="title-md">读取失败</div><div style="font-size:13px">${esc(
          state.error || '未知错误'
        )}</div><div><button type="button" class="primary" id="retryBtn">重试</button></div></div>`;
        const retryBtn = document.getElementById('retryBtn');
        if (retryBtn) retryBtn.onclick = refresh;
      }
      return;
    }

    const controlsEnabled = !busy && !state.error;
    const errorBanner = state.error
      ? `<div class="banner danger row-between"><span>显示上次读数 · ${esc(state.error)}</span><button type="button" id="bannerRetryBtn">重试</button></div>`
      : '';

    let bodyHtml = '';
    if (state.tab === 'sets') bodyHtml = renderSetsTab(snap, controlsEnabled);
    else if (state.tab === 'power') bodyHtml = renderPowerTab();
    else if (state.tab === 'voltage') bodyHtml = renderVoltageTab(snap, controlsEnabled);
    else bodyHtml = renderCompatTab(snap);

    main.innerHTML = errorBanner + bodyHtml;
    bindInteractions();
    updateQptDisplay();
  }

  function bindInteractions() {
    const snap = state.snapshot;
    const br = document.getElementById('bannerRetryBtn');
    if (br) br.onclick = refresh;
    const rebootBtn = document.getElementById('rebootBtn');
    if (rebootBtn) rebootBtn.onclick = openRebootModal;
    const revertBtn = document.getElementById('revertBootSetBtn');
    if (revertBtn && snap && snap.bootCpussIndex !== null) {
      revertBtn.onclick = () => openApplyModal(snap.bootCpussIndex);
    }
    const rearmBtn = document.getElementById('rearmBootSetBtn');
    if (rearmBtn && snap && snap.bootCpussIndex !== null) {
      rearmBtn.onclick = () => openApplyModal(snap.bootCpussIndex);
    }
    const resetBtn = document.getElementById('resetSet1Btn');
    if (resetBtn) resetBtn.onclick = () => openApplyModal(1);

    document.querySelectorAll('.apply-set-btn').forEach((btn) => {
      btn.onclick = () => openApplyModal(Number.parseInt(btn.dataset.setId, 10));
    });
    const arSel = document.getElementById('autoRestoreSelect');
    if (arSel) {
      arSel.onchange = async () => {
        if (state.loading || state.busyAction || state.error) {
          render();
          return;
        }
        const chosen = Number.parseInt(arSel.value, 10);
        if (!(chosen >= 2 && chosen <= 7)) return;
        if (!state.autoRestore.enabled) {
          state.autoRestore = { enabled: false, targetSet: chosen, pdpCdbSha256: null, allowCdtKey7: false };
          return;
        }
        if (chosen === state.autoRestore.targetSet) return;
        state.busyAction = `正在更新开机目标为 Set ${chosen}…`;
        render();
        try {
          const cdtRisk = Boolean((state.snapshot && state.snapshot.cdtStatus && state.snapshot.cdtStatus.key7Enabled) || state.autoRestore.allowCdtKey7);
          await saveAutoRestoreConfig(true, chosen, cdtRisk);
        } catch (e) {
          showToast(e.message || '保存配置失败');
        } finally {
          state.busyAction = null;
          render();
        }
      };
    }
    const arBtn = document.getElementById('autoRestoreToggleBtn');
    if (arBtn) {
      arBtn.onclick = async () => {
        if (state.loading || state.busyAction || state.error) return;
        const nextEnabled = !state.autoRestore.enabled;
        const selVal = arSel ? Number.parseInt(arSel.value, 10) : state.autoRestore.targetSet;
        const target = selVal >= 2 && selVal <= 7 ? selVal : state.autoRestore.targetSet || 2;
        const snapNow = state.snapshot;
        if (nextEnabled && snapNow && snapNow.cdtStatus && snapNow.cdtStatus.key7Enabled) {
          const modal = document.getElementById('modalContent');
          modal.innerHTML = `
            <div class="title-md">高风险确认：CDT Key 7 已开启</div>
            <div>当前设备已启用 CDT Key 7（SLT+ACD），它会与 OEM Set ${target} 降压相互叠加（同一频点双重降压），极易导致死机或无法开机。</div>
            <div class="banner warn">即使强行开启开机自动补写，原厂基线采集与 SCMI 档位反推仍会保持禁用，以免降压数据被 CDT 污染。若发生无法开机，需通过 Recovery 删除 /data/adb/voltset/persistent/auto-restore.conf 或强行重启排查。</div>
            <div class="row-between" style="justify-content:flex-end">
              <button id="modalCancel" type="button">取消</button>
              <button id="modalConfirm" class="danger" type="button">已知晓风险，强制开启</button>
            </div>
          `;
          openModal();
          document.getElementById('modalCancel').onclick = closeModal;
          document.getElementById('modalConfirm').onclick = async () => {
            closeModal();
            state.busyAction = '正在高风险开启开机自动写入…';
            render();
            try {
              await saveAutoRestoreConfig(true, target, true);
            } catch (e) {
              showToast(e.message || '更新开机自动写失败');
            } finally {
              state.busyAction = null;
              render();
            }
          };
          return;
        }
        state.busyAction = nextEnabled ? '正在开启开机自动写入…' : '正在关闭开机自动写入…';
        render();
        try {
          await saveAutoRestoreConfig(nextEnabled, target);
        } catch (e) {
          showToast(e.message || '更新开机自动写失败');
        } finally {
          state.busyAction = null;
          render();
        }
      };
    }
    document.querySelectorAll('.set-details').forEach((det) => {
      det.ontoggle = () => {
        const id = Number.parseInt(det.dataset.setId, 10);
        if (det.open) state.expandedSets.add(id);
        else state.expandedSets.delete(id);
      };
    });

    const qptToggle = document.getElementById('qptToggleBtn');
    if (qptToggle) qptToggle.onclick = toggleQptMonitor;
    const qptReset = document.getElementById('qptResetBtn');
    if (qptReset) qptReset.onclick = resetQptSession;
    const qptSave = document.getElementById('qptSaveBtn');
    if (qptSave) qptSave.onclick = saveCurrentPowerRecord;
    const qptClear = document.getElementById('qptClearRecordsBtn');
    if (qptClear)
      qptClear.onclick = async () => {
        const synced = await persistSavedPowerRecords({});
        if (synced) showToast('已清空档位功耗对比记录');
        render();
      };
    document.querySelectorAll('.qpt-del-btn').forEach((btn) => {
      btn.onclick = async () => {
        const id = Number.parseInt(btn.dataset.setId, 10);
        const next = { ...state.savedPowerRecords };
        delete next[id];
        await persistSavedPowerRecords(next);
        render();
      };
    });

    const capBtn = document.getElementById('captureBaselineBtn');
    if (capBtn) capBtn.onclick = captureStockBaselineManual;
    document.querySelectorAll('.filter-chip').forEach((chip) => {
      chip.onclick = () => {
        const v = chip.dataset.filter;
        state.clusterFilter = v === 'all' ? null : Number.parseInt(v, 10);
        render();
      };
    });

    const copyQ = document.getElementById('copyQualityBtn');
    if (copyQ && snap && snap.qualityReport) {
      copyQ.onclick = () => {
        const qr = snap.qualityReport;
        const lines = [
          `VoltSet 体质电压表 · ${snap.deviceModel}`,
          `SCMI 计划电压 · 综合参考分 ${qr.score}`,
          `读表来源：${snap.scmiSource === 'ENERGY_MODEL' ? 'debugfs/energy_model 零模块' : 'qcom-scmi-ro.ko'}`,
        ];
        if (snap.bootCpussIndex !== null) {
          const bootSrc =
            snap.bootSet.firmwareIndex != null ? '固件锁定' : snap.bootSet.inferredFromScmi ? 'SCMI 实测确认' : '推定';
          lines.push(`开机档位 Set ${snap.bootCpussIndex}（${bootSrc}）`);
        }
        for (const cl of qr.clusters) {
          lines.push('', `PDP${cl.domain} · ${cl.score} 分 · C=${cl.coefficient}`);
          for (const pt of qr.points.filter((p) => p.domain === cl.domain)) {
            lines.push(`${C.formatFreqMhz(pt.freqKhz)}  ${pt.voltageMv} mV  ${pt.powerUw} µW`);
          }
        }
        copyText(lines.join('\n'), '已复制体质电压表');
      };
    }

    const compatRef = document.getElementById('compatRefreshBtn');
    if (compatRef) compatRef.onclick = refresh;
    const copyCompat = document.getElementById('copyCompatBtn');
    if (copyCompat && snap) {
      copyCompat.onclick = () => {
        copyText(C.formatTextReport(snap, APP_VERSION), '已复制设备兼容性报告到剪贴板');
      };
    }
  }

  async function copyText(text, successMsg) {
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(text);
        showToast(successMsg);
        return;
      }
    } catch (_) {}
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try {
      document.execCommand('copy');
      showToast(successMsg);
    } catch (_) {
      showToast('复制失败，请手动长按选择');
    }
    document.body.removeChild(ta);
  }

  document.getElementById('refreshBtn').onclick = refresh;
  document.querySelectorAll('.nav-btn').forEach((btn) => {
    btn.onclick = () => {
      const nextTab = btn.dataset.tab;
      if (nextTab !== 'power') stopQptMonitor();
      state.tab = nextTab;
      render();
    };
  });
  document.getElementById('modalBackdrop').onclick = (e) => {
    if (e.target && e.target.id === 'modalBackdrop') closeModal();
  };
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) stopQptMonitor();
  });
  window.addEventListener('pagehide', stopQptMonitor);

  refresh();
})();
