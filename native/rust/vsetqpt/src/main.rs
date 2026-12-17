// SPDX-License-Identifier: Apache-2.0

use std::ffi::{c_char, c_int, c_ulong, CString, OsString};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::sync::atomic::{AtomicBool, Ordering};

const MAX_CPU_CORES: usize = 8;
const ALL_CORES: u32 = (1u32 << MAX_CPU_CORES) - 1;
const SM8850_MID_CORES: u32 = 0x3f;
const SM8850_LARGE_CORES: u32 = 0xc0;
const MAX_THERMAL_ZONES: usize = 16;
const SECOND_NS: u64 = 1_000_000_000;
const LEASE_NS: u64 = 15 * SECOND_NS;
const PMH0110_REVID_TYPE: u8 = 0x51;
const PMH0110_REVID_SUBTYPE: u8 = 0x61;
const PMH0110_SMPS_CTRL_TYPE: u8 = 0x1c;
const PMH0110_SMPS_CTRL_SUBTYPE: u8 = 0x19;
const PMIC_MIN_VALID_MV: u16 = 300;
const PMIC_MAX_VALID_MV: u16 = 1500;

const CLOCK_BOOTTIME: c_int = 7;
const POLLIN: i16 = 1;
const STDIN_FILENO: c_int = 0;
const R_OK: c_int = 4;
const LOCK_EX: c_int = 2;
const LOCK_NB: c_int = 4;
const SIGHUP: c_int = 1;
const SIGINT: c_int = 2;
const SIGPIPE: c_int = 13;
const SIGTERM: c_int = 15;

#[cfg(any(target_arch = "aarch64", target_arch = "arm"))]
const O_NOFOLLOW: c_int = 0o100_000;
#[cfg(not(any(target_arch = "aarch64", target_arch = "arm")))]
const O_NOFOLLOW: c_int = 0o400_000;

#[repr(C)]
struct Timespec {
    tv_sec: i64,
    tv_nsec: i64,
}

#[repr(C)]
struct PollFd {
    fd: c_int,
    events: i16,
    revents: i16,
}

extern "C" {
    fn clock_gettime(clk_id: c_int, tp: *mut Timespec) -> c_int;
    fn poll(fds: *mut PollFd, nfds: c_ulong, timeout: c_int) -> c_int;
    fn flock(fd: c_int, operation: c_int) -> c_int;
    fn access(pathname: *const c_char, mode: c_int) -> c_int;
    fn signal(signum: c_int, handler: extern "C" fn(c_int)) -> usize;
}

static STOPPING: AtomicBool = AtomicBool::new(false);

extern "C" fn stop_monitor(_signum: c_int) {
    STOPPING.store(true, Ordering::Relaxed);
}

#[derive(Clone, Debug)]
struct SysPaths {
    sysfs_root: PathBuf,
    proc_mounts: PathBuf,
    proc_stat: PathBuf,
    default_debugfs: PathBuf,
    pmic_volt_env_override: Option<Option<String>>,
}

impl Default for SysPaths {
    fn default() -> Self {
        Self {
            sysfs_root: PathBuf::from("/sys"),
            proc_mounts: PathBuf::from("/proc/mounts"),
            proc_stat: PathBuf::from("/proc/stat"),
            default_debugfs: PathBuf::from("/sys/kernel/debug"),
            pmic_volt_env_override: None,
        }
    }
}

impl SysPaths {
    fn power_monitor_dir(&self) -> PathBuf {
        self.sysfs_root.join("class/powercap")
    }

    fn power_monitor_enabled(&self) -> PathBuf {
        self.sysfs_root.join("class/powercap/qpt/enabled")
    }

    fn cpufreq_dir(&self) -> PathBuf {
        self.sysfs_root.join("devices/system/cpu/cpufreq")
    }

    fn gpu_clock(&self) -> PathBuf {
        self.sysfs_root.join("class/kgsl/kgsl-3d0/gpuclk")
    }

    fn thermal_dir(&self) -> PathBuf {
        self.sysfs_root.join("class/thermal")
    }

    fn soc_machine(&self) -> PathBuf {
        self.sysfs_root.join("devices/soc0/machine")
    }

    fn soc_id(&self) -> PathBuf {
        self.sysfs_root.join("devices/soc0/soc_id")
    }

    fn cpu_online(&self) -> PathBuf {
        self.sysfs_root.join("devices/system/cpu/online")
    }

