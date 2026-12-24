  const C = window.VoltSetCore;
  const APP_VERSION = '__VOLTSET_VERSION__ (KSU WebUI)';
  const RESOLVE_BUNDLE =
    'MOD=/data/adb/modules/voltset; [ -r "$MOD/backend/voltset.sh" ] || MOD=/data/adb/modules_update/voltset; BUNDLE="$MOD/backend"; SH="$BUNDLE/voltset.sh"';
  const POWER_RECORDS_FILE = '/data/adb/voltset/persistent/power-records.csv';
  const AUTO_RESTORE_CONF = '/data/adb/voltset/persistent/auto-restore.conf';
  const AUTO_RESTORE_STATUS = '/data/adb/voltset/persistent/auto-restore.status';
  const LOCAL_STORAGE_KEY = 'voltset_ksu_power_records_v1';
  const UPDATE_PREFS_KEY = 'voltset_ksu_update_prefs_v1';
  const UPDATE_COOLDOWN_MS = 24 * 60 * 60 * 1000;
  const LATEST_RELEASE_API_URL = 'https://api.github.com/repos/rfj53005-gif/VoltSet/releases/latest';
  const RELEASES_PAGE_URL = 'https://github.com/rfj53005-gif/VoltSet/releases';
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
    update: {
      autoCheck: true,
      checking: false,
      info: null,
      error: null,
      dismissedTag: null,
      lastCheckedMs: null,
    },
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
