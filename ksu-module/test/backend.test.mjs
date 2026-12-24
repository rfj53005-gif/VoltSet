import assert from 'node:assert/strict';
import { execFile, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import vm from 'node:vm';
import { createRequire } from 'node:module';

const C = createRequire(import.meta.url)('../webroot/core.js');
const shell = fs.readFileSync(new URL('../../app/src/main/assets/backend/voltset.sh', import.meta.url), 'utf8');
const bootScript = fs.readFileSync(new URL('../boot-completed.sh', import.meta.url), 'utf8');
const app = fs.readFileSync(new URL('../webroot/app.js', import.meta.url), 'utf8');
const BOOT = '00000000-0000-0000-0000-000000000001';
const DATA = '/data/adb/voltset';
const CONF = DATA + '/persistent/auto-restore.conf';
const STATUS = DATA + '/persistent/auto-restore.status';
const PDP_CDB = '/dev/block/by-name/pdp_cdb_a';
const CDT = '/dev/block/by-name/cdt';

function fixture(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'voltset-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const at = (name) => path.join(dir, name);
  const write = (name, bytes, mode) => {
    fs.mkdirSync(path.dirname(at(name)), { recursive: true });
    fs.writeFileSync(at(name), bytes, { mode });
  };
  const stub = (name, body) => write('/bin/' + name, '#!/bin/sh\n' + body + '\n', 0o700);
  const translate = (script) => script
    .replaceAll('/system/bin/', '/bin/')
    .replace(/\/(?:data\/adb|dev\/block|sys\/|proc\/|lib\/modules)/g, (prefix) => dir + prefix)
    .replaceAll('PATH=/system/bin', 'PATH="' + at('/bin') + ':$PATH"');
  const moduleDir = '/data/adb/modules/voltset';
  const bundle = at(moduleDir + '/backend');
  const script = bundle + '/voltset.sh';
  write(moduleDir + '/backend/voltset.sh', translate(shell)
    // Regular files stand in for block devices in the fixture.
    .replaceAll('[ -b ', '[ -f '));
  write(moduleDir + '/boot-completed.sh', translate(bootScript));
  write('/proc/sys/kernel/random/boot_id', BOOT + '\n');
  write('/proc/mounts', '');
  write(PDP_CDB, 'Set table A');
  write(CDT, Buffer.alloc(1024));
  stub('id', 'echo 0');
  stub('mount', 'echo mount >> "' + at('/mount.log') + '"');
  stub('umount', 'echo umount >> "' + at('/mount.log') + '"');
  stub('insmod', 'exit 97');
  stub('rmmod', 'exit 98');
  stub('blockdev', 'wc -c < "$2"');
  stub('getprop', [
    'case "$1" in',
    '  ro.boot.slot_suffix) echo _a ;;',
    '  ro.soc.model) echo SM8850 ;;',
    '  ro.product.device|ro.product.model|ro.build.version.incremental) echo fixture ;;',
    '  ro.boot.dtb_idx) echo 2 ;;',
    '  ro.boot.bootreason) echo reboot,userrequested ;;',
    '  sys.boot.reason) echo "$BOOT_REASON" ;;',
    'esac',
  ].join('\n'));
  const run = (args, env = {}) => {
    const result = spawnSync('/bin/sh', args, {
      encoding: 'utf8',
      env: { ...process.env, PATH: at('/bin') + ':' + process.env.PATH, ...env },
      maxBuffer: 16 * 1024 * 1024,
    });
    assert.ifError(result.error);
    return result;
  };
  return {
    at, write, stub, run, translate,
    backend: (...args) => run([script, bundle, ...args]),
    boot: (args = [], env = {}) => run([at(moduleDir + '/boot-completed.sh'), ...args], env),
    status: () => C.parseAutoRestoreStatus(fs.readFileSync(at(STATUS), 'utf8')),
    fingerprint: () => createHash('sha256').update(fs.readFileSync(at(PDP_CDB))).digest('hex'),
  };
}

function mockSdam(f) {
  const nvmem = '/sys/devices/0-00/sdam@7100/sdam2/nvmem';
  const data = Buffer.alloc(128);
  data[81] = 0xa9; // CPUSS 2, Global 1, both validity bits set.
  f.write(nvmem, data);
  f.write('/sys/devices/0-00/sdam@7100/uevent', 'DRIVER=qcom,spmi-sdam\nOF_FULLNAME=/pmic/sdam@7100\n');
  f.write('/sys/devices/0-00/uevent', 'OF_NAME=pmk8850\n');
  fs.mkdirSync(f.at('/sys/bus/nvmem/devices'), { recursive: true });
  fs.symlinkSync(f.at(path.dirname(nvmem)), f.at('/sys/bus/nvmem/devices/sdam2'));

  return () => fs.readFileSync(f.at(nvmem))[81];
}

test('manual Set writes recheck firmware and current indices under lock and allow stock recovery without a table', (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const hash = f.fingerprint();
  f.write(PDP_CDB, 'different table');
  const stale = f.backend('set_override', BOOT, '6', '2', '1', hash);
  assert.notEqual(stale.status, 0);
  assert.match(stale.stderr, /pdp_cdb 已变化/);
  assert.equal(readByte(), 0xa9);
  assert.equal(fs.existsSync(f.at(DATA + '/persistent/last-set')), false);
  const current = f.fingerprint();
  assert.notEqual(f.backend('set_override', BOOT, '6', '2', '0', current).status, 0);
  assert.equal(readByte(), 0xa9);
  const applied = f.backend('set_override', BOOT, '6', '2', '1', current);
  assert.equal(applied.status, 0, applied.stderr);
  assert.equal(readByte(), 0xe9);
  assert.match(applied.stdout, /^SDAM_GLOBAL_IDX=1$/m);
  fs.unlinkSync(f.at(PDP_CDB));
  const reset = f.backend('set_override', BOOT, '1', '6', '1');
  assert.equal(reset.status, 0, reset.stderr);
  assert.equal(readByte(), 0x99);
});

test('Set 1 disarms the shared config under lock; invalid state and failed disarm do not write SDAM', (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const hash = f.fingerprint();
  assert.equal(f.backend('set_auto_restore', '1', '6', BOOT, hash).status, 0);
  const armed = fs.readFileSync(f.at(CONF), 'utf8');
  for (const args of [[BOOT, '1', '3', '1'], [BOOT, '1', '2', '0'], ['stale', '1', '2', '1']]) {
    assert.notEqual(f.backend('set_override', ...args).status, 0);
    assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), armed);
    assert.equal(readByte(), 0xa9);
  }
  // A failed config replacement must abort before the SDAM write.
  f.stub('mv', 'case "$*" in *auto-restore.conf*) exit 1 ;; esac\nexec /bin/mv "$@"');
  const failed = f.backend('set_override', BOOT, '1', '2', '1');
  assert.notEqual(failed.status, 0);
  assert.match(failed.stderr, /未写入 Set 1/);
  assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), armed);
  assert.equal(readByte(), 0xa9);
  fs.unlinkSync(f.at('/bin/mv'));
  const done = f.backend('set_override', BOOT, '1', '2', '1');
  assert.equal(done.status, 0, done.stderr);
  assert.match(done.stdout, /^AUTO_RESTORE_SYNC=disabled$/m);
  assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), 'enabled=0\ntarget_set=\n');
  assert.equal(readByte(), 0x99);
  assert.equal(f.backend('auto_restore', '--recheck').status, 0);
  f.write('/proc/sys/kernel/random/boot_id', '00000000-0000-0000-0000-000000000002\n');
  assert.equal(f.boot().status, 0);
  assert.equal(readByte(), 0x99);
  assert.equal(fs.existsSync(f.at(STATUS)), false);
});

test('failed debugfs readback leaves auto-restore disarmed and reports the partial result', (t) => {
  const f = fixture(t);
  const node = '/sys/kernel/debug/qcom_voltage_adj';
  f.write(node + '/set_overrides', 'untouched');
  f.write(node + '/get_overrides', 'CPUSS rails index: 2\nGlobal rails index: 1\n');
  f.write(CONF, 'enabled=1\ntarget_set=6\nallow_cdt_key7=1\n');
  const result = f.backend('set_override', BOOT, '1', '2', '1');
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /已关闭开机自动写入.*写入校验失败/);
  assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), 'enabled=0\ntarget_set=\n');
  assert.equal(fs.existsSync(f.at(DATA + '/persistent/last-set')), false);
});

test('manual non-stock switch only retargets a currently enabled config with matching firmware and CDT checks', (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const hash = f.fingerprint();
  assert.equal(f.backend('set_auto_restore', '1', '6', BOOT, hash).status, 0);
  const apply = (target, previous) => {
    const result = f.backend('set_override', BOOT, String(target), String(previous), '1', hash);
    assert.equal(result.status, 0, result.stderr);
    assert.equal(readByte(), (target << 4) | 0x89);
    const reply = C.parseBackendOutput(result.stdout);
    const config = C.parseAutoRestoreConfig(reply.blocks.AUTO_RESTORE_CONF);
    assert.deepEqual(config, C.parseAutoRestoreConfig(fs.readFileSync(f.at(CONF), 'utf8')));
    return [reply.values.AUTO_RESTORE_SYNC, config.targetSet, config.enabled];
  };
  assert.deepEqual(apply(3, 2), ['updated', 3, true]);
  f.write(CDT, 'invalid');
  assert.deepEqual(apply(4, 3), ['failed', 3, true]);
  f.write(CDT, Buffer.alloc(1024));
  f.write(PDP_CDB, 'changed');
  const next = f.backend('set_override', BOOT, '5', '4', '1', f.fingerprint());
  assert.match(next.stdout, /^AUTO_RESTORE_SYNC=failed$/m);
  assert.match(fs.readFileSync(f.at(CONF), 'utf8'), /^target_set=3$/m);
  f.write(PDP_CDB, 'Set table A');
  assert.equal(f.backend('set_auto_restore', '0', '3').status, 0);
  assert.deepEqual(apply(6, 5), [undefined, 3, false]);
});