    fn cpu_dir(&self) -> PathBuf {
        self.sysfs_root.join("devices/system/cpu")
    }
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
struct CpuCoreJiffies {
    busy: u64,
    total: u64,
    valid: bool,
}

#[derive(Clone, Debug)]
struct Rail {
    directory: PathBuf,
    name: String,
}

#[derive(Clone, Default, Debug)]
struct PmicDev {
    addr_path: PathBuf,
    count_path: PathBuf,
    data_path: PathBuf,
    ready: bool,
}

#[derive(Clone, Copy, Debug)]
struct PmicRailDef {
    key: &'static str,
    dev_index: usize,
    base_addr: u16,
}

const PMIC_05: usize = 0;
const PMIC_06: usize = 1;
const PMIC_08: usize = 2;
const PMIC_DEV_COUNT: usize = 3;

const RAIL_APC0: usize = 0;
const RAIL_APC1: usize = 1;
const RAIL_AMX0: usize = 2;
const RAIL_AMX1: usize = 3;
const RAIL_GFX: usize = 4;
const RAIL_CX: usize = 5;
const RAIL_MX: usize = 6;
const PMIC_RAIL_COUNT: usize = 7;

const PMIC_DEV_IDS: [&str; PMIC_DEV_COUNT] = ["0-05", "0-06", "0-08"];

const PMIC_RAIL_DEFS: [PmicRailDef; PMIC_RAIL_COUNT] = [
    PmicRailDef {
        key: "VOLT_APC0_MV",
        dev_index: PMIC_06,
        base_addr: 0xb600,
    },
    PmicRailDef {
        key: "VOLT_APC1_MV",
        dev_index: PMIC_08,
        base_addr: 0x9e00,
    },
    PmicRailDef {
        key: "VOLT_AMX0_MV",
        dev_index: PMIC_08,
        base_addr: 0xb000,
    },
    PmicRailDef {
        key: "VOLT_AMX1_MV",
        dev_index: PMIC_08,
        base_addr: 0xb300,
    },
    PmicRailDef {
        key: "VOLT_GFX_MV",
        dev_index: PMIC_05,
        base_addr: 0x9b00,
    },
    PmicRailDef {
        key: "VOLT_CX_MV",
        dev_index: PMIC_06,
        base_addr: 0xa700,
    },
    PmicRailDef {
        key: "VOLT_MX_MV",
        dev_index: PMIC_08,
        base_addr: 0xb600,
    },
];

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
struct PmicReading {
    ok: bool,
    valid_mv: u16,
    set_mv: u16,
}

#[derive(Clone, Debug)]
struct PmicContext {
    devs: [PmicDev; PMIC_DEV_COUNT],
    rail_ready: [bool; PMIC_RAIL_COUNT],
    any_ready: bool,
}

impl Default for PmicContext {
    fn default() -> Self {
        Self {
            devs: std::array::from_fn(|_| PmicDev::default()),
            rail_ready: [false; PMIC_RAIL_COUNT],
            any_ready: false,
        }
    }
}

struct Lease {
    path: Option<PathBuf>,
    modified: (i64, i64),
    refreshed_ns: u64,
}

impl Lease {
    fn new(path: Option<PathBuf>) -> Self {
        Self {
            path,
            modified: (0, 0),
            refreshed_ns: 0,
        }
    }

    fn is_live(&mut self, now_ns: u64) -> bool {
        let Some(ref path) = self.path else {
            return true;
        };
        let Ok(meta) = fs::metadata(path) else {
            return false;
        };
        if !meta.is_file() {
            return false;
        }
        let mtime = (meta.mtime(), meta.mtime_nsec());
        if self.refreshed_ns == 0 || self.modified != mtime {
            self.refreshed_ns = now_ns;
            self.modified = mtime;
        }
        now_ns.saturating_sub(self.refreshed_ns) < LEASE_NS
    }
}

fn sample_time() -> u64 {
    let mut ts = Timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    unsafe {
        clock_gettime(CLOCK_BOOTTIME, &mut ts);
    }
    (ts.tv_sec as u64)
        .saturating_mul(SECOND_NS)
        .saturating_add(ts.tv_nsec as u64)
}

fn is_readable(path: &Path) -> bool {
    let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    unsafe { access(cpath.as_ptr(), R_OK) == 0 }
}

fn read_text(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    let mut buf = [0u8; 512];
    let n = file.read(&mut buf)?;
    if n == 0 {
        return Err(io::Error::from_raw_os_error(5)); // EIO
    }
    let mut end = n;
    while end > 0 && buf[end - 1].is_ascii_whitespace() {
        end -= 1;
    }
    Ok(String::from_utf8_lossy(&buf[..end]).into_owned())
}

fn read_number_result(path: &Path) -> io::Result<u64> {
    let text = read_text(path)?;
    let bytes = text.as_bytes();
    if bytes.is_empty() || !bytes[0].is_ascii_digit() {
        return Err(io::Error::from_raw_os_error(22)); // EINVAL
    }
    text.parse::<u64>()
        .map_err(|_| io::Error::from_raw_os_error(22))
}

fn read_number(path: &Path) -> Option<u64> {
    read_number_result(path).ok()
}

fn read_attribute(dir: &Path, name: &str) -> Option<u64> {
    read_number(&dir.join(name))
}

fn set_enabled(paths: &SysPaths, text: &[u8]) -> bool {
    let Ok(mut file) = OpenOptions::new()
        .write(true)
        .open(paths.power_monitor_enabled())
    else {
        return false;
    };
    file.write(text).map(|n| n == text.len()).unwrap_or(false)
}

fn wait_until(deadline: u64, watch_stdin: bool) -> bool {
    if STOPPING.load(Ordering::Relaxed) {
        return false;
    }
    let now = sample_time();
    let timeout_ms = if deadline > now {
        ((deadline - now + 999_999) / 1_000_000).min(c_int::MAX as u64) as c_int
    } else {
        0
    };
    let mut pfd = PollFd {
        fd: STDIN_FILENO,
        events: POLLIN,
        revents: 0,
    };
    let rc = unsafe { poll(&mut pfd, if watch_stdin { 1 } else { 0 }, timeout_ms) };
    !STOPPING.load(Ordering::Relaxed) && rc == 0
}

fn sorted_matching_entries<F>(dir: &Path, predicate: F) -> Vec<PathBuf>
where
    F: Fn(&str) -> bool,
{
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        if let Some(s) = name.to_str() {
            if predicate(s) {
                out.push(entry.path());
            }
        }
    }
    out.sort();
    out
}

