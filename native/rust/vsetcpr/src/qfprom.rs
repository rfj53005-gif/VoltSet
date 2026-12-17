// SPDX-License-Identifier: Apache-2.0
// Read-only QFPROM nvmem loader and fuse bitfield decoder.

use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};

use crate::elf::{rd32, ElfView};

pub const DEFAULT_QFPROM_BASE: u64 = 0x221c_8000;
pub const MAX_QFPROM_REGION_BYTES: usize = 64 * 1024;
pub const MAX_QFPROM_REGIONS: usize = 32;

#[derive(Clone, Debug)]
pub struct QfpromRegion {
    pub base: u64,
    pub data: Vec<u8>,
}

#[derive(Clone, Default, Debug)]
pub struct QfpromStore {
    pub regions: Vec<QfpromRegion>,
}

pub fn read_all_bounded(path: &Path, max_bytes: usize) -> Option<Vec<u8>> {
    let file = File::open(path).ok()?;
    let mut buf = Vec::new();
    file.take(u64::try_from(max_bytes).ok()?)
        .read_to_end(&mut buf)
        .ok()?;
    Some(buf)
}

fn rd32_be(p: &[u8]) -> u32 {
    u32::from_be_bytes([p[0], p[1], p[2], p[3]])
}

fn rd64_be(p: &[u8]) -> u64 {
    u64::from_be_bytes([p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7]])
}

pub fn parse_of_node_addr(dev_dir: &Path) -> Option<u64> {
    if let Ok(target) = fs::read_link(dev_dir.join("of_node")) {
        if let Some(s) = target.to_str() {
            if let Some((_, hex)) = s.rsplit_once('@') {
                if !hex.is_empty() && hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                    if let Ok(addr) = u64::from_str_radix(hex, 16) {
                        if addr != 0 {
                            return Some(addr);
                        }
                    }
                }
            }
        }
    }

    if let Some(reg) = read_all_bounded(&dev_dir.join("of_node/reg"), 32) {
        if reg.len() == 8 {
            let addr = u64::from(rd32_be(&reg[0..4]));
            if addr != 0 {
                return Some(addr);
            }
        } else if reg.len() == 12 || reg.len() == 16 {
            let addr = rd64_be(&reg[0..8]);
            if addr != 0 {
                return Some(addr);
            }
        }
    }
    None
}

impl QfpromStore {
    pub fn add_region(&mut self, base: u64, data: Vec<u8>) -> bool {
        if data.len() < 4 || self.regions.len() >= MAX_QFPROM_REGIONS {
            return false;
        }
        self.regions.push(QfpromRegion { base, data });
        true
    }

    pub fn load(path: &str) -> Option<Self> {
        let mut store = Self::default();
        let scan_dir = if path == "auto" {
            Some(PathBuf::from("/sys/bus/nvmem/devices"))
        } else {
            let p = Path::new(path);
            if p.is_dir() {
                Some(p.to_path_buf())
            } else {
                None
            }
        };

        if let Some(dir) = scan_dir {
            let entries = fs::read_dir(&dir).ok()?;
            for entry in entries.flatten() {
                if store.regions.len() >= MAX_QFPROM_REGIONS {
                    break;
                }
                let name = entry.file_name();
                let Some(name_str) = name.to_str() else {
                    continue;
                };
                if !name_str.starts_with("qfprom") {
                    continue;
                }
                let dev_dir = dir.join(name_str);
                let Some(base) = parse_of_node_addr(&dev_dir) else {
                    continue;
                };
                if let Some(data) =
                    read_all_bounded(&dev_dir.join("nvmem"), MAX_QFPROM_REGION_BYTES)
                {
                    if data.len() >= 4 {
                        store.add_region(base, data);
                    }
                }
            }
            if !store.regions.is_empty() {
                return Some(store);
            }
            // Fallback if of_node metadata is unavailable in sysfs: try canonical qfprom12 node.
            let fb = dir.join("qfprom12/nvmem");
            if let Some(data) = read_all_bounded(&fb, MAX_QFPROM_REGION_BYTES) {
                if store.add_region(DEFAULT_QFPROM_BASE, data) {
                    return Some(store);
                }
            }
            return None;
        }

        // Single nvmem file path: try sibling of_node/reg, else fall back to DEFAULT_QFPROM_BASE.
        let p = Path::new(path);
        let mut base = DEFAULT_QFPROM_BASE;
        if p.file_name().and_then(|s| s.to_str()) == Some("nvmem") {
            if let Some(parent) = p.parent() {
                if let Some(parsed) = parse_of_node_addr(parent) {
                    base = parsed;
                }
            }
        }
        let data = read_all_bounded(p, MAX_QFPROM_REGION_BYTES)?;
        if store.add_region(base, data) {
            Some(store)
        } else {
            None
        }
    }