test('invalid or conflicting debugfs index text does not reach the Set write node', (t) => {
  const f = fixture(t);
  const node = '/sys/kernel/debug/qcom_voltage_adj';
  f.write(node + '/set_overrides', 'untouched');
  for (const cpu of ['-2', 'error 2', '2\nCPUSS rails index: 3']) {
    f.write(node + '/get_overrides', 'CPUSS rails index: ' + cpu + '\nGlobal rails index: 1\n');
    assert.notEqual(f.backend('set_override', BOOT, '6', '2', '1').status, 0);
    assert.equal(fs.readFileSync(f.at(node + '/set_overrides'), 'utf8'), 'untouched');
  }
});

test('boot hook only writes to the current SDAM fixture after all checks and one read-back', (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const quick = f.backend('quick_status');
  assert.equal(quick.status, 0, quick.stderr);
  assert.match(quick.stdout, /^SDAM_CPUSS_IDX=2$/m);
  assert.doesNotMatch(quick.stdout, /SCMI|PDP_CDB|PROBE/);

  const arm = f.backend('set_auto_restore', '1', '6', BOOT, f.fingerprint());
  assert.equal(arm.status, 0, arm.stderr);
  const dry = f.boot(['--dry-run']);
  assert.equal(dry.status, 0, dry.stderr);
  assert.match(dry.stdout, /action=dry_run_would_write/);
  assert.equal(readByte(), 0xa9);
  assert.equal(fs.existsSync(f.at(STATUS)), false);

  const applied = f.boot();
  assert.equal(applied.status, 0, applied.stderr);
  assert.equal(f.status().action, 'written');
  assert.equal(readByte(), 0xe9);
  assert.equal(fs.readFileSync(f.at(DATA + '/persistent/last-set'), 'utf8'), BOOT + ' 6\n');
  assert.equal(f.boot().status, 0);
  assert.equal(f.status().action, 'written');

  f.write('/proc/sys/kernel/random/boot_id', '00000000-0000-0000-0000-000000000002\n');
  assert.equal(f.boot().status, 0);
  assert.equal(f.status().action, 'skipped_already_target');
});

test('boot hook skips old configs, firmware changes, active CDT Key 7 and bad CDT data', (t) => {
  const f = fixture(t);
  const enabled = 'enabled=1\ntarget_set=6\n';
  const setNode = '/sys/kernel/debug/qcom_voltage_adj/set_overrides';
  f.write(setNode, 'untouched');
  f.write('/sys/kernel/debug/qcom_voltage_adj/get_overrides', 'CPUSS rails index: 2\nGlobal rails index: 1\n');
  f.write(CONF, enabled);
  const expectSkip = (action) => {
    const result = f.boot(['--dry-run']);
    assert.equal(result.status, 0, result.stderr);
    assert.ok(result.stdout.includes('action=' + action), result.stdout);
    assert.equal(fs.readFileSync(f.at(setNode), 'utf8'), 'untouched');
  };
  expectSkip('skipped_firmware');
  const hash = f.fingerprint();
  f.write(CONF, enabled + 'pdp_cdb_sha256=' + hash + '\n');
  f.write(PDP_CDB, 'Set table B');
  expectSkip('skipped_firmware');
  const stale = f.backend('set_auto_restore', '1', '6', BOOT, hash);
  assert.notEqual(stale.status, 0);
  f.write(PDP_CDB, 'Set table A');

  const cdt = Buffer.alloc(1024);
  cdt.write('CDT');
  cdt.writeUInt16LE(18, 14);
  cdt.writeUInt16LE(12, 16);
  cdt[18] = 6;
  cdt[27] = 1;
  cdt[28] = 7;
  cdt[29] = 1;
  f.write(CDT, cdt);
  expectSkip('skipped_cdt');
  cdt[29] = 0;
  f.write(CDT, cdt);
  expectSkip('dry_run_would_write');
  cdt[0] = 0;
  f.write(CDT, cdt);
  expectSkip('skipped_cdt');
  fs.unlinkSync(f.at(CDT));
  expectSkip('skipped_cdt');
});

test('an abnormal boot pauses auto-restore across later normal boots', (t) => {
  const f = fixture(t);
  f.write(CONF, 'enabled=1\ntarget_set=6\npdp_cdb_sha256=' + f.fingerprint() + '\n');
  const dry = f.boot(['--dry-run'], { BOOT_REASON: 'Kernel_Panic' });
  assert.match(dry.stdout, /action=skipped_bootreason/);
  assert.match(fs.readFileSync(f.at(CONF), 'utf8'), /^enabled=1/m);
  const skipped = f.boot([], { BOOT_REASON: 'reboot,software,watchdog' });
  assert.equal(skipped.status, 0, skipped.stderr);
  assert.equal(f.status().action, 'skipped_bootreason');
  assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), 'enabled=0\ntarget_set=6\n');
  f.write('/proc/sys/kernel/random/boot_id', '00000000-0000-0000-0000-000000000002\n');
  assert.equal(f.boot().status, 0);
  assert.equal(f.status().bootId, BOOT);
});

test('restore_on_boot pauses on pstore crash keywords, ignores benign pstore logs, and gates allow_cdt opt-in', (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const hash = f.fingerprint();
  const cdt = Buffer.alloc(1024);
  cdt.write('CDT');
  cdt.writeUInt16LE(18, 14);
  cdt.writeUInt16LE(12, 16);
  cdt[18] = 6; cdt[27] = 1; cdt[28] = 7; cdt[29] = 0; // CDT off
  f.write(CDT, cdt);

  // Benign console-ramoops without panic/watchdog keywords must NOT pause auto-restore.
  f.write('/sys/fs/pstore/console-ramoops-0', 'Linux version 6.12.0\nnormal shutdown log\n');
  f.write(CONF, `enabled=1\ntarget_set=6\npdp_cdb_sha256=${hash}\n`);
  const benignRun = f.boot(['--dry-run']);
  assert.equal(benignRun.status, 0, benignRun.stderr);
  assert.match(benignRun.stdout, /action=dry_run_would_write/);

  // mtdoops / DEBUG lines in console-ramoops must NOT false-positive as Oops/BUG crashes.
  f.write(
    '/sys/fs/pstore/console-ramoops-0',
    [
      'Command line: loglevel=6 console=ttynull mtdoops.devname=/dev/block/by-name/oops mtdoops.bootmode=normal',
      '[    2.012345][   T702] mtdoops: <monitor fail>mtdoops_init_header-402:mtdoops_header magic',
      'DEBUG: normal init sequence',
      '',
    ].join('\n'),
  );
  const mtdoopsRun = f.boot(['--dry-run']);
  assert.equal(mtdoopsRun.status, 0, mtdoopsRun.stderr);
  assert.match(mtdoopsRun.stdout, /action=dry_run_would_write/);
  const mtdoopsStatus = f.backend('status');
  assert.equal(mtdoopsStatus.status, 0, mtdoopsStatus.stderr);
  assert.match(mtdoopsStatus.stdout, /^pstore_crash=none$/m);

  // Benign console-ramoops must NOT hide a subsequent dmesg-ramoops crash dump.
  f.write('/sys/fs/pstore/dmesg-ramoops-0', 'raw oops buffer\n');
  const dmesgFallbackStatus = f.backend('status');
  assert.equal(dmesgFallbackStatus.status, 0, dmesgFallbackStatus.stderr);
  assert.match(dmesgFallbackStatus.stdout, /^pstore_crash=dmesg-ramoops-0 \(present\)$/m);
  fs.unlinkSync(f.at('/sys/fs/pstore/dmesg-ramoops-0'));

  // Real Oops:/BUG: patterns must trigger skipped_pstore, pause config, and surface in status.
  for (const [idx, crashLine] of [
    '[   28.384279][ T3805] Internal error: Oops: 0000000086000006',
    'Oops: fatal exception',
    'BUG: unable to handle page fault',
  ].entries()) {
    f.write('/proc/sys/kernel/random/boot_id', `00000000-0000-0000-0000-00000000010${idx}\n`);
    f.write(CONF, `enabled=1\ntarget_set=6\npdp_cdb_sha256=${hash}\n`);
    f.write('/sys/fs/pstore/console-ramoops-0', `boot log\n${crashLine}\n`);
    const crashRun = f.boot([]);
    assert.equal(crashRun.status, 0, crashRun.stderr);
    assert.equal(f.status().action, 'skipped_pstore', crashLine);
    assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), 'enabled=0\ntarget_set=6\n', crashLine);
    const crashStatus = f.backend('status');
    assert.equal(crashStatus.status, 0, crashStatus.stderr);
    assert.match(crashStatus.stdout, /^pstore_crash=console-ramoops-0: /m, crashLine);
  }

  // Real Kernel panic keyword in pstore must trigger skipped_pstore and pause config.
  f.write('/proc/sys/kernel/random/boot_id', `${BOOT}\n`);
  f.write(CONF, `enabled=1\ntarget_set=6\npdp_cdb_sha256=${hash}\n`);
  f.write('/sys/fs/pstore/console-ramoops-0', 'boot log\nKernel panic - not syncing: Fatal exception\n');
  const panicRun = f.boot([]);
  assert.equal(panicRun.status, 0, panicRun.stderr);
  assert.equal(f.status().action, 'skipped_pstore');
  assert.equal(fs.readFileSync(f.at(CONF), 'utf8'), 'enabled=0\ntarget_set=6\n');

  // Remove pstore crash log, enable CDT Key 7: blocked by default, allowed with explicit allow_cdt.
  fs.unlinkSync(f.at('/sys/fs/pstore/console-ramoops-0'));
  cdt[29] = 1;
  f.write(CDT, cdt);
  const blockedEnable = f.backend('set_auto_restore', '1', '6', BOOT, hash);
  assert.notEqual(blockedEnable.status, 0);

  const allowEnable = f.backend('set_auto_restore', '1', '6', BOOT, hash, 'allow_cdt');
  assert.equal(allowEnable.status, 0, allowEnable.stderr);
  assert.match(fs.readFileSync(f.at(CONF), 'utf8'), /^allow_cdt_key7=1$/m);

  f.write('/proc/sys/kernel/random/boot_id', '00000000-0000-0000-0000-000000000003\n');
  const allowBoot = f.boot([]);
  assert.equal(allowBoot.status, 0, allowBoot.stderr);
  assert.equal(f.status().action, 'written');
  assert.equal(readByte(), 0xe9);
  assert.match(f.status().detail, /忽略 CDT Key 7/);

  // save_baseline MUST remain strictly blocked when CDT Key 7 is active.
  f.write(DATA + '/session/boot', '00000000-0000-0000-0000-000000000003\n');
  f.write(DATA + '/session/boot-cpuss-idx', '1\n');
  assert.notEqual(f.backend('save_baseline', '00000000-0000-0000-0000-000000000003').status, 0);

  // Corrupt CDT MUST remain strictly blocked even if allow_cdt was passed.
  cdt[0] = 0;
  f.write(CDT, cdt);
  assert.notEqual(f.backend('set_auto_restore', '1', '6', '00000000-0000-0000-0000-000000000003', hash, 'allow_cdt').status, 0);
  f.write('/proc/sys/kernel/random/boot_id', '00000000-0000-0000-0000-000000000004\n');
  assert.equal(f.boot([]).status, 0);
  assert.equal(f.status().action, 'skipped_cdt');
});