fn is_valid_rail_name(name: &str) -> bool {
    !name.is_empty()
        && !name.starts_with("debug-")
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

fn load_rails(paths: &SysPaths) -> Vec<Rail> {
    let dirs = sorted_matching_entries(&paths.power_monitor_dir(), |name| {
        name.strip_prefix("qpt:0:")
            .and_then(|rest| rest.as_bytes().first())
            .is_some_and(|b| b.is_ascii_digit())
    });
    let mut rails = Vec::new();
    for dir in dirs {
        let Ok(name) = read_text(&dir.join("name")) else {
            continue;
        };
        if !is_valid_rail_name(&name) {
            continue;
        }
        rails.push(Rail {
            directory: dir,
            name,
        });
    }
    rails
}

fn parse_policy_num(policy_path: &Path) -> u64 {
    let Some(base) = policy_path.file_name().and_then(|s| s.to_str()) else {
        return u64::MAX;
    };
    let Some(rest) = base.strip_prefix("policy") else {
        return u64::MAX;
    };
    if !rest.as_bytes().first().is_some_and(|b| b.is_ascii_digit()) {
        return u64::MAX;
    }
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse::<u64>().unwrap_or(u64::MAX)
}

fn starts_with_ci(s: &str, prefix: &str) -> bool {
    s.len() >= prefix.len() && s.as_bytes()[..prefix.len()].eq_ignore_ascii_case(prefix.as_bytes())
}

fn is_sm8850_machine(paths: &SysPaths) -> bool {
    let Ok(machine) = read_text(&paths.soc_machine()) else {
        return false;
    };
    starts_with_ci(&machine, "canoe")
        || starts_with_ci(&machine, "kaanapali")
        || starts_with_ci(&machine, "sm8850")
}

/// Kernel cpulists can use ranges (`online`) or space-separated IDs (`related_cpus`).
/// Never use a partial parse to turn a missing bit into an explicit offline state.
fn parse_cpu_list(input: &str) -> Option<u32> {
    let bytes = input.as_bytes();
    let mut i = 0;
    let mut parsed: u32 = 0;
    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    while i < bytes.len() {
        if !bytes[i].is_ascii_digit() {
            return None;
        }
        let start_begin = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        let start: usize = input[start_begin..i].parse().ok()?;
        let mut stop = start;
        if i < bytes.len() && bytes[i] == b'-' {
            i += 1;
            if i >= bytes.len() || !bytes[i].is_ascii_digit() {
                return None;
            }
            let stop_begin = i;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                i += 1;
            }
            stop = input[stop_begin..i].parse().ok()?;
        }
        if stop < start || stop >= MAX_CPU_CORES {
            return None;
        }
        for c in start..=stop {
            parsed |= 1u32 << c;
        }
        let after_num = i;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i < bytes.len() && bytes[i] == b',' {
            i += 1;
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if i >= bytes.len() {
                return None;
            }
        } else if i < bytes.len() && i == after_num {
            return None;
        }
    }
    if parsed == 0 {
        None
    } else {
        Some(parsed)
    }
}

fn policy_cluster(path: &Path, number: u64) -> Option<usize> {
    for attr in ["related_cpus", "affected_cpus"] {
        let Ok(text) = read_text(&path.join(attr)) else {
            continue;
        };
        if text.is_empty() {
            continue;
        }
        let mask = parse_cpu_list(&text)?;
        if (mask & !SM8850_MID_CORES) == 0 {
            return Some(0);
        }
        if (mask & !SM8850_LARGE_CORES) == 0 {
            return Some(1);
        }
        return None;
    }
    match number {
        0 => Some(0),
        6 => Some(1),
        _ => None,
    }
}

fn pick_cpu_policies(paths: &SysPaths) -> (Option<PathBuf>, Option<PathBuf>) {
    let policy_dirs = sorted_matching_entries(&paths.cpufreq_dir(), |name| {
        name.strip_prefix("policy")
            .and_then(|rest| rest.as_bytes().first())
            .is_some_and(|b| b.is_ascii_digit())
    });

    struct PolicyItem {
        path: PathBuf,
        num: u64,
        max: u64,
    }

    let mut items = Vec::new();
    for dir in policy_dirs {
        if items.len() >= 8 {
            break;
        }
        if !is_readable(&dir.join("scaling_cur_freq")) {
            continue;
        }
        let max = read_attribute(&dir, "cpuinfo_max_freq")
            .filter(|&v| v > 0)
            .or_else(|| read_attribute(&dir, "scaling_max_freq"))
            .unwrap_or(0);
        let num = parse_policy_num(&dir);
        items.push(PolicyItem {
            path: dir,
            num,
            max,
        });
    }

    if items.is_empty() {
        return (None, None);
    }

    if items.len() == 1
        || is_sm8850_machine(paths)
        || read_number(&paths.soc_id()) == Some(660)
    {
        let mut matched: [Option<PathBuf>; 2] = [None, None];
        let mut counts = [0u32; 2];
        for item in &items {
            if let Some(cluster) = policy_cluster(&item.path, item.num) {
                matched[cluster] = Some(item.path.clone());
                counts[cluster] += 1;
            }
        }
        let mid = if counts[0] == 1 {
            matched[0].take()
        } else {
            None
        };
        let large = if counts[1] == 1 {
            matched[1].take()
        } else {
            None
        };
        return (mid, large);
    }

    items.sort_by_key(|it| it.num);

    if items.iter().all(|it| it.max > 0) {
        let mut mid: Option<PathBuf> = None;
        let mut large: Option<PathBuf> = None;
        let mut mid_max = 0u64;
        let mut large_max = 0u64;
        for item in &items {
            if item.max > large_max {
                mid = large.take();
                mid_max = large_max;
                large = Some(item.path.clone());
                large_max = item.max;
            } else if item.max > mid_max {
                mid = Some(item.path.clone());
                mid_max = item.max;
            }
        }
        return (mid, large);
    }

    let n = items.len();
    (
        Some(items[n - 2].path.clone()),
        Some(items[n - 1].path.clone()),
    )
}

