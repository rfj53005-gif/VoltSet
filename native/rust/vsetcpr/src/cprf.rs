// SPDX-License-Identifier: Apache-2.0
// Qualcomm XBL CPR + xbl_config (/cpr*.bin) voltage rail table decoder and CPRF calculator.

use crate::elf::{parse_elf64_at, rd16, rd32, rds32, ElfView};
use crate::qfprom::{decode_fuse, QfpromStore};

pub const MAX_MODES: usize = 64;
pub const MAX_SUBROWS: usize = 16;
pub const MAX_OVERRIDES: usize = 512;

/// Preferred display order: EBI first, then GPU, SoC bus/mem, media/AI, modem/LPI.
pub const DISPLAY_ORDER: [u32; 12] = [
    0x104, 0x103, 0x10a, 0x101, 0x100, 0x107, 0x106, 0x108, 0x109, 0x102, 0x401, 0x400,
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CprOverride {
    pub rail_id: u32,
    pub row_1based: u32,
    pub val1: i32,
}

#[derive(Clone, Copy, Default, Debug)]
struct MarginAdj {
    open_margin: i32,
    #[allow(dead_code)]
    closed_margin: i32,
    aging_deduct: i32,
    slt_margin: i32,
    max_floor_to_ceil: i32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RailModeRow {
    pub idx: usize,
    pub corner: u32,
    pub vlvl: u32,
    pub stock_hi: u32,
    pub stock_lo: u32,
    pub key7_hi: u32,
    pub key7_lo: u32,
    pub slt_uv: i32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ComputedRail {
    pub id: u32,
    pub name: String,
    pub func_id: u32,
    pub has_aging: bool,
    pub step_uv: u16,
    pub rev: u32,
    pub modes: Vec<RailModeRow>,
}

#[derive(Clone, Debug)]
pub struct CprPlanResult {
    pub is_v253: bool,
    pub cpr_hash: String,
    pub global_rev: u32,
    pub rails: Vec<ComputedRail>,
}

fn is_hex_hash(s: &str) -> bool {
    let n = s.len();
    (16..=64).contains(&n) && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn check_cpr_root(ev: &ElfView<'_>, root_va: u64) -> Option<String> {
    let hash_va = ev.r64(root_va)?;
    let counts = ev.r32(root_va.checked_add(0x08)?)?;
    let vvp_arr = ev.r64(root_va.checked_add(0x10)?)?;
    let rail_arr = ev.r64(root_va.checked_add(0x20)?)?;
    let en_arr = ev.r64(root_va.checked_add(0x28)?)?;

    let rail_cnt = (counts & 0xff) as u8;
    let en_cnt = ((counts >> 8) & 0xff) as u8;
    let ctrl_cnt = ((counts >> 16) & 0xff) as u8;
    if !(8..=32).contains(&rail_cnt) {
        return None;
    }
    if en_cnt < rail_cnt || en_cnt > 64 {
        return None;
    }
    if !(4..=32).contains(&ctrl_cnt) {
        return None;
    }

    let hash_str = ev.rstr(hash_va, 65)?;
    if !is_hex_hash(&hash_str) {
        return None;
    }

    let mut saw_cx = false;
    let mut saw_mx = false;
    let mut saw_ebi = false;
    for i in 0..u64::from(rail_cnt) {
        let rp = ev.r64(rail_arr.checked_add(i.checked_mul(8)?)?)?;
        let rid = ev.r32(rp)?;
        let name_va = ev.r64(rp.checked_add(8)?)?;
        let rname = ev.rstr(name_va, 24)?;
        if rid == 0x101 && rname == "CX" {
            saw_cx = true;
        }
        if rid == 0x100 && rname == "MX" {
            saw_mx = true;
        }
        if rid == 0x104 && rname == "VDDA" {
            saw_ebi = true;
        }
    }
    if !saw_cx || !saw_mx || !saw_ebi {
        return None;
    }

    let ep0 = ev.r64(en_arr)?;
    let _vp0 = ev.r64(vvp_arr)?;
    let pmic_step = ev.r16(ep0.checked_add(0x20)?)?;
    if pmic_step == 0 || pmic_step > 50_000 {
        return None;
    }

    Some(hash_str)
}

pub fn find_cpr_elf_and_root(buf: &[u8]) -> Option<(ElfView<'_>, u64, String)> {
    let mut off = 0usize;
    while off.checked_add(64).is_some_and(|end| end <= buf.len()) {
        if &buf[off..off + 4] == b"\x7fELF" {
            if let Some(ev) = parse_elf64_at(buf, off) {
                if let Some((root_va, hash)) = ev.find_aligned(0x38, |va| check_cpr_root(&ev, va)) {
                    return Some((ev, root_va, hash));
                }
            }
        }
        off += 4;
    }
    None
}

fn is_valid_rail_name(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|c| c > 0x20 && c <= 0x7e && c != b'=')
}

fn is_cpr_override_filename(raw: &[u8]) -> bool {
    let mut nlen = raw.len();
    while nlen > 0 && raw[nlen - 1] == 0 {
        nlen -= 1;
    }
    if !(8..=48).contains(&nlen) {
        return false;
    }
    let name = &raw[..nlen];
    if &name[0..4] != b"/cpr" || &name[nlen - 4..nlen] != b".bin" {
        return false;
    }
    nlen == 8 || name[4] == b'_'
}

fn looks_like_cpr_records(data: &[u8], rec_sz: usize) -> bool {
    if rec_sz == 0 || data.is_empty() || (data.len() % rec_sz) != 0 {
        return false;
    }
    let count = (data.len() / rec_sz).min(MAX_OVERRIDES);
    for k in 0..count {
        let rec = &data[k * rec_sz..(k + 1) * rec_sz];
        let rid = rd32(&rec[0..4]);
        let row = rd32(&rec[4..8]);
        let val = rds32(&rec[8..12]);
        if !(0x100..=0x900).contains(&rid) {
            return false;
        }
        if row == 0 || row > 64 {
            return false;
        }
        if !(-500..=500).contains(&val) {
            return false;
        }
    }
    true
}

pub fn parse_cpr_bin_overrides(xcfg: &[u8]) -> Vec<CprOverride> {
    if xcfg.len() < 32 {
        return Vec::new();
    }
    let mut off = 0usize;
    while off.checked_add(16).is_some_and(|end| end <= xcfg.len()) {
        if &xcfg[off..off + 4] == b"CFGL" {
            let ver = rd16(&xcfg[off + 4..off + 6]);
            let nent = rd16(&xcfg[off + 6..off + 8]);
            if ver == 2 && (1..=256).contains(&nent) {
                let mut rel_pos = 16usize;
                for _ in 0..nent {
                    let Some(pos) = off.checked_add(rel_pos) else {
                        break;
                    };
                    let Some(hdr_end) = pos.checked_add(28) else {
                        break;
                    };
                    if hdr_end > xcfg.len() {
                        break;
                    }
                    let rel = rd32(&xcfg[pos..pos + 4]) as usize;
                    let sz = rd32(&xcfg[pos + 4..pos + 8]) as usize;
                    let nlen = rd32(&xcfg[pos + 24..pos + 28]) as usize;
                    let Some(name_end) = hdr_end.checked_add(nlen) else {
                        break;
                    };
                    if nlen == 0 || nlen > 256 || name_end > xcfg.len() {
                        break;
                    }
                    let name = &xcfg[hdr_end..name_end];
                    if is_cpr_override_filename(name) && sz > 0 {
                        if let Some(data_off) = off.checked_add(rel) {
                            if let Some(data_end) = data_off.checked_add(sz) {
                                if let Some(data) = xcfg.get(data_off..data_end) {
                                    let rec_sz = if looks_like_cpr_records(data, 16) {
                                        16
                                    } else if looks_like_cpr_records(data, 12) {
                                        12
                                    } else {
                                        0
                                    };
                                    if rec_sz != 0 {
                                        let count = (sz / rec_sz).min(MAX_OVERRIDES);
                                        let mut out = Vec::with_capacity(count);
                                        for k in 0..count {
                                            let rec = &data[k * rec_sz..(k + 1) * rec_sz];
                                            out.push(CprOverride {
                                                rail_id: rd32(&rec[0..4]),
                                                row_1based: rd32(&rec[4..8]),
                                                val1: rds32(&rec[8..12]),
                                            });
                                        }
                                        return out;
                                    }
                                }
                            }
                        }
                    }
                    let padded_name = (nlen + 7) & !7;
                    rel_pos = (rel_pos + 28 + padded_name + 7) & !7;
                }
            }
        }
        off += 4;
    }
    Vec::new()
}

fn get_margin_adj(
    ev: &ElfView<'_>,
    cpr_rev: u32,
    foundry: u32,
    margins_va: u64,
) -> Option<MarginAdj> {
    if margins_va == 0 {
        return None;
    }
    let cnt = ev.r8(margins_va)?;
    if cnt == 0 {
        return None;
    }
    let arr = ev.r64(margins_va.checked_add(8)?)?;

    let mut target_foundry = foundry;
    let mut foundry_ok = false;
    let mut fallback_foundry = 0u32;
    let mut has_rev_match = false;

    for i in 0..u64::from(cnt) {
        let e = arr.checked_add(i.checked_mul(24)?)?;
        let rmin = u32::from(ev.r8(e)?);
        let rmax = u32::from(ev.r8(e.checked_add(1)?)?);
        let fmin = u32::from(ev.r8(e.checked_add(2)?)?);
        let fmax = u32::from(ev.r8(e.checked_add(3)?)?);
        if cpr_rev >= rmin && cpr_rev <= rmax {
            has_rev_match = true;
            fallback_foundry = fmax;
            if foundry >= fmin && foundry <= fmax {
                foundry_ok = true;
            }
        }
    }
    if !has_rev_match {
        return None;
    }
    if !foundry_ok {
        target_foundry = fallback_foundry;
    }

    for i in 0..u64::from(cnt) {
        let e = arr.checked_add(i.checked_mul(24)?)?;
        let rmin = u32::from(ev.r8(e)?);
        let rmax = u32::from(ev.r8(e.checked_add(1)?)?);
        let fmin = u32::from(ev.r8(e.checked_add(2)?)?);
        let fmax = u32::from(ev.r8(e.checked_add(3)?)?);
        if target_foundry >= fmin && target_foundry <= fmax && cpr_rev >= rmin && cpr_rev <= rmax {
            return Some(MarginAdj {
                open_margin: ev.rs32(e.checked_add(4)?)?,
                closed_margin: ev.rs32(e.checked_add(8)?)?,
                aging_deduct: ev.rs32(e.checked_add(12)?)?,
                slt_margin: ev.rs32(e.checked_add(16)?)?,
                max_floor_to_ceil: ev.rs32(e.checked_add(20)?)?,
            });
        }
    }
    None
}

fn version_matches(ev: &ElfView<'_>, ver_va: u64, chip_ver: u32) -> bool {
    let Some(min_v) = ver_va.checked_add(4).and_then(|a| ev.r32(a)) else {
        return false;
    };
    let Some(max_v) = ver_va.checked_add(8).and_then(|a| ev.r32(a)) else {
        return false;
    };
    chip_ver >= min_v && chip_ver <= max_v
}

fn lookup_override(ovs: &[CprOverride], rid: u32, row_1based: u32) -> i32 {
    for ov in ovs {
        if ov.rail_id == rid && ov.row_1based == row_1based {
            return ov.val1;
        }
    }
    0
}

fn round_up_step(val: u32, step: u32) -> u32 {
    if step == 0 {
        return val;
    }
    let v = u64::from(val);
    let s = u64::from(step);
    let rem = v % s;
    let rounded = if rem != 0 { v + (s - rem) } else { v };
    rounded.min(u64::from(u32::MAX)) as u32
}

pub fn corner_to_vlvl(corner: u32, is_v253: bool) -> u32 {
    const PAKALA_MAP: [u16; 28] = [
        0, 16, 48, 50, 52, 56, 60, 64, 72, 80, 96, 128, 144, 192, 224, 256, 288, 320, 336, 384,
        400, 416, 432, 448, 452, 456, 464, 480,
    ];
    const KAANAPALI_MAP: [u16; 31] = [
        0, 16, 48, 50, 51, 52, 54, 56, 60, 64, 72, 76, 80, 96, 128, 144, 192, 224, 256, 288, 320,
        336, 384, 400, 416, 432, 448, 452, 456, 464, 480,
    ];
    let idx = corner as usize;
    if is_v253 {
        KAANAPALI_MAP.get(idx).copied().map(u32::from).unwrap_or(0)
    } else {
        PAKALA_MAP.get(idx).copied().map(u32::from).unwrap_or(0)
    }
}

fn detect_v253_engine(ev: &ElfView<'_>, vvp_arr: u64, rail_cnt: u8, chip_ver: u32) -> bool {
    for i in 0..u64::from(rail_cnt) {
        let Some(p) = vvp_arr.checked_add(i * 8).and_then(|a| ev.r64(a)) else {
            continue;
        };
        let Some(rid) = ev.r32(p) else { continue };
        let Some(vcnt) = p.checked_add(4).and_then(|a| ev.r32(a)) else {
            continue;
        };
        if vcnt == 0 || vcnt > 8 {
            continue;
        }
        let Some(vlst) = p.checked_add(8).and_then(|a| ev.r64(a)) else {
            continue;
        };
        let mut vp = 0u64;
        for j in 0..u64::from(vcnt) {
            let Some(e) = vlst.checked_add(j * 16) else {
                break;
            };
            if let (Some(ver_va), Some(cand_vp)) =
                (ev.r64(e), e.checked_add(8).and_then(|a| ev.r64(a)))
            {
                vp = cand_vp;
                if version_matches(ev, ver_va, chip_ver) {
                    break;
                }
            }
        }
        if vp == 0 {
            continue;
        }
        let Some(nmodes) = ev.r8(vp) else { continue };
        if nmodes == 0 || usize::from(nmodes) > MAX_MODES {
            continue;
        }
        let Some(modes_id_arr) = vp.checked_add(0x08).and_then(|a| ev.r64(a)) else {
            continue;
        };
        let Some(modes_data) = vp.checked_add(0x20).and_then(|a| ev.r64(a)) else {
            continue;
        };
        if rid == 0x104 && nmodes >= 2 {
            if let Some(c1) = modes_id_arr.checked_add(4).and_then(|a| ev.r32(a)) {
                if c1 == 9 {
                    return true;
                }
            }
        }
        for m in 0..u64::from(nmodes) {
            let Some(fv) = modes_data
                .checked_add(m * 0x38 + 0x10)
                .and_then(|a| ev.r64(a))
            else {
                continue;
            };
            if fv != 0 {
                let vptr = ev.r64(fv).unwrap_or(0);
                let qptr = fv.checked_add(8).and_then(|a| ev.r64(a)).unwrap_or(0);
                if vptr != 0 && qptr != 0 {
                    return true;
                }
            }
        }
    }
    false
}

struct SinglePassTable {
    hi: Vec<u32>,
    lo: Vec<u32>,
    slt: Vec<i32>,
    corners: Vec<u32>,
    rev: u32,
}

#[allow(clippy::too_many_arguments)]
fn compute_rail_table(
    ev: &ElfView<'_>,
    qf: &QfpromStore,
    ovs: &[CprOverride],
    is_v253: bool,
    foundry_id: u32,
    rid: u32,
    ep: u64,
    vp: u64,
    aging_ptr: u64,
    key7: bool,
) -> Option<SinglePassTable> {
    let func_id = ev.r32(ep.checked_add(4)?)?;
    let pmic_step = u32::from(ev.r16(ep.checked_add(0x20)?)?);
    let fuse_step = ev.r32(ep.checked_add(0x24)?)?;
    let nmodes = usize::from(ev.r8(vp)?);
    let modes_id_arr = ev.r64(vp.checked_add(0x08)?)?;
    let modes_data = ev.r64(vp.checked_add(0x20)?)?;
    if nmodes == 0 || nmodes > MAX_MODES || pmic_step == 0 {
        return None;
    }

    let rev_i = decode_fuse(ev, qf, ep.checked_add(0x10)?, 1, false)?;
    let rev = rev_i as u32;

    let apply_aging_deduct = if is_v253 {
        true
    } else if aging_ptr != 0 {
        ev.r8(aging_ptr).is_some_and(|ag_rev| rev >= u32::from(ag_rev))
    } else {
        false
    };

    let mut st_hi = [[0i64; MAX_SUBROWS]; MAX_MODES];
    let mut st_lo = [[0i64; MAX_SUBROWS]; MAX_MODES];
    let mut sub_freq = [[0u32; MAX_SUBROWS]; MAX_MODES];
    let mut nsubs = [0usize; MAX_MODES];
    let mut has_volt_fuse = [false; MAX_MODES];
    let mut has_off_fuse = [false; MAX_MODES];
    let mut has_adj_mode = [false; MAX_MODES];
    let mut margin_baked = [false; MAX_MODES];
    let mut mode_adj = [MarginAdj::default(); MAX_MODES];
    let mut eff_open_margin = [0i64; MAX_MODES];
    let mut corners = vec![0u32; nmodes];
    let mut out_slt = vec![0i32; nmodes];
    let mut has_quot_fuses = false;

    for m in 0..nmodes {
        let md = modes_data.checked_add((m as u64).checked_mul(0x38)?)?;
        corners[m] = ev.r32(modes_id_arr.checked_add((m as u64).checked_mul(4)?)?)?;
        let margins_va = ev.r64(md.checked_add(8)?)?;
        let fv = ev.r64(md.checked_add(0x10)?)?;
        let ns = usize::from(ev.r8(md.checked_add(0x28)?)?);
        let sub_arr = ev.r64(md.checked_add(0x30)?)?;
        if ns == 0 || ns > MAX_SUBROWS {
            return None;
        }
        nsubs[m] = ns;
        for s in 0..ns {
            let sub_off = sub_arr.checked_add((s as u64).checked_mul(16)?)?;
            sub_freq[m][s] = ev.r32(sub_off.checked_add(4)?)?;
        }
        if fv != 0 && ev.r64(fv).is_some_and(|vptr| vptr != 0) {
            has_volt_fuse[m] = true;
            if fv.checked_add(8).and_then(|a| ev.r64(a)).is_some_and(|q| q != 0) {
                has_quot_fuses = true;
            }
        }
        if fv != 0 && fv.checked_add(0x20).and_then(|a| ev.r64(a)).is_some_and(|o| o != 0) {
            has_off_fuse[m] = true;
        }
        if let Some(adj) = get_margin_adj(ev, rev, foundry_id, margins_va) {
            has_adj_mode[m] = true;
            mode_adj[m] = adj;
            eff_open_margin[m] = i64::from(adj.open_margin)
                + if apply_aging_deduct {
                    i64::from(adj.aging_deduct)
                } else {
                    0
                }
                + if key7 { i64::from(adj.slt_margin) } else { 0 };
            out_slt[m] = adj.slt_margin;
        }
    }

    // Pass 1: descending open-loop/floor from fused modes
    let mut cur_hi = 0i64;
    let mut cur_lo = 0i64;
    let mut have_cur = false;
    for m in (0..nmodes).rev() {
        let md = modes_data.checked_add((m as u64).checked_mul(0x38)?)?;
        let vref = ev.r32(md)?;
        let fv = ev.r64(md.checked_add(0x10)?)?;
        let sub_arr = ev.r64(md.checked_add(0x30)?)?;
        if !have_cur {
            let last_sub = sub_arr.checked_add(((nsubs[m] - 1) as u64).checked_mul(16)?)?;
            let cl = ev.r32(last_sub.checked_add(8)?)?;
            let fl = ev.r32(last_sub.checked_add(12)?)?;
            cur_hi = i64::from(cl);
            cur_lo = i64::from(fl);
            have_cur = true;
        }
        if has_volt_fuse[m] {
            let volt_fuse_va = ev.r64(fv)?;
            let steps = decode_fuse(ev, qf, volt_fuse_va, 1, true)?;
            cur_hi = i64::from(vref) + i64::from(fuse_step) * i64::from(steps);
            cur_lo = if has_adj_mode[m] {
                cur_hi - i64::from(mode_adj[m].max_floor_to_ceil)
            } else {
                cur_hi
            };
        } else if is_v253 && has_off_fuse[m] {
            cur_hi = i64::from(vref);
            cur_lo = if has_adj_mode[m] {
                cur_hi - i64::from(mode_adj[m].max_floor_to_ceil)
            } else {
                cur_hi
            };
        }
        for s in 0..nsubs[m] {
            st_hi[m][s] = cur_hi;
            st_lo[m][s] = cur_lo;
        }
    }

    // Pass 2: linear interpolation (percentage or frequency-based when quot fuses are present)
    for m in 0..nmodes {
        let md = modes_data.checked_add((m as u64).checked_mul(0x38)?)?;
        let sub_arr = ev.r64(md.checked_add(0x30)?)?;
        if is_v253 && has_volt_fuse[m] {
            continue;
        }
        let mut hi = m + 1;
        while hi < nmodes && !has_volt_fuse[hi] {
            hi += 1;
        }
        let Some(lo) = (0..m).rev().find(|&idx| has_volt_fuse[idx]) else {
            continue;
        };
        if hi >= nmodes {
            continue;
        }

        for s in 0..nsubs[m] {
            let interp = ev.r32(sub_arr.checked_add((s as u64).checked_mul(16)?)?)?;
            let sh = s.min(nsubs[hi] - 1);
            let sl = s.min(nsubs[lo] - 1);

            if has_quot_fuses {
                let mut hi_v = st_hi[hi][sh];
                let mut hi_lo_v = st_lo[hi][sh];
                let mut lo_v = st_hi[lo][sl];
                let mut lo_lo_v = st_lo[lo][sl];
                let mut baked = false;
                if has_adj_mode[hi] || has_adj_mode[lo] {
                    if has_adj_mode[hi] {
                        hi_v += eff_open_margin[hi];
                        hi_lo_v += eff_open_margin[hi];
                    }
                    if has_adj_mode[lo] {
                        lo_v += eff_open_margin[lo];
                        lo_lo_v += eff_open_margin[lo];
                    }
                    baked = true;
                    if !has_adj_mode[m]
                        && (mode_adj[hi].slt_margin != 0 || mode_adj[lo].slt_margin != 0)
                    {
                        out_slt[m] = mode_adj[hi].slt_margin.min(mode_adj[lo].slt_margin);
                    }
                }
                if interp != 0 {
                    let dh = (hi_v - lo_v) * i64::from(interp);
                    let dl = (hi_lo_v - lo_lo_v) * i64::from(interp);
                    st_hi[m][s] = lo_v + (dh / 100);
                    st_lo[m][s] = lo_lo_v + (dl / 100);
                    if baked && s == nsubs[m] - 1 {
                        margin_baked[m] = true;
                    }
                } else {
                    let f_hi = sub_freq[hi][sh];
                    let f_lo = sub_freq[lo][sl];
                    let f_cur = sub_freq[m][s];
                    if f_hi > f_lo {
                        let slope_x100 = ((hi_v - lo_v) * 100) / i64::from(f_hi - f_lo);
                        let df = if f_hi >= f_cur {
                            i64::from(f_hi - f_cur)
                        } else {
                            0
                        };
                        let drop = (df * slope_x100) / 100;
                        st_hi[m][s] = hi_v - drop;
                        st_lo[m][s] = hi_lo_v - drop;
                        if baked && s == nsubs[m] - 1 {
                            margin_baked[m] = true;
                        }
                    }
                }
            } else if is_v253 || interp != 0 {
                let dh = (st_hi[hi][sh] - st_hi[lo][sl]) * i64::from(interp);
                let dl = (st_lo[hi][sh] - st_lo[lo][sl]) * i64::from(interp);
                st_hi[m][s] = st_hi[lo][sl] + (dh / 100);
                st_lo[m][s] = st_lo[lo][sl] + (dl / 100);
            }
        }
    }

    // Pass 3: secondary offset fuse (+0x20)
    for m in (0..nmodes).rev() {
        let md = modes_data.checked_add((m as u64).checked_mul(0x38)?)?;
        let fv = ev.r64(md.checked_add(0x10)?)?;
        if fv != 0 {
            if let Some(off_fuse_va) = fv.checked_add(0x20).and_then(|a| ev.r64(a)) {
                if off_fuse_va != 0 {
                    let off_steps = decode_fuse(ev, qf, off_fuse_va, 1, true)?;
                    if off_steps != 0 {
                        for s in 0..nsubs[m] {
                            st_hi[m][s] += i64::from(fuse_step) * i64::from(off_steps);
                            if has_adj_mode[m] && mode_adj[m].max_floor_to_ceil != 0 {
                                st_lo[m][s] = st_hi[m][s] - i64::from(mode_adj[m].max_floor_to_ceil);
                            } else if is_v253 {
                                st_lo[m][s] = st_hi[m][s];
                            }
                        }
                    }
                }
            }
        }
    }

    // Pass 4: margins + /cpr*.bin + clamp + PMIC step ceiling round
    let mut out_hi = vec![0u32; nmodes];
    let mut out_lo = vec![0u32; nmodes];
    for m in 0..nmodes {
        let md = modes_data.checked_add((m as u64).checked_mul(0x38)?)?;
        let sub_arr = ev.r64(md.checked_add(0x30)?)?;
        let om = if margin_baked[m] { 0 } else { eff_open_margin[m] };
        let ov_uv = i64::from(lookup_override(ovs, rid, (m as u32) + 1)) * 1000;
        let last_s = nsubs[m] - 1;
        let last_sub = sub_arr.checked_add((last_s as u64).checked_mul(16)?)?;
        let cl = i64::from(ev.r32(last_sub.checked_add(8)?)?);
        let fl = i64::from(ev.r32(last_sub.checked_add(12)?)?);

        let v0 = (st_hi[m][last_s] + om + ov_uv).clamp(fl, cl);
        let v1 = (st_lo[m][last_s] + om + ov_uv).clamp(fl, cl).min(v0);
        let u0 = round_up_step(v0 as u32, pmic_step);
        let mut u1 = round_up_step(v1 as u32, pmic_step);
        if func_id != 2 && func_id != 4 {
            u1 = u0;
        }
        out_hi[m] = u0 / 1000;
        out_lo[m] = u1 / 1000;
    }

    Some(SinglePassTable {
        hi: out_hi,
        lo: out_lo,
        slt: out_slt,
        corners,
        rev,
    })
}

pub fn compute_cpr_plan(
    ev: &ElfView<'_>,
    root_va: u64,
    cpr_hash: String,
    qf: &QfpromStore,
    overrides: &[CprOverride],
    chip_ver: u32,
    foundry_id: u32,
) -> Option<CprPlanResult> {
    let counts = ev.r32(root_va.checked_add(0x08)?)?;
    let vvp_arr = ev.r64(root_va.checked_add(0x10)?)?;
    let rail_arr = ev.r64(root_va.checked_add(0x20)?)?;
    let en_arr = ev.r64(root_va.checked_add(0x28)?)?;
    let rail_cnt = (counts & 0xff) as u8;
    let en_cnt = ((counts >> 8) & 0xff) as u8;

    let is_v253 = detect_v253_engine(ev, vvp_arr, rail_cnt, chip_ver);
    let mut rails = Vec::new();
    let mut global_rev = 0u32;

    for target_rid in DISPLAY_ORDER {
        let mut rname: Option<String> = None;
        for i in 0..u64::from(rail_cnt) {
            let Some(rp) = rail_arr.checked_add(i * 8).and_then(|a| ev.r64(a)) else {
                continue;
            };
            if ev.r32(rp) == Some(target_rid) {
                if let Some(name_va) = rp.checked_add(8).and_then(|a| ev.r64(a)) {
                    if let Some(name) = ev.rstr(name_va, 24) {
                        if is_valid_rail_name(&name) {
                            rname = Some(name);
                        }
                    }
                }
                break;
            }
        }
        let Some(rname) = rname else { continue };

        let mut found_vvp = 0u64;
        for i in 0..u64::from(rail_cnt) {
            let Some(p) = vvp_arr.checked_add(i * 8).and_then(|a| ev.r64(a)) else {
                continue;
            };
            if ev.r32(p) == Some(target_rid) {
                found_vvp = p;
                break;
            }
        }
        if found_vvp == 0 {
            continue;
        }

        let Some(vcnt) = found_vvp.checked_add(4).and_then(|a| ev.r32(a)) else {
            continue;
        };
        if vcnt == 0 || vcnt > 8 {
            continue;
        }
        let Some(vlst) = found_vvp.checked_add(8).and_then(|a| ev.r64(a)) else {
            continue;
        };
        let Some(aging_ptr) = found_vvp.checked_add(0x10).and_then(|a| ev.r64(a)) else {
            continue;
        };

        let mut vp = 0u64;
        for j in 0..u64::from(vcnt) {
            let Some(e) = vlst.checked_add(j * 16) else {
                break;
            };
            if let (Some(ver_va), Some(cand_vp)) =
                (ev.r64(e), e.checked_add(8).and_then(|a| ev.r64(a)))
            {
                vp = cand_vp;
                if version_matches(ev, ver_va, chip_ver) {
                    break;
                }
            }
        }
        if vp == 0 {
            continue;
        }

        let mut found_en = 0u64;
        for i in 0..u64::from(en_cnt) {
            let Some(ep) = en_arr.checked_add(i * 8).and_then(|a| ev.r64(a)) else {
                continue;
            };
            if ev.r32(ep) == Some(target_rid) {
                if let Some(ver_va) = ep.checked_add(8).and_then(|a| ev.r64(a)) {
                    found_en = ep;
                    if version_matches(ev, ver_va, chip_ver) {
                        break;
                    }
                }
            }
        }
        if found_en == 0 {
            continue;
        }

        let Some(stock) = compute_rail_table(
            ev, qf, overrides, is_v253, foundry_id, target_rid, found_en, vp, aging_ptr, false,
        ) else {
            continue;
        };
        let Some(key7) = compute_rail_table(
            ev, qf, overrides, is_v253, foundry_id, target_rid, found_en, vp, aging_ptr, true,
        ) else {
            continue;
        };
        if stock.hi.len() != key7.hi.len() {
            continue;
        }

        if rails.is_empty() {
            global_rev = stock.rev;
        }

        let func_id = found_en.checked_add(4).and_then(|a| ev.r32(a)).unwrap_or(0);
        let step_uv = found_en
            .checked_add(0x20)
            .and_then(|a| ev.r16(a))
            .unwrap_or(0);

        let modes = (0..stock.hi.len())
            .map(|m| RailModeRow {
                idx: m,
                corner: key7.corners[m],
                vlvl: corner_to_vlvl(key7.corners[m], is_v253),
                stock_hi: stock.hi[m],
                stock_lo: stock.lo[m],
                key7_hi: key7.hi[m],
                key7_lo: key7.lo[m],
                slt_uv: key7.slt[m],
            })
            .collect();

        rails.push(ComputedRail {
            id: target_rid,
            name: rname,
            func_id,
            has_aging: aging_ptr != 0,
            step_uv,
            rev: stock.rev,
            modes,
        });
    }

    if rails.is_empty() {
        return None;
    }

    Some(CprPlanResult {
        is_v253,
        cpr_hash,
        global_rev,
        rails,
    })
}