    pub fn read32(&self, addr: u64) -> Option<u32> {
        for r in &self.regions {
            let Some(delta) = addr.checked_sub(r.base) else {
                continue;
            };
            let Some(off) = usize::try_from(delta).ok() else {
                continue;
            };
            let Some(end) = off.checked_add(4) else {
                continue;
            };
            if let Some(slice) = r.data.get(off..end) {
                return Some(rd32(slice));
            }
        }
        None
    }
}

pub fn decode_fuse(
    ev: &ElfView<'_>,
    qf: &QfpromStore,
    fuse_va: u64,
    step_mul: i32,
    is_signed: bool,
) -> Option<i32> {
    if fuse_va == 0 {
        return Some(0);
    }
    let cnt = ev.r16(fuse_va.checked_add(8)?)?;
    if cnt == 0 {
        return Some(0);
    }
    if cnt > 16 {
        return None;
    }
    let arr = ev.r64(fuse_va)?;

    let mut val: u32 = 0;
    let mut total_bits: u32 = 0;
    for i in 0..u64::from(cnt) {
        let entry = arr.checked_add(i.checked_mul(16)?)?;
        let addr = ev.r64(entry)?;
        let shift = ev.r32(entry.checked_add(8)?)?;
        let mask = ev.r32(entry.checked_add(12)?)?;
        if shift >= 32 {
            return None;
        }
        let word = qf.read32(addr)?;
        let mut m = mask >> shift;
        let mut bw: u32 = 0;
        while m > 0 {
            bw += 1;
            m >>= 1;
        }
        if bw == 0 || total_bits + bw > 31 {
            return None;
        }
        let bits = (word & mask) >> shift;
        val = (val << bw) | bits;
        total_bits += bw;
    }

    if is_signed && total_bits > 0 {
        let mb = total_bits - 1;
        let mag = val & ((1u32 << mb) - 1);
        let mut res = (mag as i32).wrapping_mul(step_mul);
        if ((val >> mb) & 1) != 0 {
            res = -res;
        }
        Some(res)
    } else {
        let mask = if total_bits >= 32 {
            u32::MAX
        } else {
            (1u32 << total_bits) - 1
        };
        Some(((val & mask) as i32).wrapping_mul(step_mul))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(tag: &str) -> PathBuf {
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "vsetcpr_qfprom_{}_{}_{}",
            std::process::id(),
            tag,
            id
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn directory_without_of_node_falls_back_to_qfprom12() {
        let root = temp_dir("fb12");
        let qf12 = root.join("qfprom12");
        fs::create_dir_all(&qf12).unwrap();
        let mut bytes = vec![0u8; 64];
        bytes[0..4].copy_from_slice(&0x1234_5678u32.to_le_bytes());
        fs::write(qf12.join("nvmem"), &bytes).unwrap();

        let store = QfpromStore::load(root.to_str().unwrap()).expect("fallback to qfprom12");
        assert_eq!(store.regions.len(), 1);
        assert_eq!(store.regions[0].base, DEFAULT_QFPROM_BASE);
        assert_eq!(store.read32(DEFAULT_QFPROM_BASE), Some(0x1234_5678));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn of_node_reg_big_endian_address_is_parsed() {
        let root = temp_dir("ofreg");
        let qf = root.join("qfprom0");
        fs::create_dir_all(qf.join("of_node")).unwrap();
        let mut reg = [0u8; 8];
        reg[0..4].copy_from_slice(&0x221c_8000u32.to_be_bytes());
        reg[4..8].copy_from_slice(&0x1000u32.to_be_bytes());
        fs::write(qf.join("of_node/reg"), reg).unwrap();
        let mut data = vec![0u8; 32];
        data[8..12].copy_from_slice(&0xdead_beefu32.to_le_bytes());
        fs::write(qf.join("nvmem"), &data).unwrap();

        let store = QfpromStore::load(root.to_str().unwrap()).expect("loads via of_node/reg");
        assert_eq!(store.regions.len(), 1);
        assert_eq!(store.regions[0].base, 0x221c_8000);
        assert_eq!(store.read32(0x221c_8008), Some(0xdead_beef));

        let _ = fs::remove_dir_all(&root);
    }
}