fn write_text(path: &Path, text: &str) -> bool {
    let Ok(mut file) = OpenOptions::new()
        .write(true)
        .custom_flags(O_NOFOLLOW)
        .open(path)
    else {
        return false;
    };
    file.write(text.as_bytes())
        .map(|n| n == text.len())
        .unwrap_or(false)
}

fn parse_regmap_bytes(buf: &str, nbytes: usize) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(nbytes);
    for line in buf.lines() {
        if out.len() >= nbytes {
            break;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (_, rhs) = trimmed.split_once(':')?;
        let vp = rhs.trim_start_matches([' ', '\t']);
        let vbytes = vp.as_bytes();
        if vbytes.len() < 2 || !vbytes[0].is_ascii_hexdigit() || !vbytes[1].is_ascii_hexdigit() {
            return None;
        }
        let hex_len = vp
            .bytes()
            .take_while(|b| b.is_ascii_hexdigit())
            .count();
        let val = u32::from_str_radix(&vp[..hex_len], 16).ok()?;
        if val > 0xff {
            return None;
        }
        out.push(val as u8);
    }
    if out.len() == nbytes {
        Some(out)
    } else {
        None
    }
}

fn pmic_regmap_read_bytes(dev: &PmicDev, addr: u16, nbytes: usize) -> Option<Vec<u8>> {
    if !dev.ready || nbytes == 0 || nbytes > 8 {
        return None;
    }
    if !write_text(&dev.addr_path, &format!("0x{addr:04x}\n")) {
        return None;
    }
    if !write_text(&dev.count_path, &format!("{nbytes}\n")) {
        return None;
    }
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(O_NOFOLLOW)
        .open(&dev.data_path)
        .ok()?;
    let mut buf = [0u8; 256];
    let n = file.read(&mut buf).ok()?;
    if n == 0 {
        return None;
    }
    let text = String::from_utf8_lossy(&buf[..n]);
    parse_regmap_bytes(&text, nbytes)
}

fn pmic_should_probe(paths: &SysPaths) -> bool {
    let env_val = match &paths.pmic_volt_env_override {
        Some(v) => v.clone(),
        None => std::env::var("VOLTSET_PMIC_VOLT").ok(),
    };
    if let Some(val) = env_val {
        if val == "0" {
            return false;
        }
        if val == "1" {
            return true;
        }
    }
    is_sm8850_machine(paths)
}

fn debugfs_has_pmic_regmaps(root: &Path) -> bool {
    is_readable(&root.join("regmap/0-06/data")) && is_readable(&root.join("regmap/0-08/data"))
}

fn find_debugfs_root(paths: &SysPaths) -> Option<PathBuf> {
    if let Ok(content) = fs::read_to_string(&paths.proc_mounts) {
        for line in content.lines() {
            let mut parts = line.split_whitespace();
            let _dev = parts.next();
            let mp = parts.next();
            let fstype = parts.next();
            if let (Some(mp), Some("debugfs")) = (mp, fstype) {
                let mp_path = PathBuf::from(mp);
                if debugfs_has_pmic_regmaps(&mp_path) {
                    return Some(mp_path);
                }
            }
        }
    }
    if debugfs_has_pmic_regmaps(&paths.default_debugfs) {
        return Some(paths.default_debugfs.clone());
    }
    None
}

fn validate_pmic_mv_window(set_mv: u16, valid_mv: u16) -> bool {
    if !(PMIC_MIN_VALID_MV..=PMIC_MAX_VALID_MV).contains(&set_mv) {
        return false;
    }
    if valid_mv != 0 && !(PMIC_MIN_VALID_MV..=PMIC_MAX_VALID_MV).contains(&valid_mv) {
        return false;
    }
    true
}

fn pmic_read_rail_mv(ctx: &PmicContext, idx: usize) -> PmicReading {
    if idx >= PMIC_RAIL_COUNT || !ctx.rail_ready[idx] {
        return PmicReading::default();
    }
    let def = PMIC_RAIL_DEFS[idx];
    let Some(raw) = pmic_regmap_read_bytes(
        &ctx.devs[def.dev_index],
        def.base_addr.wrapping_add(0x40),
        4,
    ) else {
        return PmicReading::default();
    };
    let set_mv = u16::from_le_bytes([raw[0], raw[1]]);
    let valid_mv = u16::from_le_bytes([raw[2], raw[3]]);
    if !validate_pmic_mv_window(set_mv, valid_mv) {
        return PmicReading::default();
    }
    PmicReading {
        ok: true,
        valid_mv,
        set_mv,
    }
}

fn pmic_init(paths: &SysPaths) -> PmicContext {
    let mut ctx = PmicContext::default();
    if !pmic_should_probe(paths) {
        return ctx;
    }
    let Some(dbg_root) = find_debugfs_root(paths) else {
        return ctx;
    };

    for (i, id) in PMIC_DEV_IDS.iter().enumerate() {
        let base = dbg_root.join("regmap").join(id);
        let name_path = base.join("name");
        let dev = &mut ctx.devs[i];
        dev.addr_path = base.join("address");
        dev.count_path = base.join("count");
        dev.data_path = base.join("data");

        if read_text(&name_path).ok().as_deref() != Some("pmic-spmi") {
            continue;
        }
        if !fs::metadata(&dev.data_path)
            .map(|m| m.is_file())
            .unwrap_or(false)
        {
            continue;
        }
        dev.ready = true;
        let revid = pmic_regmap_read_bytes(dev, 0x0104, 2);
        if revid.as_deref() != Some(&[PMH0110_REVID_TYPE, PMH0110_REVID_SUBTYPE]) {
            dev.ready = false;
        }
    }

    for (i, def) in PMIC_RAIL_DEFS.iter().enumerate() {
        let dev = &ctx.devs[def.dev_index];
        if !dev.ready {
            continue;
        }
        let periph = pmic_regmap_read_bytes(dev, def.base_addr.wrapping_add(0x04), 2);
        if periph.as_deref() != Some(&[PMH0110_SMPS_CTRL_TYPE, PMH0110_SMPS_CTRL_SUBTYPE]) {
            continue;
        }
        ctx.rail_ready[i] = true;
        if !pmic_read_rail_mv(&ctx, i).ok {
            ctx.rail_ready[i] = false;
            continue;
        }
        ctx.any_ready = true;
    }
    ctx
}

