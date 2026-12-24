  // ---- GitHub Release Update Parser ----
  const GITHUB_OWNER = 'rfj53005-gif';
  const GITHUB_REPO = 'VoltSet';
  const RELEASES_PAGE_URL = `https://github.com/${GITHUB_OWNER}/${GITHUB_REPO}/releases`;
  const VERSION_PATTERN = /^\d+(\.\d+)*(-[0-9A-Za-z.-]+)?(\+[0-9A-Za-z.-]+)?$/;
  const SHA256_DIGEST_PATTERN = /^sha256:([0-9a-fA-F]{64})$/;
  const TRUSTED_ASSET_HOSTS = new Set([
    'objects.githubusercontent.com',
    'release-assets.githubusercontent.com',
  ]);

  function normalizeVersion(raw) {
    const text = String(raw === undefined || raw === null ? '' : raw).trim();
    if (!text) return null;
    const firstToken = text.split(/\s+/, 1)[0];
    if (!firstToken) return null;
    const stripped = firstToken.startsWith('v') || firstToken.startsWith('V') ? firstToken.slice(1) : firstToken;
    return VERSION_PATTERN.test(stripped) ? stripped : null;
  }

  function compareSemVer(a, b) {
    const na = normalizeVersion(a);
    const nb = normalizeVersion(b);
    if (!na) throw new Error(`无效版本号: ${a}`);
    if (!nb) throw new Error(`无效版本号: ${b}`);

    const coreAndPreA = na.split('+', 1)[0];
    const coreAndPreB = nb.split('+', 1)[0];
    const dashA = coreAndPreA.indexOf('-');
    const dashB = coreAndPreB.indexOf('-');
    const coreA = (dashA >= 0 ? coreAndPreA.slice(0, dashA) : coreAndPreA).split('.').map((p) => Number(p));
    const coreB = (dashB >= 0 ? coreAndPreB.slice(0, dashB) : coreAndPreB).split('.').map((p) => Number(p));

    const maxLen = Math.max(coreA.length, coreB.length);
    for (let i = 0; i < maxLen; i++) {
      const va = i < coreA.length ? coreA[i] : 0;
      const vb = i < coreB.length ? coreB[i] : 0;
      if (va !== vb) return va < vb ? -1 : 1;
    }

    const preA = dashA >= 0 ? coreAndPreA.slice(dashA + 1) : '';
    const preB = dashB >= 0 ? coreAndPreB.slice(dashB + 1) : '';
    if (!preA && !preB) return 0;
    if (!preA) return 1;
    if (!preB) return -1;

    const partsA = preA.split('.');
    const partsB = preB.split('.');
    const preMax = Math.max(partsA.length, partsB.length);
    for (let i = 0; i < preMax; i++) {
      if (i >= partsA.length) return -1;
      if (i >= partsB.length) return 1;
      const pa = partsA[i];
      const pb = partsB[i];
      if (pa === pb) continue;
      const da = /^\d+$/.test(pa);
      const db = /^\d+$/.test(pb);
      if (da && db) {
        const naNum = BigInt(pa);
        const nbNum = BigInt(pb);
        return naNum < nbNum ? -1 : 1;
      }
      if (da) return -1;
      if (db) return 1;
      return pa < pb ? -1 : 1;
    }
    return 0;
  }

  function isTrustedReleaseUrl(url) {
    const trimmed = String(url === undefined || url === null ? '' : url).trim();
    if (!trimmed || /[\u0000-\u0020]/.test(trimmed)) return false;
    let parsed;
    try {
      parsed = new URL(trimmed);
    } catch (_) {
      return false;
    }
    if (parsed.protocol !== 'https:') return false;
    if (parsed.username || parsed.password) return false;
    const host = parsed.hostname.toLowerCase();
    if (host === 'github.com') {
      return parsed.pathname.startsWith(`/${GITHUB_OWNER}/${GITHUB_REPO}/`);
    }
    return TRUSTED_ASSET_HOSTS.has(host);
  }

  function parseGitHubRelease(jsonText, currentVersion) {
    const root = typeof jsonText === 'string' ? JSON.parse(jsonText) : jsonText;
    if (!root || typeof root !== 'object' || Array.isArray(root)) {
      throw new Error('GitHub Release 响应不是有效的 JSON 对象');
    }
    if (root.draft === true) throw new Error('忽略草稿 Release');
    if (root.prerelease === true) throw new Error('忽略预发布 Release');

    const tagName = typeof root.tag_name === 'string' ? root.tag_name.trim() : '';
    const versionName = normalizeVersion(tagName);
    if (!versionName) throw new Error(`Release tag_name 无效: ${tagName}`);

    const title = typeof root.name === 'string' && root.name.trim() ? root.name.trim() : tagName;
    const body = typeof root.body === 'string' ? root.body : '';
    const rawHtmlUrl = typeof root.html_url === 'string' ? root.html_url.trim() : '';
    const htmlUrl = isTrustedReleaseUrl(rawHtmlUrl) ? rawHtmlUrl : RELEASES_PAGE_URL;
    const publishedAt =
      typeof root.published_at === 'string' && root.published_at.trim() ? root.published_at.trim() : null;

    const parsedAssets = [];
    if (Array.isArray(root.assets)) {
      for (const item of root.assets) {
        if (!item || typeof item !== 'object') continue;
        const name = typeof item.name === 'string' ? item.name.trim() : '';
        const downloadUrl = typeof item.browser_download_url === 'string' ? item.browser_download_url.trim() : '';
        if (!name || !isTrustedReleaseUrl(downloadUrl)) continue;
        const sizeBytes = typeof item.size === 'number' && Number.isFinite(item.size) && item.size >= 0 ? Math.trunc(item.size) : 0;
        const digestRaw = typeof item.digest === 'string' ? item.digest.trim() : '';
        const match = SHA256_DIGEST_PATTERN.exec(digestRaw);
        parsedAssets.push({
          name,
          downloadUrl,
          sizeBytes,
          sha256: match ? match[1].toLowerCase() : null,
        });
      }
    }

    const apkCandidates = parsedAssets.filter((a) => a.name.toLowerCase().endsWith('.apk'));
    const apkAsset = apkCandidates.find((a) => a.name.toLowerCase().startsWith('voltset-')) || apkCandidates[0] || null;
    const zipCandidates = parsedAssets.filter((a) => a.name.toLowerCase().endsWith('.zip'));
    const ksuZipAsset = zipCandidates.find((a) => a.name.toLowerCase().startsWith('voltset-ksu-')) || zipCandidates[0] || null;

    const curNormalized = normalizeVersion(currentVersion);
    const hasUpdate = Boolean(curNormalized && compareSemVer(versionName, curNormalized) > 0);

    return {
      tagName,
      versionName,
      title,
      body,
      htmlUrl,
      publishedAt,
      apkAsset,
      ksuZipAsset,
      currentVersion: String(currentVersion === undefined || currentVersion === null ? '' : currentVersion),
      hasUpdate,
    };
  }
