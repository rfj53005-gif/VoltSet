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
    const updInfo = state.update.info;
    const updateBanner =
      updInfo && updInfo.hasUpdate && updInfo.tagName !== state.update.dismissedTag
        ? `<div class="banner good row-between"><span>发现新版本 ${esc(updInfo.tagName)}</span><div style="display:flex;gap:6px"><button type="button" id="dismissUpdateBtn">忽略</button><button type="button" class="primary" id="viewUpdateBannerBtn">查看</button></div></div>`
        : '';
    const errorBanner = state.error
      ? `<div class="banner danger row-between"><span>显示上次读数 · ${esc(state.error)}</span><button type="button" id="bannerRetryBtn">重试</button></div>`
      : '';

    let bodyHtml = '';
    if (state.tab === 'sets') bodyHtml = renderSetsTab(snap, controlsEnabled);
    else if (state.tab === 'power') bodyHtml = renderPowerTab();
    else if (state.tab === 'voltage') bodyHtml = renderVoltageTab(snap, controlsEnabled);
    else bodyHtml = renderCompatTab(snap);

    main.innerHTML = updateBanner + errorBanner + bodyHtml;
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

    const checkUpdBtn = document.getElementById('checkUpdateBtn');
    if (checkUpdBtn) checkUpdBtn.onclick = () => checkForUpdates(true);
    const autoUpdBtn = document.getElementById('autoUpdateToggleBtn');
    if (autoUpdBtn) {
      autoUpdBtn.onclick = () => {
        state.update.autoCheck = !state.update.autoCheck;
        saveUpdatePrefs();
        showToast(state.update.autoCheck ? '已开启自动检查更新（24 小时冷却）' : '已关闭自动检查更新');
        render();
      };
    }
    const viewUpdBtn = document.getElementById('viewUpdateBtn');
    if (viewUpdBtn) viewUpdBtn.onclick = openUpdateModal;
    const viewUpdBannerBtn = document.getElementById('viewUpdateBannerBtn');
    if (viewUpdBannerBtn) viewUpdBannerBtn.onclick = openUpdateModal;
    const dismissUpdBtn = document.getElementById('dismissUpdateBtn');
    if (dismissUpdBtn && state.update.info) {
      dismissUpdBtn.onclick = () => {
        state.update.dismissedTag = state.update.info.tagName;
        saveUpdatePrefs();
        render();
      };
    }
    const copyRelUrlBtn = document.getElementById('copyReleaseUrlBtn');
    if (copyRelUrlBtn) {
      copyRelUrlBtn.onclick = () => {
        const url =
          state.update.info && C.isTrustedReleaseUrl(state.update.info.htmlUrl)
            ? state.update.info.htmlUrl
            : RELEASES_PAGE_URL;
        copyText(url, '已复制 GitHub Releases 链接');
      };
    }
  }

  function openUpdateModal() {
    const info = state.update.info;
    if (!info) return;
    const modal = document.getElementById('modalContent');
    if (!modal) return;
    const safeUrl = C.isTrustedReleaseUrl(info.htmlUrl) ? info.htmlUrl : RELEASES_PAGE_URL;
    const zipLine = info.ksuZipAsset
      ? `<div class="label-xs mono">KSU 模块包：${esc(info.ksuZipAsset.name)}${
          info.ksuZipAsset.sha256 ? ` · SHA-256 ${esc(info.ksuZipAsset.sha256.slice(0, 16))}…` : ''
        }</div>`
      : '';
    modal.innerHTML = `
      <div class="title-md">发现新版本 ${esc(info.tagName)}</div>
      <div style="font-size:13px;font-weight:600">当前 ${esc(APP_VERSION)} → 最新 ${esc(info.tagName)}</div>
      ${zipLine}
      <div class="subbox" style="max-height:220px;overflow:auto;white-space:pre-wrap;font-size:12px">${esc(
        info.body || '无详细更新日志，请前往 GitHub Release 页面查看。'
      )}</div>
      <div class="muted" style="font-size:12px">KernelSU 管理器已支持通过 <code>updateJson</code> 直接在线更新本模块。</div>
      <div class="row-between" style="justify-content:flex-end;gap:8px;flex-wrap:wrap">
        <button id="modalDismissUpdate" type="button">忽略此版本</button>
        <button id="modalCopyRelease" type="button">复制链接</button>
        <a id="modalOpenRelease" class="primary" style="text-decoration:none;padding:8px 12px;border-radius:10px" href="${esc(
          safeUrl
        )}" target="_blank" rel="noopener noreferrer">打开 Release</a>
        <button id="modalCloseUpdate" type="button">关闭</button>
      </div>
    `;
    openModal();
    const closeBtn = document.getElementById('modalCloseUpdate');
    if (closeBtn) closeBtn.onclick = closeModal;
    const dismissBtn = document.getElementById('modalDismissUpdate');
    if (dismissBtn) {
      dismissBtn.onclick = () => {
        state.update.dismissedTag = info.tagName;
        saveUpdatePrefs();
        closeModal();
        render();
      };
    }
    const copyBtn = document.getElementById('modalCopyRelease');
    if (copyBtn) copyBtn.onclick = () => copyText(safeUrl, '已复制 Release 链接');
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
  loadUpdatePrefs();
  maybeAutoCheckUpdates();