test('the shared debugfs fallback cannot mount before locking and is cleaned on error', (t) => {
  const f = fixture(t);
  f.stub('flock', 'exit 1');
  assert.match(f.backend('status').stderr, /另一项 Root 操作/);
  assert.equal(fs.existsSync(f.at('/mount.log')), false);

  fs.unlinkSync(f.at('/bin/flock'));
  assert.match(f.backend('quick_status', 'bad_argument').stderr, /参数无效/);
  assert.equal(fs.readFileSync(f.at('/mount.log'), 'utf8'), 'mount\numount\n');
});

test('GPU info uses the active partition fallback and the namespace helper for cmd-db', (t) => {
  const f = fixture(t);
  f.write('/sys/class/block/sdb42/uevent', 'DEVNAME=sdb42\nPARTNAME=vendor_boot_a\n');
  f.write('/dev/block/sdb42', Buffer.alloc(4096));
  f.write('/data/adb/modules/voltset/backend/bin/vsetns', [
    '#!/bin/sh',
    'echo namespace >> "' + f.at('/mount.log') + '"',
    'printf "0 gfx.lvl 0 0 0050\\n" > "' + f.at('/sys/kernel/debug/cmd-db') + '"',
    'exec "$@"',
    '',
  ].join('\n'));
  fs.mkdirSync(f.at('/sys/kernel/debug'), { recursive: true });
  const info = f.backend('gpu_info', '1');
  assert.equal(info.status, 0, info.stderr);
  assert.ok(info.stdout.includes('source=' + f.at('/dev/block/sdb42') + '\n'));
  assert.match(info.stdout, /^gfx=0 gfx\.lvl 0 0 0050$/m);
  assert.equal(fs.readFileSync(f.at('/mount.log'), 'utf8'), 'namespace\n');
});

test('PDP reads keep bytes beyond 1 MiB and cap the raw fallback at 4 MiB', (t) => {
  const f = fixture(t);
  const length = 4 * 1024 * 1024;
  const firmware = Buffer.alloc(length + 4096);
  firmware[length - 1] = 177;
  f.write('/dev/block/by-name/pdp_a', firmware);
  f.stub('gzip', 'exit 1');
  const status = f.backend('status');
  assert.equal(status.status, 0, status.stderr);
  const { blocks, values } = C.parseBackendOutput(status.stdout);
  const prefix = Buffer.from(blocks.PDP_FW_B64, 'base64');
  assert.equal(prefix.length, length);
  assert.equal(prefix[length - 1], 177);
  assert.equal(values.PDP_CDB_SHA256, f.fingerprint());
});

test('native QPT keeps SM8850 policy identities and distinguishes unknown cores from offline', {
  skip: process.platform !== 'linux',
}, async (t) => {
  const f = fixture(t);
  const helper = f.at('/bin/vsetqpt');
  const build = spawnSync('cc', [
    '-O2', '-Wall', '-Wextra', '-Werror', '-DSYSFS_ROOT="' + f.at('/sys') + '"',
    '-DPROC_STAT="' + f.at('/proc/stat') + '"', '-DPROC_MOUNTS="' + f.at('/proc/mounts') + '"',
    '-o', helper, 'vsetqpt.c',
  ], { encoding: 'utf8', cwd: new URL('../../native/qpt/', import.meta.url) });
  if (build.error?.code === 'ENOENT') return t.skip('native fixture requires a host C compiler');
  assert.ifError(build.error);
  assert.equal(build.status, 0, build.stderr);
  const frame = () => new Promise((resolve, reject) => {
    const proc = execFile(helper, [f.at('/sample.lock')], {
      env: { VOLTSET_PMIC_VOLT: '0' }, timeout: 3000,
    }, (err, stdout) => err ? reject(err) : resolve(stdout.trim()));
    proc.stdout.once('data', () => proc.stdin.end());
  });
  const cpu = '/sys/devices/system/cpu';
  const policy = cpu + '/cpufreq/policy';
  f.write('/sys/devices/soc0/machine', 'SM8850');
  f.write('/sys/class/powercap/qpt:0:0/name', 'cpu-m');
  f.write('/sys/class/powercap/qpt:0:0/energy_uj', '500');
  f.write(policy + '6/scaling_cur_freq', '3222000');
  f.write('/proc/stat', 'cpu6 10 20 30 40 50 60 70 80\n');
  const single = await frame();
  assert.match(single, /FREQ_CPU0_KHZ=0\tFREQ_CPU1_KHZ=3222000/);
  assert.ok(single.endsWith('CPU_CORES=?,?,?,?,?,?,on,?'));
  assert.deepEqual(C.parseQptStreamFrame(single).coreStatuses, [{ coreId: 6, online: true, loadPct: null }]);

  f.write(cpu + '/cpu1/online', '0');
  f.write(cpu + '/cpu2/online', '1');
  f.write(cpu + '/online', '0-2,invalid');
  const fallback = await frame();
  assert.ok(fallback.endsWith('CPU_CORES=?,off,on,?,?,?,on,?'));

  f.write(cpu + '/online', '0-2,4-5,7');
  f.write(policy + '6/related_cpus', '6 7');
  f.write(policy + '6/scaling_max_freq', '3300000');
  f.write(policy + '0/scaling_cur_freq', '1400000');
  f.write(policy + '0/scaling_max_freq', '3900000');
  f.write(policy + '0/related_cpus', '0-5');
  const both = await frame();
  assert.match(both, /FREQ_CPU0_KHZ=1400000\tFREQ_CPU1_KHZ=3222000/);
  assert.ok(both.endsWith('CPU_CORES=on,on,on,off,on,on,off,on'));

  f.write(policy + '0/related_cpus', '0 6');
  assert.match(await frame(), /FREQ_CPU0_KHZ=0\tFREQ_CPU1_KHZ=3222000/);
});

test('QPT maps mid and large frequency values to discovered policies', (t) => {
  const f = fixture(t);
  for (const [policy, max, freq] of [[2, 1500000, 600000], [8, 2700000, 1500000], [14, 3800000, 2500000]]) {
    const cpu = '/sys/devices/system/cpu/cpufreq/policy' + policy;
    f.write(cpu + '/cpuinfo_max_freq', max + '\n');
    f.write(cpu + '/scaling_cur_freq', freq + '\n');
  }
  const sample = f.backend('power_sample');
  assert.equal(sample.status, 0, sample.stderr);
  assert.match(sample.stdout, /^FREQ_CPU0_KHZ=1500000$/m);
  assert.match(sample.stdout, /^FREQ_CPU1_KHZ=2500000$/m);
});

test('WebUI can read the first status of a new boot and cleans up a short chunk', async (t) => {
  const f = fixture(t);
  f.write(DATA + '/session/boot', 'previous boot\n');
  f.write(DATA + '/session/stale', 'previous boot data');
  let corruptRead = false;
  const window = {
    VoltSetCore: C,
    addEventListener() {},
    ksu: {
      exec(command, _options, callback) {
        const result = f.run(['-c', f.translate(command)]);
        let out = result.stdout.replaceAll(f.at(DATA + '/webui-status.'), DATA + '/webui-status.');
        if (corruptRead && command.startsWith('dd ')) out = out.slice(0, -1);
        window[callback](result.status, out, result.stderr);
      },
    },
  };
  const document = {
    getElementById: () => ({}),
    querySelectorAll: () => [],
    addEventListener() {},
  };
  vm.runInNewContext(app.replace('  refresh();\n})();', '  window.readStatus = runBackendStatusChunked;\n})();'), {
    document, window, TextDecoder, setTimeout, clearTimeout,
  });
  const first = await window.readStatus();
  assert.match(first, new RegExp('BOOT_ID=' + BOOT));
  assert.equal(fs.existsSync(f.at(DATA + '/session/stale')), false);
  const listTransfers = () => fs.readdirSync(f.at(DATA)).filter((name) => name.startsWith('webui-status.'));
  assert.deepEqual(listTransfers(), []);
  corruptRead = true;
  await assert.rejects(window.readStatus(), /分块读取状态失败/);
  assert.deepEqual(listTransfers(), []);
});