fn pmic_cleanup(ctx: &PmicContext) {
    for dev in &ctx.devs {
        if !dev.ready {
            continue;
        }
        let _ = write_text(&dev.addr_path, "0x0\n");
        let _ = write_text(&dev.count_path, "1\n");
    }
}

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
struct CpuStates {
    known: u32,
    online: u32,
}

fn read_online_cpus(paths: &SysPaths) -> CpuStates {
    if let Ok(buf) = read_text(&paths.cpu_online()) {
        if let Some(online) = parse_cpu_list(&buf) {
            return CpuStates {
                known: ALL_CORES,
                online,
            };
        }
    }
    let mut states = CpuStates::default();
    let cpu_dir = paths.cpu_dir();
    for c in 0..MAX_CPU_CORES {
        let p = cpu_dir.join(format!("cpu{c}/online"));
        if let Some(val) = read_number(&p) {
            if val <= 1 {
                states.known |= 1u32 << c;
                if val == 1 {
                    states.online |= 1u32 << c;
                }
            }
        }
    }
    states
}

fn read_proc_stat_cores(paths: &SysPaths) -> [CpuCoreJiffies; MAX_CPU_CORES] {
    let mut out = [CpuCoreJiffies::default(); MAX_CPU_CORES];
    let Ok(content) = fs::read_to_string(&paths.proc_stat) else {
        return out;
    };
    for line in content.lines() {
        let Some(rest) = line.strip_prefix("cpu") else {
            continue;
        };
        if !rest.as_bytes().first().is_some_and(|b| b.is_ascii_digit()) {
            continue;
        }
        let id_len = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
        let Ok(id) = rest[..id_len].parse::<usize>() else {
            continue;
        };
        if id >= MAX_CPU_CORES {
            continue;
        }
        let after_id = &rest[id_len..];
        if !after_id.starts_with([' ', '\t']) {
            continue;
        }
        let mut fields = [0u64; 8];
        let mut count = 0usize;
        for tok in after_id.split_ascii_whitespace() {
            if count >= 8 {
                break;
            }
            let Ok(v) = tok.parse::<u64>() else {
                break;
            };
            fields[count] = v;
            count += 1;
        }
        if count >= 4 {
            let idle_all = fields[3].saturating_add(if count > 4 { fields[4] } else { 0 });
            let busy = fields[0]
                .saturating_add(fields[1])
                .saturating_add(fields[2])
                .saturating_add(if count > 5 { fields[5] } else { 0 })
                .saturating_add(if count > 6 { fields[6] } else { 0 })
                .saturating_add(if count > 7 { fields[7] } else { 0 });
            out[id] = CpuCoreJiffies {
                busy,
                total: busy.saturating_add(idle_all),
                valid: true,
            };
        }
    }
    out
}

fn load_thermal_zones(paths: &SysPaths) -> Vec<PathBuf> {
    let zones = sorted_matching_entries(&paths.thermal_dir(), |name| {
        name.strip_prefix("thermal_zone")
            .and_then(|rest| rest.as_bytes().first())
            .is_some_and(|b| b.is_ascii_digit())
    });
    let mut out = Vec::new();
    for pass in 0..2 {
        if !out.is_empty() {
            break;
        }
        for dir in &zones {
            if out.len() >= MAX_THERMAL_ZONES {
                break;
            }
            let Ok(kind) = read_text(&dir.join("type")) else {
                continue;
            };
            let matched = if pass == 0 {
                starts_with_ci(&kind, "cpu")
            } else {
                starts_with_ci(&kind, "socd") || starts_with_ci(&kind, "nspss")
            };
            if matched {
                out.push(dir.clone());
            }
        }
    }
    out
}

