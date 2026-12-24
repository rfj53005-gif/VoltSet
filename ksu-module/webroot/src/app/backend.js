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
    return C.applyBaselineToSnapshot(snap, csv);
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

  function loadUpdatePrefs() {
    try {
      const raw = localStorage.getItem(UPDATE_PREFS_KEY);
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object') {
        if (typeof parsed.autoCheck === 'boolean') state.update.autoCheck = parsed.autoCheck;
        if (typeof parsed.lastCheckedMs === 'number' && Number.isFinite(parsed.lastCheckedMs)) {
          state.update.lastCheckedMs = parsed.lastCheckedMs;
        }
        if (typeof parsed.dismissedTag === 'string' && parsed.dismissedTag) {
          state.update.dismissedTag = parsed.dismissedTag;
        }
      }
    } catch (_) {}
  }

  function saveUpdatePrefs() {
    try {
      localStorage.setItem(
        UPDATE_PREFS_KEY,
        JSON.stringify({
          autoCheck: state.update.autoCheck,
          lastCheckedMs: state.update.lastCheckedMs,
          dismissedTag: state.update.dismissedTag,
        })
      );
    } catch (_) {}
  }

  async function checkForUpdates(manual = false) {
    if (state.update.checking) return;
    if (typeof fetch !== 'function') {
      if (manual) {
        state.update.error = '当前 WebView 环境不支持 fetch 请求';
        showToast(state.update.error);
        render();
      }
      return;
    }
    state.update.checking = true;
    if (manual) state.update.error = null;
    render();
    try {
      const res = await fetch(LATEST_RELEASE_API_URL, {
        method: 'GET',
        headers: { Accept: 'application/vnd.github+json' },
        cache: 'no-store',
      });
      if (res.status === 403 || res.status === 429) {
        throw new Error(`GitHub API 请求频率受限（HTTP ${res.status}），请稍后再试`);
      }
      if (!res.ok) {
        throw new Error(`检查更新失败（HTTP ${res.status}）`);
      }
      const text = await res.text();
      const info = C.parseGitHubRelease(text, APP_VERSION);
      state.update.info = info;
      state.update.error = null;
      state.update.lastCheckedMs = Date.now();
      saveUpdatePrefs();
      if (manual) {
        if (info.hasUpdate) openUpdateModal();
        else showToast(`当前已是最新版本 ${info.tagName}`);
      }
    } catch (err) {
      const msg = err && err.message ? err.message : '检查更新失败';
      state.update.error = msg;
      if (manual) showToast(`检查更新失败：${msg}`);
    } finally {
      state.update.checking = false;
      render();
    }
  }

  function maybeAutoCheckUpdates() {
    if (!state.update.autoCheck || typeof fetch !== 'function') return;
    const now = Date.now();
    const last = state.update.lastCheckedMs;
    if (last === null || now - last >= UPDATE_COOLDOWN_MS || now < last) {
      void checkForUpdates(false);
    }
  }