function webUiPage(tab = 'power', snapshot = { bootCpussIndex: 6, bootSet: C.computeBootSetStatus({ firstSdamIndex: 6, scmiInferredIndex: 6 }), systemProbe: { qptRails: ['cpu-m', 'cpu-l'] } }) {
  const node = () => ({ textContent: '', classList: { toggle() {}, add() {}, remove() {} } });
  const nodes = new Map(['refreshBtn', 'modalBackdrop', 'modalContent', 'modalCancel', 'modalConfirm'].map((id) => [id, node()]));
  let redraws = 0;
  nodes.set('mainContent', {
    set innerHTML(html) {
      redraws++;
      for (const id of html.matchAll(/\bid="([^"]+)"/g)) nodes.set(id[1], node());
    },
  });
  const document = {
    getElementById: (id) => nodes.get(id),
    querySelectorAll: () => [],
    addEventListener() {},
  };
  const window = { VoltSetCore: C, addEventListener() {} };
  vm.runInNewContext(app.replace('  refresh();\n})();', [
    '  window.testPage = { state, render, openApplyModal, startQptMonitor, stopQptMonitor };',
    '})();',
  ].join('\n')), { document, window, setTimeout, clearTimeout, setInterval, clearInterval, performance });
  const page = window.testPage;
  page.state.tab = tab;
  page.state.snapshot = snapshot;
  page.render();
  return { window, page, nodes, redraws: () => redraws };
}

test('WebUI can explicitly restage stock after false Set 1 readback, without claiming stock is restored', async (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const nvmem = f.at("/sys/devices/0-00/sdam@7100/sdam2/nvmem");
  const initial = fs.readFileSync(nvmem);
  initial[81] = 0x99;
  fs.writeFileSync(nvmem, initial);
  const golden = await C.buildDeviceSnapshot(fs.readFileSync(new URL('../../shared-fixtures/status-golden.txt', import.meta.url), 'utf8'));
  const boot = { firstSdamIndex: 1, previousTargetIndex: null, stagedThisBootIndex: null, firmwareIndex: null, scmiInferredIndex: 6 };
  const makeSnap = (b, extra = {}) => C.enrichSnapshotHelpers({
    ...golden, bootId: BOOT, sdamCpussIndex: 1, sdamGlobalIndex: 1,
    bootSet: C.computeBootSetStatus(b), ...extra,
  });
  const snap = makeSnap(boot);
  assert.equal(snap.bootCpussIndex, 1); // First SDAM observation, not verification.
  assert.equal(snap.needsStockRestage, true);
  assert.equal(snap.canSaveStockBaseline, false);
  assert.equal(snap.pendingReboot, false);
  assert.equal(makeSnap({ ...boot, scmiInferredIndex: 1 }).canSelectSet(1), false);
  assert.equal(makeSnap({ ...boot, scmiInferredIndex: null }).canSelectSet(1), false);
  assert.equal(makeSnap(boot, { adjSetNodePresent: false }).canSelectSet(1), false);
  const { window, page, nodes } = webUiPage('sets', snap);
  assert.ok(nodes.get('resetSet1Btn'));
  assert.equal(nodes.get('rebootBtn'), undefined);

  const calls = [];
  window.ksu = {
    exec(command, _opts, cb) {
      calls.push(command);
      const result = f.run(['-c', f.translate(command)]);
      window[cb](result.status, result.stdout, result.stderr);
    },
  };
  // Android enabled Set 6 after the WebUI cached "off". No second disable call is needed.
  assert.equal(page.state.autoRestore.enabled, false);
  assert.equal(f.backend('set_auto_restore', '1', '6', BOOT, f.fingerprint()).status, 0);
  nodes.get('resetSet1Btn').onclick();
  assert.match(nodes.get('modalContent').innerHTML, /先关闭开机自动写入/);
  assert.equal(calls.length, 0);
  await nodes.get('modalConfirm').onclick();
  assert.equal(page.state.error, null);
  assert.equal(calls.length, 1);
  assert.equal(readByte(), 0x99);
  assert.equal(page.state.autoRestore.enabled, false);
  assert.equal(C.parseAutoRestoreConfig(fs.readFileSync(f.at(CONF), 'utf8')).enabled, false);
  assert.equal(f.backend('auto_restore', '--recheck').status, 0);
  assert.equal(readByte(), 0x99);
  assert.equal(page.state.snapshot.pendingSetIndex, 1);
  assert.equal(page.state.snapshot.canSelectSet(1), false);
  assert.equal(page.state.snapshot.canSaveStockBaseline, false);
  assert.ok(nodes.get('rebootBtn'));
  assert.equal(makeSnap({ ...boot, previousTargetIndex: 1, scmiInferredIndex: 1 }).pendingReboot, false);
});

test('WebUI previews against the boot Set and can confirm a stock reset after losing the firmware table', async (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const golden = await C.buildDeviceSnapshot(fs.readFileSync(new URL('../../shared-fixtures/status-golden.txt', import.meta.url), 'utf8'));
  const snap = C.enrichSnapshotHelpers({ ...golden, bootId: BOOT, sdamCpussIndex: 2, sdamGlobalIndex: 1 });
  const { window, page, nodes } = webUiPage('sets', snap);
  const calls = [];
  window.ksu = {
    exec(command, _options, callback) {
      calls.push(command);
      const result = f.run(['-c', f.translate(command)]);
      window[callback](result.status, result.stdout, result.stderr);
    },
  };
  nodes.get('resetSet1Btn').onclick();
  assert.match(nodes.get('modalContent').innerHTML, /相对本次开机 Set 3/);
  const oldConfirm = nodes.get('modalConfirm').onclick;
  page.state.snapshot = C.enrichSnapshotHelpers({ ...snap, pdpCdb: null, pdpCdbSha256: null, pdpCdbError: 'unavailable', setEstimates: {} });
  await oldConfirm();
  assert.equal(calls.length, 0);
  assert.equal(readByte(), 0xa9);
  fs.unlinkSync(f.at(PDP_CDB));
  page.render();
  nodes.get('resetSet1Btn').onclick();
  assert.match(nodes.get('modalContent').innerHTML, /恢复默认 CPU 档位 Set 1/);
  assert.doesNotMatch(nodes.get('modalContent').innerHTML, /表定偏移|同频 CX 变化/);
  await nodes.get('modalConfirm').onclick();
  assert.equal(calls.length, 1);
  assert.equal(page.state.error, null);
  assert.equal(page.state.snapshot.sdamCpussIndex, 1);
  assert.equal(page.state.snapshot.sdamGlobalIndex, 1);
  assert.equal(readByte(), 0x99);
});

test('Set confirmation uses the SCMI reference when it disagrees with the boot SDAM readback', async () => {
  const raw = fs.readFileSync(new URL('../../shared-fixtures/status-golden.txt', import.meta.url), 'utf8');
  const golden = await C.buildDeviceSnapshot(raw);
  const bootSet = C.computeBootSetStatus({ firstSdamIndex: 6, previousTargetIndex: 6, scmiInferredIndex: 1 });
  const snap = C.enrichSnapshotHelpers({ ...golden, bootSet, bootCpussIndex: bootSet.runningIndex, sdamCpussIndex: 6 });
  const { page, nodes } = webUiPage('sets', snap);
  page.openApplyModal(4);
  const html = nodes.get('modalContent').innerHTML;
  assert.match(html, /相对SCMI 推定的 Set 1/);
  assert.match(html, /小核 -36 mV · 降低 4 \/ 持平 0 \/ 升高 0/);
  assert.doesNotMatch(html, /相对本次开机 Set 6/);
});

test('WebUI save button and actual handler reject unconfirmed, conflicting or tied labels without overwriting history', async () => {
  const { page, nodes } = webUiPage();
  const previous = { 1: { setId: 1, recordedAtMs: 123, avgCpuTotalMw: 400, sampleCount: 4, elapsedSec: 4 } };
  page.state.savedPowerRecords = previous;
  page.state.qptSession = C.summarizeQptSession(Array.from({ length: 3 }, () => ({
    cpuMidMw: 180, cpuLargeMw: 120, cpuTotalMw: 300, gpuMw: null, nspMw: null, dtMs: 1000,
  })));
  const initial = nodes.get('qptSaveBtn').onclick;
  for (const evidence of [
    { firstSdamIndex: 1 },
    { firstSdamIndex: 1, previousTargetIndex: 1, scmiInferredIndex: 6 },
    { firstSdamIndex: 6, scmiInferredIndex: 1 },
    { firstSdamIndex: 1, scmiAmbiguousAcrossDriftModels: true },
    { firstSdamIndex: 6, scmiInferredIndex: 6, scmiUsedHint: true },
    { firmwareIndex: 4, scmiInferredIndex: 1 },
    { stagedThisBootIndex: 6 },
  ]) {
    const bootSet = C.computeBootSetStatus(evidence);
    page.state.snapshot = { ...page.state.snapshot, bootSet, bootCpussIndex: bootSet.runningIndex };
    page.render();
    assert.equal(nodes.get('qptSaveBtn').disabled, true);
    assert.match(nodes.get('qptSaveHint').textContent, /SCMI 未唯一确认/);
    await initial(); // An already-bound or stale click must re-check the current snapshot.
    assert.equal(page.state.savedPowerRecords, previous);
  }
  const bootSet = C.computeBootSetStatus({ firstSdamIndex: 6, scmiInferredIndex: 6, stagedThisBootIndex: 1 });
  page.state.snapshot = { ...page.state.snapshot, bootSet, bootCpussIndex: 6 };
  page.state.snapshot = { ...page.state.snapshot, cdtStatus: { key7Enabled: true } };
  page.render();
  assert.match(nodes.get('qptSaveHint').textContent, /CDT Key 7/);
  await initial();
  assert.equal(page.state.savedPowerRecords, previous);
  page.state.snapshot = { ...page.state.snapshot, cdtStatus: { key7Enabled: false } };
  page.state.error = 'stale';
  await initial();
  assert.equal(page.state.savedPowerRecords, previous);
  page.state.error = null;
  page.render();
  assert.equal(nodes.get('qptSaveBtn').disabled, false);
  await nodes.get('qptSaveBtn').onclick();
  assert.equal(page.state.savedPowerRecords[6].avgCpuTotalMw, 300);
  assert.equal(page.state.savedPowerRecords[1], previous[1]);
});