#[allow(clippy::too_many_arguments)]
fn emit_sample<W: Write, E: Write>(
    paths: &SysPaths,
    rails: &[Rail],
    mid: Option<&Path>,
    large: Option<&Path>,
    thermal_dirs: &[PathBuf],
    pmic: &PmicContext,
    prev_cores: &mut [CpuCoreJiffies; MAX_CPU_CORES],
    now: u64,
    out: &mut W,
    err: &mut E,
) -> bool {
    let mut line = String::with_capacity(256);
    let mut has_header = false;
    let mut has_energy = false;

    for rail in rails {
        let Some(energy) = read_attribute(&rail.directory, "energy_uj") else {
            continue;
        };
        if !has_header {
            line.push_str(&format!("QPT_SAMPLE_NS={now}"));
            has_header = true;
        }
        has_energy = true;
        line.push_str(&format!("\tQPT_RAIL={}:{energy}", rail.name));
        if let Some(power) = read_attribute(&rail.directory, "power_uw") {
            line.push_str(&format!("\tQPT_POWER_UW={}:{power}", rail.name));
        }
    }

    let mut volts = [PmicReading::default(); PMIC_RAIL_COUNT];
    let mut has_volt = false;

    let cpu_mid = mid
        .and_then(|p| read_attribute(p, "scaling_cur_freq"))
        .unwrap_or(0);
    if pmic.any_ready {
        volts[RAIL_APC0] = pmic_read_rail_mv(pmic, RAIL_APC0);
        volts[RAIL_AMX0] = pmic_read_rail_mv(pmic, RAIL_AMX0);
        if volts[RAIL_APC0].ok || volts[RAIL_AMX0].ok {
            has_volt = true;
        }
    }

    let cpu_large = large
        .and_then(|p| read_attribute(p, "scaling_cur_freq"))
        .unwrap_or(0);
    if pmic.any_ready {
        volts[RAIL_APC1] = pmic_read_rail_mv(pmic, RAIL_APC1);
        volts[RAIL_AMX1] = pmic_read_rail_mv(pmic, RAIL_AMX1);
        if volts[RAIL_APC1].ok || volts[RAIL_AMX1].ok {
            has_volt = true;
        }
    }

    let gpu = read_number(&paths.gpu_clock()).unwrap_or(0);
    if pmic.any_ready {
        for idx in [RAIL_GFX, RAIL_CX, RAIL_MX] {
            volts[idx] = pmic_read_rail_mv(pmic, idx);
            if volts[idx].ok {
                has_volt = true;
            }
        }
    }

    if !has_energy && !has_volt {
        let _ = writeln!(err, "ERROR 无法读取 QPT 能量计数器或 PMIC 实时电压");
        return false;
    }
    if !has_header {
        line.push_str(&format!("QPT_SAMPLE_NS={now}"));
    }

    line.push_str(&format!(
        "\tFREQ_CPU0_KHZ={cpu_mid}\tFREQ_CPU1_KHZ={cpu_large}\tFREQ_GPU_HZ={gpu}"
    ));

    let mut max_temp: Option<u64> = None;
    for dir in thermal_dirs {
        if let Some(temp) = read_attribute(dir, "temp") {
            if (1000..=130_000).contains(&temp) {
                max_temp = Some(max_temp.map_or(temp, |cur| cur.max(temp)));
            }
        }
    }
    if let Some(temp) = max_temp {
        line.push_str(&format!("\tTEMP_CPU_MC={temp}"));
    }

    if has_volt {
        for (i, reading) in volts.iter().enumerate() {
            if reading.ok {
                line.push_str(&format!(
                    "\t{}={}:{}",
                    PMIC_RAIL_DEFS[i].key, reading.valid_mv, reading.set_mv
                ));
            }
        }
    }

    let cpus = read_online_cpus(paths);
    let mut curr_cores = read_proc_stat_cores(paths);
    line.push_str("\tCPU_CORES=");
    for c in 0..MAX_CPU_CORES {
        if c > 0 {
            line.push(',');
        }
        let bit = 1u32 << c;
        if (cpus.known & bit) != 0 && (cpus.online & bit) == 0 {
            line.push_str("off");
            curr_cores[c].valid = false;
        } else if (cpus.known & bit) == 0 && !curr_cores[c].valid {
            line.push('?');
        } else if prev_cores[c].valid
            && curr_cores[c].valid
            && curr_cores[c].total > prev_cores[c].total
            && curr_cores[c].busy >= prev_cores[c].busy
        {
            let dt = curr_cores[c].total - prev_cores[c].total;
            let db = curr_cores[c].busy - prev_cores[c].busy;
            let pct = ((db.saturating_mul(100).saturating_add(dt / 2)) / dt).min(100);
            line.push_str(&pct.to_string());
        } else {
            line.push_str("on");
        }
        prev_cores[c] = curr_cores[c];
    }
    line.push('\n');

    out.write_all(line.as_bytes()).is_ok() && out.flush().is_ok()
}

fn monitor(paths: &SysPaths, lease_path: Option<PathBuf>) -> u8 {
    let watch_stdin = lease_path.is_none();
    let mut lease = Lease::new(lease_path);
    if !lease.is_live(sample_time()) || !wait_until(0, watch_stdin) {
        return 0;
    }

    let mut enabled = 1u64;
    let mut qpt_switch_present = true;
    match read_number_result(&paths.power_monitor_enabled()) {
        Ok(val) => enabled = val,
        Err(e) if e.kind() == io::ErrorKind::NotFound => qpt_switch_present = false,
        Err(_) => {
            eprintln!("ERROR 无法读取 QPT 开关");
            return 1;
        }
    }
    if qpt_switch_present && enabled == 0 && !set_enabled(paths, b"1\n") {
        eprintln!("ERROR 无法开启 QPT 硬件功耗遥测");
        return 1;
    }

    let rails = load_rails(paths);
    let (mid, large) = pick_cpu_policies(paths);
    let thermal_dirs = load_thermal_zones(paths);
    let pmic = pmic_init(paths);
    let mut prev_cores = [CpuCoreJiffies::default(); MAX_CPU_CORES];

    let stdout = io::stdout();
    let stderr = io::stderr();
    let mut out_lock = stdout.lock();
    let mut err_lock = stderr.lock();

    let mut result = 0u8;
    while !STOPPING.load(Ordering::Relaxed) && lease.is_live(sample_time()) {
        let now = sample_time();
        if !emit_sample(
            paths,
            &rails,
            mid.as_deref(),
            large.as_deref(),
            &thermal_dirs,
            &pmic,
            &mut prev_cores,
            now,
            &mut out_lock,
            &mut err_lock,
        ) {
            result = if STOPPING.load(Ordering::Relaxed) {
                0
            } else {
                1
            };
            break;
        }
        if !wait_until(now.saturating_add(SECOND_NS), watch_stdin) {
            break;
        }
    }

    pmic_cleanup(&pmic);
    if qpt_switch_present && enabled == 0 && !set_enabled(paths, b"0\n") {
        let _ = writeln!(err_lock, "ERROR 无法恢复 QPT 开关");
        result = 1;
    }
    result
}

