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

    const upd = state.update;
    const updInfo = upd.info;
    const updStatus = upd.checking
      ? '正在检查 GitHub 最新 Release…'
      : upd.error
      ? `检查失败：${upd.error}`
      : updInfo && updInfo.hasUpdate
      ? `发现新版本 ${updInfo.tagName}`
      : updInfo
      ? `当前已是最新版本（${updInfo.tagName}）`
      : upd.lastCheckedMs
      ? '尚未发现新版本'
      : '尚未检查更新';
    const updTimeStr = upd.lastCheckedMs
      ? new Date(upd.lastCheckedMs).toLocaleString()
      : null;
    const updateCard = `
      <div class="card">
        <div class="row-between">
          <div>
            <div class="title-sm">版本与更新（GitHub）</div>
            <div class="muted" style="font-size:12px">当前版本 ${esc(APP_VERSION)} · rfj53005-gif/VoltSet</div>
          </div>
          <span class="chip ${updInfo && updInfo.hasUpdate ? 'good' : upd.error ? 'danger' : ''}">${
            updInfo && updInfo.hasUpdate ? '有新版本' : upd.error ? '异常' : '只读检查'
          }</span>
        </div>
        <div style="font-size:13px">${esc(updStatus)}</div>
        ${updTimeStr ? `<div class="label-xs">上次检查：${esc(updTimeStr)}</div>` : ''}
        <div class="muted" style="font-size:12px">已配置 KernelSU 管理器 <code>updateJson</code> 在线更新；仅只读请求 GitHub，不上传任何设备数据。</div>
        <div class="grid-2">
          <button type="button" id="autoUpdateToggleBtn">${upd.autoCheck ? '自动检查：已开启' : '自动检查：已关闭'}</button>
          <button type="button" class="primary" id="checkUpdateBtn" ${upd.checking ? 'disabled' : ''}>${
            upd.checking ? '检查中…' : '立即检查更新'
          }</button>
        </div>
        <div class="grid-2">
          ${
            updInfo && updInfo.hasUpdate
              ? `<button type="button" class="primary" id="viewUpdateBtn">查看新版本 ${esc(updInfo.tagName)}</button>`
              : `<button type="button" id="copyReleaseUrlBtn">复制 Releases 链接</button>`
          }
          <a class="chip" style="text-align:center;text-decoration:none;padding:8px 10px" href="${esc(
            updInfo && C.isTrustedReleaseUrl(updInfo.htmlUrl) ? updInfo.htmlUrl : RELEASES_PAGE_URL
          )}" target="_blank" rel="noopener noreferrer">打开 GitHub Releases</a>
        </div>
      </div>
    `;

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
              const upd = state.update;
    const updInfo = upd.info;
    const updStatus = upd.checking
      ? '正在检查 GitHub 最新 Release…'
      : upd.error
      ? `检查失败：${upd.error}`
      : updInfo && updInfo.hasUpdate
      ? `发现新版本 ${updInfo.tagName}`
      : updInfo
      ? `当前已是最新版本（${updInfo.tagName}）`
      : upd.lastCheckedMs
      ? '尚未发现新版本'
      : '尚未检查更新';
    const updTimeStr = upd.lastCheckedMs
      ? new Date(upd.lastCheckedMs).toLocaleString()
      : null;
    const updateCard = `
      <div class="card">
        <div class="row-between">
          <div>
            <div class="title-sm">版本与更新（GitHub）</div>
            <div class="muted" style="font-size:12px">当前版本 ${esc(APP_VERSION)} · rfj53005-gif/VoltSet</div>
          </div>
          <span class="chip ${updInfo && updInfo.hasUpdate ? 'good' : upd.error ? 'danger' : ''}">${
            updInfo && updInfo.hasUpdate ? '有新版本' : upd.error ? '异常' : '只读检查'
          }</span>
        </div>
        <div style="font-size:13px">${esc(updStatus)}</div>
        ${updTimeStr ? `<div class="label-xs">上次检查：${esc(updTimeStr)}</div>` : ''}
        <div class="muted" style="font-size:12px">已配置 KernelSU 管理器 <code>updateJson</code> 在线更新；仅只读请求 GitHub，不上传任何设备数据。</div>
        <div class="grid-2">
          <button type="button" id="autoUpdateToggleBtn">${upd.autoCheck ? '自动检查：已开启' : '自动检查：已关闭'}</button>
          <button type="button" class="primary" id="checkUpdateBtn" ${upd.checking ? 'disabled' : ''}>${
            upd.checking ? '检查中…' : '立即检查更新'
          }</button>
        </div>
        <div class="grid-2">
          ${
            updInfo && updInfo.hasUpdate
              ? `<button type="button" class="primary" id="viewUpdateBtn">查看新版本 ${esc(updInfo.tagName)}</button>`
              : `<button type="button" id="copyReleaseUrlBtn">复制 Releases 链接</button>`
          }
          <a class="chip" style="text-align:center;text-decoration:none;padding:8px 10px" href="${esc(
            updInfo && C.isTrustedReleaseUrl(updInfo.htmlUrl) ? updInfo.htmlUrl : RELEASES_PAGE_URL
          )}" target="_blank" rel="noopener noreferrer">打开 GitHub Releases</a>
        </div>
      </div>
    `;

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
      ${updateCard}
    `;
  }