test('WebUI uses one spawn and updates QPT readings without replacing the controls', async () => {
  const { window, page, nodes, redraws } = webUiPage();
  const lease = DATA + '/qpt-web.ABC12345';
  const calls = [];
  let child;
  window.ksu = {
    exec(command, _options, cb) {
      calls.push(command);
      window[cb](0, command.includes('mktemp') ? lease : '', '');
    },
    spawn(command, _args, _options, cb) {
      calls.push(command);
      child = window[cb];
    },
  };
  const stopButton = nodes.get('qptToggleBtn');
  const saveButton = nodes.get('qptSaveBtn');
  const activeTask = page.startQptMonitor();
  await new Promise((resolve) => setImmediate(resolve));
  try {
    assert.equal(calls.length, 2);
    assert.match(calls[1], /power_stream/);
    for (let i = 1; i <= 4; i++) {
      child.stdout.emit('data', 'QPT_SAMPLE_NS=' + i * 1e9 + '\tQPT_RAIL=cpu-m:' + i * 200000 + '\tQPT_RAIL=cpu-l:' + i * 100000);
    }
    assert.equal(redraws(), 1);
    assert.equal(nodes.get('qptToggleBtn'), stopButton);
    assert.equal(nodes.get('qptSaveBtn'), saveButton);
    assert.equal(nodes.get('qptMidPower').textContent, '200 mW');
    assert.match(nodes.get('qptSubtitle').textContent, /采样 3 次/);
    assert.equal(saveButton.disabled, false);
    assert.equal(calls.length, 2);
  } finally {
    page.stopQptMonitor();
    child?.emit('exit', 0);
    await activeTask;
  }
  assert.equal(page.state.qptMonitoring, false);
  assert.equal(stopButton.textContent, '开始监测');
  assert.equal(calls[2], "rm -f '" + lease + "'");
});

test('WebUI updates clocks on counter reset and retains only statistics after stop', async () => {
  const { window, page, nodes } = webUiPage();
  let child;
  window.ksu = {
    exec(command, _options, cb) {
      window[cb](0, command.includes('mktemp') ? DATA + '/qpt-web.ABC12345' : '', '');
    },
    spawn(_command, _args, _options, cb) { child = window[cb]; },
  };
  const active = page.startQptMonitor();
  await new Promise((resolve) => setImmediate(resolve));
  try {
    child.stdout.emit('data', 'QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:10\tQPT_RAIL=cpu-l:20');
    child.stdout.emit('data', 'QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:1000010\tQPT_RAIL=cpu-l:2000020\tFREQ_CPU0_KHZ=2000000\tTEMP_CPU_MC=42000');
    assert.equal(nodes.get('qptCpuPower').textContent, '3000 mW');
    assert.equal(nodes.get('qptMidFreq').textContent, '2000 MHz');
    child.stdout.emit('data', 'QPT_SAMPLE_NS=3000000000\tQPT_RAIL=cpu-m:0\tFREQ_CPU0_KHZ=900000');
    assert.equal(nodes.get('qptCpuPower').textContent, '-- mW');
    assert.equal(nodes.get('qptMidFreq').textContent, '900 MHz');
    assert.doesNotMatch(nodes.get('qptSubtitle').textContent, /42.0°C/);
    assert.equal(page.state.qptSession.completeCpuSamples, 1);
  } finally {
    page.stopQptMonitor();
    child?.emit('exit', 0);
    await active;
  }
  assert.equal(page.state.qptLastSample, null);
  assert.equal(page.state.qptInstant, null);
  assert.equal(nodes.get('qptReadings').hidden, true);
  assert.equal(nodes.get('qptStats').hidden, false);
  assert.match(nodes.get('qptSubtitle').textContent, /监测已停止/);
});

test('stopping while an older WebUI host is enabling QPT restores the previous switch state', async () => {
  const { window, page } = webUiPage();
  let enableFinished;
  let disableCount = 0;
  window.ksu = {
    exec(command, _options, cb) {
      if (command.includes("'power_enable'")) enableFinished = () => window[cb](0, 'QPT_CHANGED=1', '');
      else {
        assert.match(command, /'power_disable'/);
        disableCount++;
        window[cb](0, '', '');
      }
    },
  };
  const activeTask = page.startQptMonitor();
  page.stopQptMonitor();
  enableFinished();
  await activeTask;
  assert.equal(disableCount, 1);
  assert.equal(page.state.qptMonitoring, false);
});

test('backend reads/writes 12-col power records, rejects malformed CSV, and reads auto_restore state', (t) => {
  const f = fixture(t);
  f.write(DATA + '/persistent/auto-restore.conf', 'enabled=1\ntarget_set=6\n');
  f.write(DATA + '/persistent/auto-restore.status', 'boot_id=' + BOOT + '\naction=refreshed\n');
  f.write('/sys/fs/pstore/console-ramoops-0', 'Kernel panic - not syncing: test\n');
  f.stub('getprop', [
    'case "$1" in',
    '  ro.boot.slot_suffix) echo _a ;;',
    '  ro.soc.model) echo SM8850 ;;',
    '  ro.product.device|ro.product.model|ro.build.version.incremental) echo fixture ;;',
    '  ro.boot.dtb_idx) echo 2 ;;',
    '  ro.boot.bootreason|sys.boot.reason) echo "${BOOT_REASON:-reboot,userrequested}" ;;',
    'esac',
  ].join('\n'));

  const empty = f.backend('read_power_records');
  assert.equal(empty.status, 0, empty.stderr);
  assert.match(empty.stdout, /POWER_RECORDS_EMPTY=1/);

  const validCsv = '3,3,32,500,700,1200,150,0,1700000000000,1900,2600,432\n1,2,20,400,600,1000,100,0,1700000001000\n';
  const b64Valid = Buffer.from(validCsv, 'utf8').toString('base64');
  const writeOk = f.backend('write_power_records', b64Valid);
  assert.equal(writeOk.status, 0, writeOk.stderr);

  const readBack = f.backend('read_power_records');
  assert.equal(readBack.status, 0, readBack.stderr);
  assert.match(readBack.stdout, /POWER_RECORDS_BEGIN/);
  assert.match(readBack.stdout, /3,3,32,500,700,1200,150,0,1700000000000,1900,2600,432/);

  const b64Bad = Buffer.from('99,not_a_number\n', 'utf8').toString('base64');
  const writeBad = f.backend('write_power_records', b64Bad);
  assert.notEqual(writeBad.status, 0);

  const ar = f.backend('read_auto_restore');
  assert.equal(ar.status, 0, ar.stderr);
  assert.match(ar.stdout, /KSU_MODULE_INSTALLED=1/);
  assert.match(ar.stdout, /target_set=6/);
  assert.match(ar.stdout, /action=refreshed/);

  const st = f.run(
    [f.at('/data/adb/modules/voltset/backend/voltset.sh'), f.at('/data/adb/modules/voltset/backend'), 'status'],
    { BOOT_REASON: 'kernel_panic' },
  );
  assert.equal(st.status, 0, st.stderr);
  assert.match(st.stdout, /boot_reason=kernel_panic/);
  assert.match(st.stdout, /pstore_crash=console-ramoops-0/);
});

test('backend gpu_info emits dtbo_present and power_sample emits TEMP_CPU_MC', (t) => {
  const f = fixture(t);
  f.write('/dev/block/by-name/vendor_boot_a', 'vb');
  f.write('/dev/block/by-name/dtbo_a', 'dtbo');
  f.write('/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies', '1100000000 700000000\n');
  f.write('/sys/class/powercap/qpt:0:0/name', 'cpu-m\n');
  f.write('/sys/class/powercap/qpt:0:0/energy_uj', '1000000\n');
  f.write('/sys/class/thermal/thermal_zone0/type', 'cpu-0-0\n');
  f.write('/sys/class/thermal/thermal_zone0/temp', '42500\n');

  const gpuInfo = f.backend('gpu_info', '0');
  assert.equal(gpuInfo.status, 0, gpuInfo.stderr);
  assert.match(gpuInfo.stdout, /dtbo_present=1/);

  const sample = f.backend('power_sample');
  assert.equal(sample.status, 0, sample.stderr);
  assert.match(sample.stdout, /QPT_RAIL=cpu-m:1000000/);
  assert.match(sample.stdout, /TEMP_CPU_MC=42500/);
});

