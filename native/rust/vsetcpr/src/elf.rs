// SPDX-License-Identifier: Apache-2.0
// Overflow-safe ELF64 (AArch64) segment parser and virtual-address reader.

pub const MAX_SEGS: usize = 64;
const EM_AARCH64: u16 = 183;
const PT_LOAD: u32 = 1;

#[derive(Clone, Copy, Debug)]
pub struct ElfSeg {
    pub vaddr: u64,
    pub filesz: u64,
    pub file_off: usize,
}

#[derive(Clone, Debug)]
pub struct ElfView<'a> {
    buf: &'a [u8],
    pub segs: Vec<ElfSeg>,
}

pub fn rd16(p: &[u8]) -> u16 {
    u16::from_le_bytes([p[0], p[1]])
}

pub fn rd32(p: &[u8]) -> u32 {
    u32::from_le_bytes([p[0], p[1], p[2], p[3]])
}

pub fn rds32(p: &[u8]) -> i32 {
    i32::from_le_bytes([p[0], p[1], p[2], p[3]])
}

pub fn rd64(p: &[u8]) -> u64 {
    u64::from_le_bytes([p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7]])
}

pub fn parse_elf64_at(buf: &[u8], base: usize) -> Option<ElfView<'_>> {
    let tail = buf.get(base..)?;
    let hdr = tail.get(..64)?;
    if &hdr[0..7] != b"\x7fELF\x02\x01\x01" {
        return None;
    }
    let e_machine = rd16(&hdr[18..20]);
    if e_machine != EM_AARCH64 {
        return None;
    }
    let e_phoff = rd64(&hdr[32..40]);
    let e_phentsize = rd16(&hdr[54..56]);
    let e_phnum = rd16(&hdr[56..58]);
    if e_phentsize != 56 || e_phnum == 0 || e_phnum > 128 {
        return None;
    }

    let ph_bytes = u64::from(e_phnum).checked_mul(56)?;
    let ph_end = e_phoff.checked_add(ph_bytes)?;
    if ph_end > u64::try_from(tail.len()).ok()? {
        return None;
    }
    let phoff_usize = usize::try_from(e_phoff).ok()?;

    let mut segs = Vec::new();
    for i in 0..usize::from(e_phnum) {
        let ph_start = phoff_usize.checked_add(i.checked_mul(56)?)?;
        let ph = tail.get(ph_start..ph_start.checked_add(56)?)?;
        let p_type = rd32(&ph[0..4]);
        let p_offset = rd64(&ph[8..16]);
        let p_vaddr = rd64(&ph[16..24]);
        let p_filesz = rd64(&ph[32..40]);
        if p_type != PT_LOAD || p_filesz == 0 {
            continue;
        }
        let seg_end_off = match p_offset.checked_add(p_filesz) {
            Some(v) => v,
            None => continue,
        };
        if seg_end_off > u64::try_from(tail.len()).ok()? {
            continue;
        }
        // Reject segments whose vaddr + filesz overflows u64.
        if p_vaddr.checked_add(p_filesz).is_none() {
            continue;
        }
        let file_off = match usize::try_from(p_offset).ok().and_then(|o| base.checked_add(o)) {
            Some(v) => v,
            None => continue,
        };
        if segs.len() >= MAX_SEGS {
            break;
        }
        segs.push(ElfSeg {
            vaddr: p_vaddr,
            filesz: p_filesz,
            file_off,
        });
    }

    if segs.is_empty() {
        None
    } else {
        Some(ElfView { buf, segs })
    }
}