fn acquire_lock(lock_path: &Path) -> Option<File> {
    let file = OpenOptions::new()
        .write(true)
        .create(true)
        .custom_flags(O_NOFOLLOW)
        .mode(0o600)
        .open(lock_path)
        .ok()?;
    if unsafe { flock(file.as_raw_fd(), LOCK_EX | LOCK_NB) } != 0 {
        return None;
    }
    Some(file)
}

fn run_cli(args: &[OsString], paths: &SysPaths) -> u8 {
    if args.len() < 2 || args.len() > 3 {
        eprintln!("usage: vsetqpt LOCK [LEASE]");
        return 2;
    }
    let Some(_lock_file) = acquire_lock(Path::new(&args[1])) else {
        eprintln!("ERROR 无法启动 QPT 采样，可能已有监测会话");
        return 1;
    };

    unsafe {
        signal(SIGTERM, stop_monitor);
        signal(SIGINT, stop_monitor);
        signal(SIGHUP, stop_monitor);
        signal(SIGPIPE, stop_monitor);
    }

    let lease_path = args.get(2).map(PathBuf::from);
    monitor(paths, lease_path)
}

fn main() -> ExitCode {
    let args: Vec<OsString> = std::env::args_os().collect();
    ExitCode::from(run_cli(&args, &SysPaths::default()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicU64;

    static TEST_SEQ: AtomicU64 = AtomicU64::new(0);

    struct TempSys {
        root: PathBuf,
        paths: SysPaths,
    }

    impl TempSys {
        fn new(tag: &str) -> Self {
            let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
            let root = std::env::temp_dir().join(format!(
                "vsetqpt_test_{}_{}_{}",
                std::process::id(),
                tag,
                seq
            ));
            let _ = fs::remove_dir_all(&root);
            fs::create_dir_all(&root).unwrap();
            let paths = SysPaths {
                sysfs_root: root.join("sys"),
                proc_mounts: root.join("proc/mounts"),
                proc_stat: root.join("proc/stat"),
                default_debugfs: root.join("sys/kernel/debug"),
                pmic_volt_env_override: Some(Some("0".to_string())),
            };
            Self { root, paths }
        }

        fn write(&self, rel: &str, content: &str) {
            let full = self.root.join(rel.trim_start_matches('/'));
            if let Some(parent) = full.parent() {
                fs::create_dir_all(parent).unwrap();
            }
            fs::write(full, content).unwrap();
        }
    }

    impl Drop for TempSys {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.root);
        }
    }

    #[test]
    fn parse_cpu_list_handles_ranges_spaces_and_rejects_partial() {
        assert_eq!(parse_cpu_list("0-5"), Some(0x3f));
        assert_eq!(parse_cpu_list("6 7"), Some(0xc0));
        assert_eq!(parse_cpu_list("0-2,4,6-7"), Some(0b1101_0111));
        assert_eq!(parse_cpu_list(""), None);
        assert_eq!(parse_cpu_list("0-5,"), None);
        assert_eq!(parse_cpu_list("0-8"), None);
        assert_eq!(parse_cpu_list("5-2"), None);
        assert_eq!(parse_cpu_list("0-5x"), None);
    }

    #[test]
    fn sm8850_policy_selection_uses_core_identity_not_max_freq() {
        let tmp = TempSys::new("sm8850_pol");
        tmp.write("sys/devices/soc0/machine", "SM8850\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy0/scaling_cur_freq", "1785600\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy0/cpuinfo_max_freq", "4000000\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy0/related_cpus", "0 1 2 3 4 5\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy6/scaling_cur_freq", "2438400\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy6/cpuinfo_max_freq", "1000000\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy6/related_cpus", "6 7\n");

        let (mid, large) = pick_cpu_policies(&tmp.paths);
        assert_eq!(
            mid.as_deref().and_then(|p| p.file_name()).and_then(|s| s.to_str()),
            Some("policy0")
        );
        assert_eq!(
            large.as_deref().and_then(|p| p.file_name()).and_then(|s| s.to_str()),
            Some("policy6")
        );
    }

    #[test]
    fn unknown_vs_offline_cpu_core_semantics_and_jiffies_wraparound() {
        let tmp = TempSys::new("cores");
        tmp.write("sys/class/powercap/qpt:0:0/name", "cpu-m\n");
        tmp.write("sys/class/powercap/qpt:0:0/energy_uj", "1000\n");
        // No sysfs cpu/online -> fall back to per-core cpuX/online:
        // cpu0=1 (online), cpu1=0 (explicitly offline), cpu2..7 missing (unknown).
        tmp.write("sys/devices/system/cpu/cpu0/online", "1\n");
        tmp.write("sys/devices/system/cpu/cpu1/online", "0\n");
        // /proc/stat has cpu0 and cpu2 only; cpu3..7 missing -> must emit '?' (unknown), NOT 'off'.
        tmp.write(
            "proc/stat",
            "cpu  100 0 100 200 0 0 0 0\ncpu0 50 0 50 100 0 0 0 0\ncpu2 20 0 0 80 0 0 0 0\n",
        );

        let rails = load_rails(&tmp.paths);
        let pmic = PmicContext::default();
        let mut prev = [CpuCoreJiffies::default(); MAX_CPU_CORES];
        let mut out = Vec::new();
        let mut err = Vec::new();

        assert!(emit_sample(
            &tmp.paths,
            &rails,
            None,
            None,
            &[],
            &pmic,
            &mut prev,
            1_000_000_000,
            &mut out,
            &mut err,
        ));
        let line1 = String::from_utf8(out.clone()).unwrap();
        assert!(line1.contains("\tCPU_CORES=on,off,on,?,?,?,?,?\n"), "line1={line1}");

        // Second sample: cpu0 advances (50% busy), cpu2 wraps/resets backwards -> emits 'on'.
        tmp.write(
            "proc/stat",
            "cpu0 75 0 75 150 0 0 0 0\ncpu2 10 0 0 10 0 0 0 0\n",
        );
        out.clear();
        assert!(emit_sample(
            &tmp.paths,
            &rails,
            None,
            None,
            &[],
            &pmic,
            &mut prev,
            2_000_000_000,
            &mut out,
            &mut err,
        ));
        let line2 = String::from_utf8(out).unwrap();
        assert!(line2.contains("\tCPU_CORES=50,off,on,?,?,?,?,?\n"), "line2={line2}");
    }

    #[test]
    fn qpt_energy_counter_wraparound_and_temp_cpu_mc_protocol() {
        let tmp = TempSys::new("qpt_proto");
        tmp.write("sys/devices/soc0/machine", "canoe\n");
        tmp.write("sys/class/powercap/qpt:0:0/name", "cpu-m\n");
        tmp.write("sys/class/powercap/qpt:0:0/energy_uj", "18446744073709551600\n");
        tmp.write("sys/class/powercap/qpt:0:0/power_uw", "450000\n");
        tmp.write("sys/class/powercap/qpt:0:1/name", "debug-ignored\n");
        tmp.write("sys/class/powercap/qpt:0:1/energy_uj", "999\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy0/scaling_cur_freq", "1800000\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy0/related_cpus", "0-5\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy6/scaling_cur_freq", "2400000\n");
        tmp.write("sys/devices/system/cpu/cpufreq/policy6/related_cpus", "6-7\n");
        tmp.write("sys/class/kgsl/kgsl-3d0/gpuclk", "650000000\n");
        tmp.write("sys/class/thermal/thermal_zone0/type", "cpu-0-0\n");
        tmp.write("sys/class/thermal/thermal_zone0/temp", "41500\n");
        tmp.write("sys/class/thermal/thermal_zone1/type", "cpu-1-0\n");
        tmp.write("sys/class/thermal/thermal_zone1/temp", "43250\n");
        tmp.write("sys/class/thermal/thermal_zone2/type", "cpu-bad\n");
        tmp.write("sys/class/thermal/thermal_zone2/temp", "200000\n");
        tmp.write("sys/devices/system/cpu/online", "0-7\n");

        let rails = load_rails(&tmp.paths);
        assert_eq!(rails.len(), 1);
        assert_eq!(rails[0].name, "cpu-m");

        let (mid, large) = pick_cpu_policies(&tmp.paths);
        let thermals = load_thermal_zones(&tmp.paths);
        let pmic = PmicContext::default();
        let mut prev = [CpuCoreJiffies::default(); MAX_CPU_CORES];
        let mut out = Vec::new();
        let mut err = Vec::new();

        assert!(emit_sample(
            &tmp.paths,
            &rails,
            mid.as_deref(),
            large.as_deref(),
            &thermals,
            &pmic,
            &mut prev,
            1_000_000_000,
            &mut out,
            &mut err,
        ));
        let line1 = String::from_utf8(out.clone()).unwrap();
        assert_eq!(
            line1,
            "QPT_SAMPLE_NS=1000000000\tQPT_RAIL=cpu-m:18446744073709551600\tQPT_POWER_UW=cpu-m:450000\tFREQ_CPU0_KHZ=1800000\tFREQ_CPU1_KHZ=2400000\tFREQ_GPU_HZ=650000000\tTEMP_CPU_MC=43250\tCPU_CORES=on,on,on,on,on,on,on,on\n"
        );

        // Wrapped counter resets to small value cleanly.
        tmp.write("sys/class/powercap/qpt:0:0/energy_uj", "42\n");
        out.clear();
        assert!(emit_sample(
            &tmp.paths,
            &rails,
            mid.as_deref(),
            large.as_deref(),
            &thermals,
            &pmic,
            &mut prev,
            2_000_000_000,
            &mut out,
            &mut err,
        ));
        let line2 = String::from_utf8(out).unwrap();
        assert!(line2.starts_with("QPT_SAMPLE_NS=2000000000\tQPT_RAIL=cpu-m:42\t"));
    }

    #[test]
    fn pmic_voltage_window_validation_and_regmap_parsing() {
        assert!(validate_pmic_mv_window(300, 0));
        assert!(validate_pmic_mv_window(800, 800));
        assert!(validate_pmic_mv_window(1500, 1500));
        assert!(!validate_pmic_mv_window(299, 800));
        assert!(!validate_pmic_mv_window(1501, 800));
        assert!(!validate_pmic_mv_window(800, 299));
        assert!(!validate_pmic_mv_window(800, 1501));

        // 0x0228 = 552 mV (set_mv), 0x0228 = 552 mV (valid_mv)
        let sample = "b640: 28\nb641: 02\nb642: 28\nb643: 02\n";
        let bytes = parse_regmap_bytes(sample, 4).unwrap();
        assert_eq!(bytes, vec![0x28, 0x02, 0x28, 0x02]);
        assert_eq!(u16::from_le_bytes([bytes[0], bytes[1]]), 552);
        assert_eq!(u16::from_le_bytes([bytes[2], bytes[3]]), 552);
        assert!(parse_regmap_bytes("b640: zz\n", 1).is_none());
        assert!(parse_regmap_bytes("b640: 1ff\n", 1).is_none());
    }

    #[test]
    fn cli_usage_and_lock_contention() {
        let tmp = TempSys::new("cli");
        let args: Vec<OsString> = vec![OsString::from("vsetqpt")];
        assert_eq!(run_cli(&args, &tmp.paths), 2);

        let lock_path = tmp.root.join("qpt.lock");
        let _held = acquire_lock(&lock_path).expect("first lock succeeds");
        assert!(acquire_lock(&lock_path).is_none(), "second lock must fail");
    }
}