test('WebUI renders SVG sparkline gaps and exposes revertBootSetBtn on pending reboot', async () => {
  const attrs = { cpu: null, gpu: null };
  const makeNode = (id) => ({
    textContent: '',
    hidden: false,
    classList: { toggle() {} },
    setAttribute(k, v) {
      if (id === 'qptCpuPath' && k === 'd') attrs.cpu = v;
      if (id === 'qptGpuPath' && k === 'd') attrs.gpu = v;
    },
  });
  const nodes = new Map([['refreshBtn', makeNode('refreshBtn')], ['modalBackdrop', makeNode('modalBackdrop')]]);
  nodes.set('mainContent', {
    set innerHTML(html) {
      for (const m of html.matchAll(/\bid="([^"]+)"/g)) nodes.set(m[1], makeNode(m[1]));
    },
  });
  const document = { getElementById: (id) => nodes.get(id), querySelectorAll: () => [], addEventListener() {} };
  const window = { VoltSetCore: C, addEventListener() {} };
  vm.runInNewContext(app.replace('  refresh();\n})();', [
    '  window.testPage = { state, render, updateQptDisplay };',
    '})();',
  ].join('\n')), { document, window, setTimeout, clearTimeout, setInterval, clearInterval, performance });

  const page = window.testPage;
  page.state.tab = 'power';
  page.state.snapshot = { bootCpussIndex: 3, systemProbe: { qptRails: ['cpu-m', 'gpu'] } };
  page.state.qptIntervals = [
    { cpuMidMw: 300, cpuLargeMw: 500, cpuTotalMw: 800, gpuMw: 100, dtMs: 500 },
    { cpuMidMw: 400, cpuLargeMw: 600, cpuTotalMw: 1000, gpuMw: 200, cpuTempC: 42.5, dtMs: 500 },
  ];
  page.render();
  page.updateQptDisplay();
  assert.equal(nodes.get('qptSparklineWrap').hidden, false);
  assert.match(nodes.get('qptSparklinePeak').textContent, /1000 mW/);
  assert.ok(attrs.cpu && attrs.cpu.includes(' '));
  assert.ok(attrs.gpu && attrs.gpu.includes(' '));
  page.state.qptIntervals.splice(1, 0, { cpuTotalMw: null, gpuMw: 150 });
  page.updateQptDisplay();
  assert.match(attrs.cpu, /^M[^L]*M/);
  assert.match(attrs.gpu, /^M.*L.*L/);

  // Pending reboot banner renders revertBootSetBtn and targets running bootCpussIndex (3).
  page.state.tab = 'sets';
  page.state.snapshot = {
    pendingReboot: true,
    pendingSetIndex: 6,
    bootCpussIndex: 3,
    sdamCpussIndex: 6,
    activeBootSet: { setId: 3 },
    sdamTargetSet: { setId: 6 },
    compatibility: { level: 'SUPPORTED', items: [], passedCount: 8, totalCount: 8, usableUndervoltSetCount: 6, minCxOffsetMv: -64 },
    cdtStatus: { state: 'STOCK', key7Enabled: false, detail: 'stock' },
    bootSet: { state: 'PENDING', runningIndex: 3, targetIndex: 6 },
    pdpCdb: { sets: [], overrideSetId: null },
    pdpCdbError: null,
    baselinePoints: [],
    scmiPoints: [],
    voltageDiffRows: [],
    setEstimates: {},
    systemProbe: {},
    canSelectSet: (id) => id === 3 || id === 1,
    setBlockedReason: () => null,
    expectedDeltaSummary: () => '-24 mV',
    canCaptureStockBaseline: false,
  };
  page.render();
  assert.ok(nodes.get('revertBootSetBtn'));
  assert.equal(typeof nodes.get('revertBootSetBtn').onclick, 'function');
});

test('save_baseline rejects active CDT Key 7 and status survives malformed energy_model flags and parses zero-padded 0x7151', (t) => {
  const f = fixture(t);
  f.write(DATA + '/session/boot', BOOT + '\n');
  f.write(DATA + '/session/boot-cpuss-idx', '1\n');
  const em = '/sys/kernel/debug/energy_model';
  f.write(em + '/cpu0/flags', '0x1\n');
  f.write(em + '/cpu0/ps:0/frequency', '384000\n');
  f.write(em + '/cpu0/ps:0/power', '9144\n');
  f.write(em + '/cpu0/ps:1/frequency', '537600\n');
  f.write(em + '/cpu0/ps:1/power', '12802\n');
  f.write(em + '/cpu4/flags', '0x1z\n'); // malformed flags must not crash set -eu
  f.write(em + '/cpu4/ps:0/frequency', '300000\n');
  f.write(em + '/cpu4/ps:0/power', '100\n');
  f.write(em + '/cpu6/flags', '0x00000001\n');
  f.write(em + '/cpu6/ps:0/frequency', '768000\n');
  f.write(em + '/cpu6/ps:0/power', '30672\n');
  f.write(em + '/cpu6/ps:1/frequency', '883200\n');
  f.write(em + '/cpu6/ps:1/power', '36933\n');
  f.write('/sys/kernel/debug/regmap/0-00/registers', '07150: 00\n07151: E9\n');

  const cdt = Buffer.alloc(1024);
  cdt.write('CDT');
  cdt.writeUInt16LE(18, 14);
  cdt.writeUInt16LE(12, 16);
  cdt[18] = 6; cdt[27] = 1; cdt[28] = 7; cdt[29] = 1;
  f.write(CDT, cdt);
  const blocked = f.backend('save_baseline', BOOT);
  assert.notEqual(blocked.status, 0);
  assert.match(blocked.stderr, /CDT Key 7/);

  cdt[29] = 0;
  f.write(CDT, cdt);
  const ok = f.backend('save_baseline', BOOT);
  assert.equal(ok.status, 0, ok.stderr);
  assert.match(ok.stdout, /^BASELINE_SOURCE=voltset$/m);

  const st = f.backend('status');
  assert.equal(st.status, 0, st.stderr);
  assert.match(st.stdout, /^REG_7151=e9$/m);
  assert.match(st.stdout, /^SCMI_SOURCE=energy_model$/m);

  // save_baseline accepts boot-cpuss-idx=0 when previous-target-idx=1, and rejects when absent or != 1.
  f.write(DATA + '/session/boot-cpuss-idx', '0\n');
  f.write(DATA + '/session/previous-target-idx', '1\n');
  const okZeroAfterSet1 = f.backend('save_baseline', BOOT);
  assert.equal(okZeroAfterSet1.status, 0, okZeroAfterSet1.stderr);
  assert.match(okZeroAfterSet1.stdout, /^BASELINE_SOURCE=voltset$/m);

  f.write(DATA + '/session/previous-target-idx', '6\n');
  const blockedZeroAfterSet6 = f.backend('save_baseline', BOOT);
  assert.notEqual(blockedZeroAfterSet6.status, 0);

  fs.rmSync(f.root + DATA + '/session/previous-target-idx', { force: true });
  const blockedZeroNoPrev = f.backend('save_baseline', BOOT);
  assert.notEqual(blockedZeroNoPrev.status, 0);
});

test('WebUI Sets tab shows mismatch/lock/unavailable banners, index 0 label, and guards stale reboot confirmations', async (t) => {
  const f = fixture(t);
  const golden = await C.buildDeviceSnapshot(fs.readFileSync(new URL('../../shared-fixtures/status-golden.txt', import.meta.url), 'utf8'));
  const snap = C.enrichSnapshotHelpers({
    ...golden,
    bootId: BOOT,
    adjAvailable: false,
    adjError: '无调压节点',
    sdamCpussIndex: 0,
    pdpCdb: { ...golden.pdpCdb, overrideSetId: 4 },
    bootSet: C.computeBootSetStatus({ firstSdamIndex: 0, previousTargetIndex: 6, stagedThisBootIndex: null, firmwareIndex: 4 }),
  });
  let html = '';
  const node = () => ({ textContent: '', classList: { toggle() {}, add() {}, remove() {} } });
  const nodes = new Map(['refreshBtn', 'modalBackdrop', 'modalContent', 'modalCancel', 'modalConfirm'].map((id) => [id, node()]));
  nodes.set('mainContent', {
    set innerHTML(v) {
      html = v;
      for (const m of v.matchAll(/\bid="([^"]+)"/g)) nodes.set(m[1], node());
    },
  });
  const document = { getElementById: (id) => nodes.get(id), querySelectorAll: () => [], addEventListener() {} };
  const window = { VoltSetCore: C, addEventListener() {} };
  vm.runInNewContext(app.replace('  refresh();\n})();', [
    '  window.testPage = { state, render };',
    '})();',
  ].join('\n')), { document, window, setTimeout, clearTimeout, setInterval, clearInterval, performance });
  const page = window.testPage;
  page.state.tab = 'sets';
  page.state.snapshot = snap;
  page.render();
  assert.match(html, /索引 0/);
  assert.match(html, /重启后读回不一致/);
  assert.match(html, /固件 pdp_cdb 已强制锁定 Set 4/);
  assert.match(html, /未检测到 qcom_voltage_adj 内核接口/);

  // Stale reboot modal confirmation must not execute backend reboot.
  const calls = [];
  window.ksu = { exec(cmd, _opts, cb) { calls.push(cmd); window[cb](0, '', ''); } };
  const pendingSnap = C.enrichSnapshotHelpers({
    ...golden,
    bootId: BOOT,
    sdamCpussIndex: 6,
    sdamGlobalIndex: 1,
    bootSet: C.computeBootSetStatus({ firstSdamIndex: 3, previousTargetIndex: 3, stagedThisBootIndex: 6, firmwareIndex: null }),
  });
  page.state.snapshot = pendingSnap;
  page.render();
  nodes.get('rebootBtn').onclick();
  const staleConfirm = nodes.get('modalConfirm').onclick;
  page.state.snapshot = snap;
  await staleConfirm();
  assert.equal(calls.length, 0);
});