impl<'a> ElfView<'a> {
    pub fn slice(&self, va: u64, need: usize) -> Option<&'a [u8]> {
        let need_u64 = u64::try_from(need).ok()?;
        for seg in &self.segs {
            let Some(delta) = va.checked_sub(seg.vaddr) else {
                continue;
            };
            let Some(end_delta) = delta.checked_add(need_u64) else {
                continue;
            };
            if end_delta <= seg.filesz {
                let off = seg.file_off.checked_add(usize::try_from(delta).ok()?)?;
                let end = off.checked_add(need)?;
                if let Some(s) = self.buf.get(off..end) {
                    return Some(s);
                }
            }
        }
        None
    }

    pub fn r8(&self, va: u64) -> Option<u8> {
        self.slice(va, 1).map(|s| s[0])
    }

    pub fn r16(&self, va: u64) -> Option<u16> {
        self.slice(va, 2).map(rd16)
    }

    pub fn r32(&self, va: u64) -> Option<u32> {
        self.slice(va, 4).map(rd32)
    }

    pub fn rs32(&self, va: u64) -> Option<i32> {
        self.slice(va, 4).map(rds32)
    }

    pub fn r64(&self, va: u64) -> Option<u64> {
        self.slice(va, 8).map(rd64)
    }

    pub fn rstr(&self, va: u64, cap: usize) -> Option<String> {
        if cap == 0 {
            return None;
        }
        let mut out = Vec::new();
        for i in 0..cap {
            let addr = va.checked_add(u64::try_from(i).ok()?)?;
            let c = self.r8(addr)?;
            if c == 0 {
                return String::from_utf8(out).ok();
            }
            if !(0x20..=0x7e).contains(&c) {
                return None;
            }
            out.push(c);
        }
        None
    }

    /// Scans 8-byte aligned virtual addresses within each PT_LOAD segment that can
    /// hold at least `window` bytes, using checked arithmetic to prevent 64-bit wraparound.
    pub fn find_aligned<T, F>(&self, window: u64, mut f: F) -> Option<(u64, T)>
    where
        F: FnMut(u64) -> Option<T>,
    {
        for seg in &self.segs {
            let Some(seg_end) = seg.vaddr.checked_add(seg.filesz) else {
                continue;
            };
            let Some(end_va) = seg_end.checked_sub(window) else {
                continue;
            };
            let Some(aligned) = seg.vaddr.checked_add(7).map(|v| v & !7u64) else {
                continue;
            };
            if aligned > end_va {
                continue;
            }
            let mut va = aligned;
            loop {
                if let Some(found) = f(va) {
                    return Some((va, found));
                }
                match va.checked_add(8) {
                    Some(next) if next <= end_va => va = next,
                    _ => break,
                }
            }
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_single_load_elf(vaddr: u64, payload: &[u8]) -> Vec<u8> {
        let phoff: u64 = 64;
        let data_off: usize = 128;
        let mut buf = vec![0u8; data_off + payload.len()];
        buf[0..7].copy_from_slice(b"\x7fELF\x02\x01\x01");
        buf[16..18].copy_from_slice(&2u16.to_le_bytes()); // ET_EXEC
        buf[18..20].copy_from_slice(&EM_AARCH64.to_le_bytes());
        buf[20..24].copy_from_slice(&1u32.to_le_bytes());
        buf[32..40].copy_from_slice(&phoff.to_le_bytes());
        buf[52..54].copy_from_slice(&64u16.to_le_bytes());
        buf[54..56].copy_from_slice(&56u16.to_le_bytes());
        buf[56..58].copy_from_slice(&1u16.to_le_bytes());

        let ph = &mut buf[64..120];
        ph[0..4].copy_from_slice(&PT_LOAD.to_le_bytes());
        ph[4..8].copy_from_slice(&4u32.to_le_bytes());
        ph[8..16].copy_from_slice(&(data_off as u64).to_le_bytes());
        ph[16..24].copy_from_slice(&vaddr.to_le_bytes());
        ph[24..32].copy_from_slice(&vaddr.to_le_bytes());
        ph[32..40].copy_from_slice(&(payload.len() as u64).to_le_bytes());
        ph[40..48].copy_from_slice(&(payload.len() as u64).to_le_bytes());
        ph[48..56].copy_from_slice(&8u64.to_le_bytes());

        buf[data_off..].copy_from_slice(payload);
        buf
    }

    #[test]
    fn wrapping_64bit_vaddr_is_rejected_without_hanging() {
        let payload = vec![0u8; 4096];
        let elf = build_single_load_elf(0xffff_ffff_ffff_f000, &payload);
        assert!(parse_elf64_at(&elf, 0).is_none());
    }

    #[test]
    fn near_u64_max_segment_scan_terminates_cleanly() {
        let payload = vec![0u8; 0x80];
        // Largest vaddr that does NOT overflow vaddr + 0x80
        let vaddr = u64::MAX - 0x80;
        let elf = build_single_load_elf(vaddr, &payload);
        let ev = parse_elf64_at(&elf, 0).expect("valid non-wrapping high vaddr");
        let mut visits = 0usize;
        let res: Option<(u64, ())> = ev.find_aligned(0x38, |_| {
            visits += 1;
            None
        });
        assert!(res.is_none());
        assert!(visits > 0 && visits <= 16);
    }
}