test('nvmem accepts cleared 0x7151 nibbles on SM8850 and auto_restore --recheck recovers late SDAM resets safely', (t) => {
  const f = fixture(t);
  const nvmem = '/sys/devices/0-00/sdam@7100/sdam2/nvmem';
  const readByte = mockSdam(f);
  const writeByte = (val) => {
    const buf = Buffer.alloc(128);
    buf[81] = val;
    f.write(nvmem, buf);
  };

  // Valid cleared/unset nibbles matching qcom_voltage_adj.ko (0x00, 0x09, 0x88, 0x89).
  for (const [val, expCpu, expGlob] of [[0x00, 0, 0], [0x09, 0, 1], [0x88, 0, 0], [0x89, 0, 1]]) {
    writeByte(val);
    const q = f.backend('quick_status');
    assert.equal(q.status, 0, q.stderr);
    assert.match(q.stdout, /^ADJ_AVAILABLE=1$/m, `0x${val.toString(16)}`);
    assert.match(q.stdout, new RegExp(`^SDAM_CPUSS_IDX=${expCpu}$`, 'm'));
    assert.match(q.stdout, new RegExp(`^SDAM_GLOBAL_IDX=${expGlob}$`, 'm'));
  }

  // Invalid nibble values without valid bit must still be rejected.
  for (const val of [0x55, 0x01, 0x61, 0x19]) {
    writeByte(val);
    const q = f.backend('quick_status');
    assert.equal(q.status, 0, q.stderr);
    assert.match(q.stdout, /^ADJ_AVAILABLE=0$/m, `0x${val.toString(16)} must be rejected`);
  }

  // 0x00 must be rejected when neither SM8850 nor pdp_cdb/vadj matches.
  writeByte(0x00);
  f.stub('getprop', 'case "$1" in ro.boot.slot_suffix) echo _a ;; ro.soc.model) echo SM8750 ;; esac');
  const nonSm8850 = f.backend('quick_status');
  assert.match(nonSm8850.stdout, /^ADJ_AVAILABLE=0$/m);

  // Restore SM8850 getprop stub for auto_restore --recheck test.
  f.stub('getprop', [
    'case "$1" in',
    '  ro.boot.slot_suffix) echo _a ;;',
    '  ro.soc.model) echo SM8850 ;;',
    '  ro.product.device|ro.product.model|ro.build.version.incremental) echo fixture ;;',
    '  ro.boot.dtb_idx) echo 2 ;;',
    '  ro.boot.bootreason) echo reboot,userrequested ;;',
    '  sys.boot.reason) echo "$BOOT_REASON" ;;',
    'esac',
  ].join('\n'));

  // Arm auto_restore for Set 6, start boot with SDAM already at Set 6 (0xe9).
  writeByte(0xe9);
  const arm = f.backend('set_auto_restore', '1', '6', BOOT, f.fingerprint());
  assert.equal(arm.status, 0, arm.stderr);
  assert.equal(f.backend('auto_restore').status, 0);
  assert.equal(f.status().action, 'skipped_already_target');

  // Recheck while SDAM is still Set 6 -> no-op, preserves previous status.
  assert.equal(f.backend('auto_restore', '--recheck').status, 0);
  assert.equal(f.status().action, 'skipped_already_target');
  assert.equal(readByte(), 0xe9);

  // Simulate late HyperOS service clearing SDAM2 to 0x09 (CPUSS=0, Global=1).
  writeByte(0x09);
  const rec = f.backend('auto_restore', '--recheck');
  assert.equal(rec.status, 0, rec.stderr);
  assert.equal(readByte(), 0xe9);
  assert.equal(f.status().action, 'rechecked_written');

  // Circuit-breaker status (skipped_cdt) must NEVER be bypassed by --recheck.
  f.write(STATUS, `boot_id=${BOOT}\ntime=2026-12-01 00:00:00\naction=skipped_cdt\ntarget_set=6\nobserved_set=\ndetail=cdt\n`);
  writeByte(0x09);
  assert.equal(f.backend('auto_restore', '--recheck').status, 0);
  assert.equal(readByte(), 0x09);
  assert.equal(f.status().action, 'skipped_cdt');

  // read_auto_restore recognizes Magisk/APatch service.sh even when boot-completed.sh is absent.
  fs.unlinkSync(f.at('/data/adb/modules/voltset/boot-completed.sh'));
  f.write('/data/adb/modules/voltset/service.sh', '#!/system/bin/sh\n');
  const ar = f.backend('read_auto_restore');
  assert.equal(ar.status, 0, ar.stderr);
  assert.match(ar.stdout, /^KSU_MODULE_INSTALLED=1$/m);
});

test('WebUI shows SCMI-verified boot Set and one-tap re-arm when SDAM2 is reset after boot', async (t) => {
  const f = fixture(t);
  const readByte = mockSdam(f);
  const golden = await C.buildDeviceSnapshot(fs.readFileSync(new URL('../../shared-fixtures/status-golden.txt', import.meta.url), 'utf8'));
  const snap = C.enrichSnapshotHelpers({
    ...golden,
    bootId: BOOT,
    sdamCpussIndex: 2,
    sdamGlobalIndex: 1,
    bootSet: C.computeBootSetStatus({
      firstSdamIndex: 2,
      previousTargetIndex: 6,
      stagedThisBootIndex: null,
      firmwareIndex: null,
      scmiInferredIndex: 6,
    }),
  });
  let html = '';
  const node = () => ({ textContent: '', classList: { toggle() {}, add() {}, remove() {} } });
  const nodes = new Map(['refreshBtn', 'modalBackdrop', 'modalContent', 'modalCancel', 'modalConfirm'].map((id) => [id, node()]));
  nodes.set('mainContent', {
    set innerHTML(v) {
      html = v;
      for (const m of v.matchAll(/\bid="([^"]+)"/g)) nodes.set(m[1], node());
    },
  });
  const document = { getElementById: (id) => nodes.get(id), querySelectorAll: () => [], addEventListener() {} };
  const window = { VoltSetCore: C, addEventListener() {} };
  vm.runInNewContext(app.replace('  refresh();\n})();', [
    '  window.testPage = { state, render };',
    '})();',
  ].join('\n')), { document, window, setTimeout, clearTimeout, setInterval, clearInterval, performance });
  const page = window.testPage;
  page.state.tab = 'sets';
  page.state.snapshot = snap;
  page.render();

  assert.match(html, /SCMI 实测确认/);
  assert.match(html, /Set 6 降压已生效，但 SDAM2 已被重置/);
  assert.ok(nodes.get('rearmBootSetBtn'));
  assert.equal(nodes.get('rebootBtn'), undefined);

  // Clicking one-tap re-arm opens confirmation modal and writes Set 6 without triggering a pending reboot.
  window.ksu = {
    exec(command, _opts, cb) {
      const result = f.run(['-c', f.translate(command)]);
      window[cb](result.status, result.stdout, result.stderr);
    },
  };
  // Align pdp_cdb fingerprint in fixture with golden snapshot so set_override succeeds.
  f.write(PDP_CDB, Buffer.from(golden.pdpCdb ? 'fixture' : ''));
  page.state.snapshot = C.enrichSnapshotHelpers({ ...snap, pdpCdbSha256: f.fingerprint() });
  page.render();
  nodes.get('rearmBootSetBtn').onclick();
  await nodes.get('modalConfirm').onclick();
  assert.equal(page.state.error, null);
  assert.equal(readByte(), 0xe9);
  assert.equal(page.state.snapshot.sdamCpussIndex, 6);
  assert.equal(page.state.snapshot.sdamResetAfterBoot, false);
  assert.equal(page.state.snapshot.pendingReboot, false);
  assert.match(html, /SCMI 实测 Set 6 已生效 · SDAM2 已补写保持 Set 6/);

  // An ambiguous SCMI readout is shown independently of the SDAM estimate
  // and must not create a re-arm button or an artificial pending reboot.
  const ambiguous = (firstSdamIndex, stagedThisBootIndex, sdamCpussIndex) => C.enrichSnapshotHelpers({
    ...golden,
    bootId: BOOT,
    sdamCpussIndex,
    bootSet: C.computeBootSetStatus({
      firstSdamIndex, previousTargetIndex: 5, stagedThisBootIndex,
      scmiAmbiguousAcrossDriftModels: true,
    }),
  });
  for (const firstSdam of [0, 5]) {
    page.state.snapshot = ambiguous(firstSdam, null, firstSdam);
    page.render();
    assert.match(html, /SCMI 曲线无法唯一确认开机档位/);
    assert.doesNotMatch(html, /SCMI 实测确认|id="rearmBootSetBtn"|id="rebootBtn"/);
    if (firstSdam === 5) assert.match(html, /由本次开机首次 SDAM 读回推定/);
  }
  page.state.snapshot = ambiguous(0, 6, 6);
  page.render();
  assert.match(html, /SCMI 曲线无法唯一确认开机档位/);
  assert.match(html, /已设定下次开机为 Set 6/);
  assert.match(html, /id="rebootBtn"/);

});

test('backend cpr_rails installs vsetcpr helper and passes xbl, qfprom, xbl_config, and soc_rev', (t) => {
  const f = fixture(t);
  f.write('/dev/block/by-name/xbl_a', 'xbl-bytes');
  f.write('/dev/block/by-name/xbl_config_a', 'xcfg-bytes');
  f.write('/sys/bus/nvmem/devices/qfprom0/nvmem', Buffer.alloc(16));
  f.write('/sys/devices/soc0/revision', '2.0\n');
  f.write('/data/adb/modules/voltset/backend/bin/vsetcpr', [
    '#!/bin/sh',
    'echo "ARGS:$*"',
    'echo "CPR_OK version=2 engine=v253 chip_ver=0x20000 cpr_rev=1 hash=ABC cpr_bin_entries=1 qfprom_regions=1 elapsed_us=10"',
    'echo "RAIL id=0x103 name=GFX func=4 aging=1 step_uv=4000 modes=1"',
    'echo "MODE id=0x103 idx=0 corner=3 vlvl=50 stock_hi=500 stock_lo=476 key7_hi=488 key7_lo=464 slt_uv=-10000"',
    'echo "CPR_END elapsed_us=12"',
  ].join('\n'), 0o755);

  const res = f.backend('cpr_rails');
  assert.equal(res.status, 0, res.stderr);
  assert.match(res.stdout, /^SLOT=_a$/m);
  assert.match(res.stdout, /^SOC_MODEL=SM8850$/m);
  assert.match(res.stdout, /^SOC_REV=2\.0$/m);
  assert.match(res.stdout, /^CDT_KEY7=off$/m);
  assert.match(res.stdout, /ARGS:.*xbl_a .*\/sys\/bus\/nvmem\/devices .*xbl_config_a 2\.0/);
  const parsed = C.parseCprRails(res.stdout);
  assert.equal(parsed.rails[0].levels[0].key7LoMv, 464);
});

test('backend read_power_records and read_auto_restore share flock -s concurrently without lock contention', async (t) => {
  const f = fixture(t);
  const validCsv = '3,3,32,500,700,1200,150,0,1700000000000,1900,2600,432\n';
  const b64Valid = Buffer.from(validCsv, 'utf8').toString('base64');
  const writeOk = f.backend('write_power_records', b64Valid);
  assert.equal(writeOk.status, 0, writeOk.stderr);
  f.write(CONF, 'ENABLED=1\nTARGET_SET=6\n');
  f.write(STATUS, 'action=refreshed\ntarget_set=6\n');

  const lockPath = f.at(DATA + '/lock');
  const bundle = f.at('/data/adb/modules/voltset/backend');
  const script = bundle + '/voltset.sh';
  // Enforce Android Toybox flock flags (no -w timeout support).
  const realFlock = '/usr/bin/flock';
  f.stub(
    'flock',
    [
      'for arg in "$@"; do',
      '  case "$arg" in',
      '    -w|--timeout*) echo "flock: Unknown option" >&2; exit 1 ;;',
      '  esac',
      'done',
      `exec ${fs.existsSync(realFlock) ? realFlock : '/bin/flock'} "$@"`,
    ].join('\n'),
  );
  const env = { ...process.env, PATH: f.at('/bin') + ':' + process.env.PATH };

  const holder = execFile(
    '/bin/sh',
    ['-c', 'exec 9>"$1"; flock -s 9; echo LOCKED; sleep 2', 'sh', lockPath],
    { env },
  );
  await new Promise((resolve, reject) => {
    holder.once('error', reject);
    holder.stdout.once('data', () => resolve());
  });

  const runAsync = (action) => new Promise((resolve) => {
    execFile('/bin/sh', [script, bundle, action], { env, encoding: 'utf8' }, (err, stdout, stderr) => {
      resolve({ status: err ? (err.code ?? 1) : 0, stdout, stderr });
    });
  });

  try {
    const results = await Promise.all([
      runAsync('read_power_records'),
      runAsync('read_auto_restore'),
      runAsync('read_power_records'),
      runAsync('read_auto_restore'),
    ]);
    for (const r of results) {
      assert.equal(r.status, 0, r.stderr);
    }
    assert.match(results[0].stdout, /3,3,32,500,700,1200,150,0,1700000000000,1900,2600,432/);
    assert.match(results[1].stdout, /target_set=6/);

    // Exclusive write commands must still reject when a shared lock is held.
    const blockedWrite = f.backend('write_power_records', b64Valid);
    assert.notEqual(blockedWrite.status, 0);
    assert.match(blockedWrite.stderr, /另一项 Root 操作正在进行/);
  } finally {
    holder.kill();
  }
});

test('WebUI persistSavedPowerRecords routes through write_power_records and shows toast on error', async () => {
  const storage = new Map();
  const localStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
  };
  const toastNode = { textContent: '', classList: { toggle() {}, add() {}, remove() {} } };
  const node = () => ({ textContent: '', classList: { toggle() {}, add() {}, remove() {} } });
  const nodes = new Map([
    ['toast', toastNode],
    ['refreshBtn', node()],
    ['modalBackdrop', node()],
    ['modalContent', node()],
    ['modalCancel', node()],
    ['modalConfirm', node()],
    ['mainContent', { set innerHTML(_) {} }],
  ]);
  const document = { getElementById: (id) => nodes.get(id), querySelectorAll: () => [], addEventListener() {} };
  const calls = [];
  let nextErrno = 0;
  let nextStderr = '';
  const window = {
    VoltSetCore: C,
    addEventListener() {},
    ksu: {
      exec(cmd, _opts, cb) {
        calls.push(cmd);
        window[cb](nextErrno, '', nextStderr);
      },
    },
  };
  const errors = [];
  const mockConsole = { error: (...args) => errors.push(args.join(' ')) };

  vm.runInNewContext(app.replace('  refresh();\n})();', [
    '  window.testPage = { state, persistSavedPowerRecords };',
    '})();',
  ].join('\n')), {
    document,
    window,
    localStorage,
    btoa,
    console: mockConsole,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    performance,
  });

  const sample = {
    3: {
      setId: 3,
      sampleCount: 32,
      avgCpu0Mw: 500,
      avgCpu1Mw: 700,
      avgCpuTotalMw: 1200,
      avgGpuMw: 150,
      avgCpu0Khz: 1900,
      avgCpu1Khz: 2600,
      avgTempC: 43.2,
      key7Enabled: false,
      recordedAtMs: 1700000000000,
    },
  };

  const ok = await window.testPage.persistSavedPowerRecords(sample);
  assert.equal(ok, true);
  assert.equal(calls.length, 1);
  assert.match(calls[0], /voltset\.sh.*'write_power_records'/);
  assert.doesNotMatch(calls[0], /base64 -d >/);

  nextErrno = 1;
  nextStderr = '写入锁冲突';
  const failed = await window.testPage.persistSavedPowerRecords(sample);
  assert.equal(failed, false);
  assert.equal(errors.length, 1);
  assert.match(toastNode.textContent, /保存功耗记录失败/);
});

test('module.prop updateJson matches update.json and version.properties', () => {
  const prop = fs.readFileSync(new URL('../module.prop', import.meta.url), 'utf8');
  assert.match(prop, /^updateJson=https:\/\/raw\.githubusercontent\.com\/rfj53005-gif\/VoltSet\/main\/update\.json$/m);

  const verProps = fs.readFileSync(new URL('../../version.properties', import.meta.url), 'utf8');
  const versionName = verProps.match(/^versionName=(.+)$/m)?.[1]?.trim();
  const versionCode = Number(verProps.match(/^versionCode=(\d+)$/m)?.[1]);
  const updateJson = JSON.parse(fs.readFileSync(new URL('../../update.json', import.meta.url), 'utf8'));
  assert.equal(updateJson.version, `v${versionName}`);
  assert.equal(updateJson.versionCode, versionCode);
  assert.equal(C.isTrustedReleaseUrl(updateJson.zipUrl), true);
  assert.match(updateJson.changelog, /^https:\/\/raw\.githubusercontent\.com\/rfj53005-gif\/VoltSet\//);
});

test('WebUI update check respects autoCheck toggle, renders banner, and persists dismiss state', async () => {
  const runWebUi = async (initialStorage, mockFetch) => {
    const storage = new Map(Object.entries(initialStorage));
    const localStorage = {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v)),
    };
    const toastNode = { textContent: '', classList: { toggle() {}, add() {}, remove() {} } };
    const mainNode = { innerHTML: '' };
    const modalNode = { innerHTML: '' };
    const node = () => ({ textContent: '', classList: { toggle() {}, add() {}, remove() {} } });
    const nodes = new Map([
      ['toast', toastNode],
      ['refreshBtn', node()],
      ['modalBackdrop', node()],
      ['modalContent', modalNode],
      ['modalCancel', node()],
      ['modalConfirm', node()],
      ['mainContent', mainNode],
    ]);
    const document = { getElementById: (id) => nodes.get(id), querySelectorAll: () => [], addEventListener() {} };
    const window = { VoltSetCore: C, addEventListener() {}, ksu: { exec(_c, _o, cb) { window[cb](0, '', ''); } } };
    const patchedApp = app
      .replaceAll('__VOLTSET_VERSION__', 'v0.6.12')
      .replace('  refresh();\n})();', '  window.testPage = { state, checkForUpdates, render, saveUpdatePrefs };\n})();');
    vm.runInNewContext(patchedApp, {
      document,
      window,
      localStorage,
      fetch: mockFetch,
      btoa,
      console,
      setTimeout,
      clearTimeout,
      setInterval,
      clearInterval,
      performance,
    });
    return { page: window.testPage, storage, mainNode, modalNode, toastNode };
  };

  let fetchCalls = 0;
  const fakeRelease = JSON.stringify({
    tag_name: 'v0.6.13',
    name: 'VoltSet v0.6.13',
    draft: false,
    prerelease: false,
    html_url: 'https://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13',
    body: 'Update notes',
    assets: [
      {
        name: 'VoltSet-KSU-v0.6.13.zip',
        browser_download_url: 'https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-KSU-v0.6.13.zip',
        size: 1000,
      },
    ],
  });
  const mockFetch = async () => {
    fetchCalls++;
    return { ok: true, status: 200, text: async () => fakeRelease };
  };

  // Disabled autoCheck must send zero fetch calls on startup.
  const disabled = await runWebUi(
    { voltset_ksu_update_prefs_v1: JSON.stringify({ autoCheck: false, lastCheckedMs: null, dismissedTag: null }) },
    mockFetch,
  );
  assert.equal(fetchCalls, 0);

  // Manual check detects v0.6.13, opens modal, and renders banner once snapshot exists.
  disabled.page.state.snapshot = {
    socModel: 'SM8850',
    deviceModel: 'test',
    kernelRelease: '6.12',
    pageSizeBytes: 4096,
    systemProbe: null,
    compatibility: { level: 'COMPATIBLE', headline: 'ok', subheadline: '', passedCount: 1, totalCount: 1, items: [] },
  };
  disabled.page.state.tab = 'compat';
  await disabled.page.checkForUpdates(true);
  assert.equal(fetchCalls, 1);
  assert.equal(disabled.page.state.update.info.tagName, 'v0.6.13');
  assert.match(disabled.modalNode.innerHTML, /发现新版本 v0\.6\.13/);
  assert.match(disabled.mainNode.innerHTML, /发现新版本 v0\.6\.13/);
  assert.match(disabled.mainNode.innerHTML, /版本与更新（GitHub）/);

  // Dismissing tag suppresses banner.
  disabled.page.state.update.dismissedTag = 'v0.6.13';
  disabled.page.saveUpdatePrefs();
  disabled.page.render();
  assert.doesNotMatch(disabled.mainNode.innerHTML, /id="dismissUpdateBtn"/);
  assert.match(disabled.storage.get('voltset_ksu_update_prefs_v1'), /"dismissedTag":"v0\.6\.13"/);
});
