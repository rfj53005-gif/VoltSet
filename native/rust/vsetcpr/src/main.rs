// SPDX-License-Identifier: Apache-2.0
// Read-only Qualcomm XBL CPR + QFPROM fuse voltage plan calculator.

mod cprf;
mod elf;
mod qfprom;

use std::ffi::OsString;
use std::fs;
use std::io::{self, Write};
use std::path::Path;
use std::process::ExitCode;
use std::time::Instant;

use cprf::{compute_cpr_plan, find_cpr_elf_and_root, parse_cpr_bin_overrides, CprOverride};
use qfprom::{read_all_bounded, QfpromStore};

const MAX_XBL_BYTES: usize = 16 * 1024 * 1024;
const MAX_XCFG_BYTES: usize = 8 * 1024 * 1024;

fn read_sysfs_foundry_id() -> u32 {
    let Ok(text) = fs::read_to_string("/sys/devices/soc0/foundry_id") else {
        return 0;
    };
    let Some(tok) = text.split_ascii_whitespace().next() else {
        return 0;
    };
    tok.parse::<u32>().ok().filter(|&v| v <= 0xffff).unwrap_or(0)
}

fn parse_chip_ver(s: &str) -> u32 {
    if let Some((maj_s, min_s)) = s.split_once('.') {
        let maj_digits: String = maj_s.chars().take_while(|c| c.is_ascii_digit()).collect();
        let min_digits: String = min_s.chars().take_while(|c| c.is_ascii_digit()).collect();
        if let (Ok(maj), Ok(min)) = (maj_digits.parse::<u32>(), min_digits.parse::<u32>()) {
            if maj <= 15 && min <= 255 {
                return (maj << 16) | min;
            }
        }
    }
    0x20000
}

fn run<W: Write, E: Write>(
    args: &[OsString],
    foundry_id: u32,
    stdout: &mut W,
    stderr: &mut E,
) -> u8 {
    let t0 = Instant::now();
    if args.len() < 3 || args.len() > 5 {
        let _ = writeln!(
            stderr,
            "ERROR usage: cpr_rails_tool <xbl> <qfprom_file_or_dir|auto> [xbl_config] [soc_rev]"
        );
        return 2;
    }

    let xbl_path = args[1].to_string_lossy();
    let qf_path = args[2].to_string_lossy();
    let xcfg_path = args
        .get(3)
        .map(|s| s.to_string_lossy())
        .filter(|s| !s.is_empty() && s.as_ref() != "-");
    let chip_ver = args
        .get(4)
        .map(|s| parse_chip_ver(&s.to_string_lossy()))
        .unwrap_or(0x20000);

    let Some(qf) = QfpromStore::load(&qf_path) else {
        let _ = writeln!(stderr, "ERROR 无法读取 QFPROM 熔丝 ({qf_path})");
        return 1;
    };

    let Some(xbl) = read_all_bounded(Path::new(xbl_path.as_ref()), MAX_XBL_BYTES) else {
        let _ = writeln!(stderr, "ERROR 无法读取 XBL 分区 ({xbl_path})");
        return 1;
    };
    if xbl.len() < 4096 {
        let _ = writeln!(stderr, "ERROR 无法读取 XBL 分区 ({xbl_path})");
        return 1;
    }

    let Some((ev, root_va, cpr_hash)) = find_cpr_elf_and_root(&xbl) else {
        let _ = writeln!(stderr, "ERROR 当前 XBL 分区未找到匹配的 CPR 电压表结构");
        return 1;
    };

    let overrides: Vec<CprOverride> = if let Some(xp) = xcfg_path {
        read_all_bounded(Path::new(xp.as_ref()), MAX_XCFG_BYTES)
            .map(|buf| parse_cpr_bin_overrides(&buf))
            .unwrap_or_default()
    } else {
        Vec::new()
    };

    let Some(plan) = compute_cpr_plan(
        &ev,
        root_va,
        cpr_hash,
        &qf,
        &overrides,
        chip_ver,
        foundry_id,
    ) else {
        let _ = writeln!(stderr, "ERROR 未计算出任何有效电源轨电压表");
        return 1;
    };

    let engine = if plan.is_v253 { "v253" } else { "v251" };
    let elapsed_hdr = t0.elapsed().as_micros() as u64;
    let _ = writeln!(
        stdout,
        "CPR_OK version=2 engine={engine} chip_ver=0x{chip_ver:x} cpr_rev={} hash={} cpr_bin_entries={} qfprom_regions={} elapsed_us={elapsed_hdr}",
        plan.global_rev,
        plan.cpr_hash,
        overrides.len(),
        qf.regions.len(),
    );

    for rail in &plan.rails {
        let _ = writeln!(
            stdout,
            "RAIL id=0x{:x} name={} func={} aging={} step_uv={} modes={}",
            rail.id,
            rail.name,
            rail.func_id,
            if rail.has_aging { 1 } else { 0 },
            rail.step_uv,
            rail.modes.len(),
        );
        for m in &rail.modes {
            let _ = writeln!(
                stdout,
                "MODE id=0x{:x} idx={} corner={} vlvl={} stock_hi={} stock_lo={} key7_hi={} key7_lo={} slt_uv={}",
                rail.id,
                m.idx,
                m.corner,
                m.vlvl,
                m.stock_hi,
                m.stock_lo,
                m.key7_hi,
                m.key7_lo,
                m.slt_uv,
            );
        }
    }

    let elapsed_end = t0.elapsed().as_micros() as u64;
    let _ = writeln!(stdout, "CPR_END elapsed_us={elapsed_end}");
    0
}

fn main() -> ExitCode {
    let args: Vec<OsString> = std::env::args_os().collect();
    let mut stdout = io::stdout().lock();
    let mut stderr = io::stderr().lock();
    ExitCode::from(run(&args, read_sysfs_foundry_id(), &mut stdout, &mut stderr))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::qfprom::DEFAULT_QFPROM_BASE;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(tag: &str) -> PathBuf {
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "vsetcpr_main_{}_{}_{}",
            std::process::id(),
            tag,
            id
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn os_args(items: &[&str]) -> Vec<OsString> {
        items.iter().map(OsString::from).collect()
    }

    struct ElfBuilder {
        base_va: u64,
        data: Vec<u8>,
    }

    impl ElfBuilder {
        fn new(base_va: u64) -> Self {
            Self {
                base_va,
                data: Vec::new(),
            }
        }

        fn align(&mut self, align: usize) {
            while self.data.len() % align != 0 {
                self.data.push(0);
            }
        }

        fn push_bytes(&mut self, b: &[u8]) -> u64 {
            let va = self.base_va + self.data.len() as u64;
            self.data.extend_from_slice(b);
            va
        }

        fn push_cstr(&mut self, s: &str) -> u64 {
            let mut b = s.as_bytes().to_vec();
            b.push(0);
            self.push_bytes(&b)
        }

        fn push_u32_slice(&mut self, vals: &[u32]) -> u64 {
            self.align(4);
            let va = self.base_va + self.data.len() as u64;
            for v in vals {
                self.data.extend_from_slice(&v.to_le_bytes());
            }
            va
        }

        fn push_u64_slice(&mut self, vals: &[u64]) -> u64 {
            self.align(8);
            let va = self.base_va + self.data.len() as u64;
            for v in vals {
                self.data.extend_from_slice(&v.to_le_bytes());
            }
            va
        }

        fn build(mut self) -> Vec<u8> {
            if self.data.len() < 4096 {
                self.data.resize(4096, 0);
            }
            let phoff: u64 = 64;
            let data_off: usize = 128;
            let mut out = vec![0u8; data_off + self.data.len()];
            out[0..7].copy_from_slice(b"\x7fELF\x02\x01\x01");
            out[16..18].copy_from_slice(&2u16.to_le_bytes());
            out[18..20].copy_from_slice(&183u16.to_le_bytes());
            out[20..24].copy_from_slice(&1u32.to_le_bytes());
            out[32..40].copy_from_slice(&phoff.to_le_bytes());
            out[52..54].copy_from_slice(&64u16.to_le_bytes());
            out[54..56].copy_from_slice(&56u16.to_le_bytes());
            out[56..58].copy_from_slice(&1u16.to_le_bytes());

            let ph = &mut out[64..120];
            ph[0..4].copy_from_slice(&1u32.to_le_bytes());
            ph[4..8].copy_from_slice(&4u32.to_le_bytes());
            ph[8..16].copy_from_slice(&(data_off as u64).to_le_bytes());
            ph[16..24].copy_from_slice(&self.base_va.to_le_bytes());
            ph[24..32].copy_from_slice(&self.base_va.to_le_bytes());
            ph[32..40].copy_from_slice(&(self.data.len() as u64).to_le_bytes());
            ph[40..48].copy_from_slice(&(self.data.len() as u64).to_le_bytes());
            ph[48..56].copy_from_slice(&8u64.to_le_bytes());

            out[data_off..].copy_from_slice(&self.data);
            out
        }
    }

    fn build_golden_xbl_and_qfprom(is_v253: bool) -> (Vec<u8>, Vec<u8>, Vec<u8>) {
        let mut eb = ElfBuilder::new(0x1000_0000);
        let hash_va = eb.push_cstr("0123456789abcdef0123456789abcdef");

        // Version struct: chip_ver in [0x10000, 0x30000]
        let ver_va = eb.push_u32_slice(&[0, 0x10000, 0x30000]);

        // QFPROM fuse descriptors:
        // rev fuse at DEFAULT_QFPROM_BASE + 0x00: bits [3:0] = 2 (cpr_rev = 2)
        // volt fuse at DEFAULT_QFPROM_BASE + 0x04: signed 4-bit (sign bit = bit 3, mag = bits 2:0):
        //   raw 0b1010 = -2 steps -> -2 * 10000 uV = -20000 uV
        let mut rev_entry = [0u8; 16];
        rev_entry[0..8].copy_from_slice(&DEFAULT_QFPROM_BASE.to_le_bytes());
        rev_entry[8..12].copy_from_slice(&0u32.to_le_bytes());
        rev_entry[12..16].copy_from_slice(&0x0fu32.to_le_bytes());
        eb.align(8);
        let rev_arr_va = eb.push_bytes(&rev_entry);

        let mut volt_entry = [0u8; 16];
        volt_entry[0..8].copy_from_slice(&(DEFAULT_QFPROM_BASE + 4).to_le_bytes());
        volt_entry[8..12].copy_from_slice(&0u32.to_le_bytes());
        volt_entry[12..16].copy_from_slice(&0x0fu32.to_le_bytes());
        eb.align(8);
        let volt_arr_va = eb.push_bytes(&volt_entry);

        let mut volt_fuse_struct = [0u8; 16];
        volt_fuse_struct[0..8].copy_from_slice(&volt_arr_va.to_le_bytes());
        volt_fuse_struct[8..10].copy_from_slice(&1u16.to_le_bytes());
        eb.align(8);
        let volt_fuse_va = eb.push_bytes(&volt_fuse_struct);

        // Margin adjustment table: 1 entry (rmin=0, rmax=10, fmin=0, fmax=5)
        // open_margin = +12000, closed = 0, aging_deduct = +4000, slt_margin = -24000, max_floor_to_ceil = 60000
        let mut margin_entry = [0u8; 24];
        margin_entry[0] = 0;
        margin_entry[1] = 10;
        margin_entry[2] = 0;
        margin_entry[3] = 5;
        margin_entry[4..8].copy_from_slice(&12_000i32.to_le_bytes());
        margin_entry[8..12].copy_from_slice(&0i32.to_le_bytes());
        margin_entry[12..16].copy_from_slice(&4_000i32.to_le_bytes());
        margin_entry[16..20].copy_from_slice(&(-24_000i32).to_le_bytes());
        margin_entry[20..24].copy_from_slice(&60_000i32.to_le_bytes());
        eb.align(8);
        let margin_arr_va = eb.push_bytes(&margin_entry);

        let mut margins_hdr = [0u8; 16];
        margins_hdr[0] = 1;
        margins_hdr[8..16].copy_from_slice(&margin_arr_va.to_le_bytes());
        eb.align(8);
        let margins_va = eb.push_bytes(&margins_hdr);

        // Mode 0 fuses struct: +0x00 volt_fuse_va, +0x08 quot_fuse (non-zero if v253)
        let mut fv_struct = [0u8; 0x28];
        fv_struct[0..8].copy_from_slice(&volt_fuse_va.to_le_bytes());
        if is_v253 {
            fv_struct[8..16].copy_from_slice(&volt_fuse_va.to_le_bytes());
        }
        eb.align(8);
        let fv_va = eb.push_bytes(&fv_struct);

        // Subrow: interp=0, freq=600000, ceil=950000, floor=500000
        let sub_va = eb.push_u32_slice(&[0, 600_000, 950_000, 500_000]);

        // Mode data (0x38 bytes): vref=800000, margins_va, fv_va, nsubs=1, sub_va
        let mut mode_data = [0u8; 0x38];
        mode_data[0..4].copy_from_slice(&800_000u32.to_le_bytes());
        mode_data[8..16].copy_from_slice(&margins_va.to_le_bytes());
        mode_data[0x10..0x18].copy_from_slice(&fv_va.to_le_bytes());
        mode_data[0x28] = 1;
        mode_data[0x30..0x38].copy_from_slice(&sub_va.to_le_bytes());
        eb.align(8);
        let modes_data_va = eb.push_bytes(&mode_data);

        // Corner ID 10 (vlvl 96 on v251, 72 on v253)
        let modes_id_va = eb.push_u32_slice(&[10]);

        // Voltage plan struct (vp)
        let mut vp_struct = [0u8; 0x28];
        vp_struct[0] = 1; // nmodes
        vp_struct[8..16].copy_from_slice(&modes_id_va.to_le_bytes());
        vp_struct[0x20..0x28].copy_from_slice(&modes_data_va.to_le_bytes());
        eb.align(8);
        let vp_va = eb.push_bytes(&vp_struct);

        // vlst: (ver_va, vp_va)
        let vlst_va = eb.push_u64_slice(&[ver_va, vp_va]);

        // Aging struct: ag_rev = 1
        let aging_va = eb.push_bytes(&[1, 0, 0, 0, 0, 0, 0, 0]);

        // Build 8 rails so check_cpr_root rail_cnt >= 8 passes (includes CX=0x101, MX=0x100, VDDA=0x104, GFX=0x103)
        let rail_specs: [(u32, &str); 8] = [
            (0x104, "VDDA"),
            (0x103, "GFX"),
            (0x101, "CX"),
            (0x100, "MX"),
            (0x102, "LPI_CX"),
            (0x106, "MM"),
            (0x107, "MXC"),
            (0x108, "NSP"),
        ];

        let mut rail_ptrs = Vec::new();
        let mut vvp_ptrs = Vec::new();
        let mut en_ptrs = Vec::new();

        for (rid, name) in rail_specs {
            let name_va = eb.push_cstr(name);
            let mut r_struct = [0u8; 16];
            r_struct[0..4].copy_from_slice(&rid.to_le_bytes());
            r_struct[8..16].copy_from_slice(&name_va.to_le_bytes());
            eb.align(8);
            rail_ptrs.push(eb.push_bytes(&r_struct));

            // vvp struct: rid, vcnt=1, vlst_va, aging_va
            let mut vvp = [0u8; 0x18];
            vvp[0..4].copy_from_slice(&rid.to_le_bytes());
            vvp[4..8].copy_from_slice(&1u32.to_le_bytes());
            vvp[8..16].copy_from_slice(&vlst_va.to_le_bytes());
            vvp[0x10..0x18].copy_from_slice(&aging_va.to_le_bytes());
            eb.align(8);
            vvp_ptrs.push(eb.push_bytes(&vvp));

            // enablement struct: rid, func_id=2 (closed-loop), ver_va, rev_fuse(+0x10), pmic_step=4000(+0x20), fuse_step=10000(+0x24)
            let mut en = [0u8; 0x28];
            en[0..4].copy_from_slice(&rid.to_le_bytes());
            en[4..8].copy_from_slice(&2u32.to_le_bytes());
            en[8..16].copy_from_slice(&ver_va.to_le_bytes());
            en[0x10..0x18].copy_from_slice(&rev_arr_va.to_le_bytes());
            en[0x18..0x1a].copy_from_slice(&1u16.to_le_bytes());
            en[0x20..0x22].copy_from_slice(&4000u16.to_le_bytes());
            en[0x24..0x28].copy_from_slice(&10_000u32.to_le_bytes());
            eb.align(8);
            en_ptrs.push(eb.push_bytes(&en));
        }

        let rail_arr_va = eb.push_u64_slice(&rail_ptrs);
        let vvp_arr_va = eb.push_u64_slice(&vvp_ptrs);
        let en_arr_va = eb.push_u64_slice(&en_ptrs);

        // CPR root (0x38 bytes, 8-byte aligned)
        let counts: u32 = 8 | (8 << 8) | (4 << 16);
        let mut root = [0u8; 0x38];
        root[0x00..0x08].copy_from_slice(&hash_va.to_le_bytes());
        root[0x08..0x0c].copy_from_slice(&counts.to_le_bytes());
        root[0x10..0x18].copy_from_slice(&vvp_arr_va.to_le_bytes());
        root[0x20..0x28].copy_from_slice(&rail_arr_va.to_le_bytes());
        root[0x28..0x30].copy_from_slice(&en_arr_va.to_le_bytes());
        eb.align(8);
        eb.push_bytes(&root);

        // QFPROM bytes: [0..4]=2 (cpr_rev=2), [4..8]=0b1010 (-2 fuse steps)
        let mut qf = vec![0u8; 256];
        qf[0..4].copy_from_slice(&2u32.to_le_bytes());
        qf[4..8].copy_from_slice(&0x0au32.to_le_bytes());

        // CFGL v2 xbl_config with /cpr.bin overriding GFX (0x103) row 1 by -8 mV
        let mut xcfg = vec![0u8; 128];
        xcfg[0..4].copy_from_slice(b"CFGL");
        xcfg[4..6].copy_from_slice(&2u16.to_le_bytes());
        xcfg[6..8].copy_from_slice(&1u16.to_le_bytes());
        // Entry at offset 16: rel=64, sz=16, nlen=8 ("/cpr.bin")
        xcfg[16..20].copy_from_slice(&64u32.to_le_bytes());
        xcfg[20..24].copy_from_slice(&16u32.to_le_bytes());
        xcfg[40..44].copy_from_slice(&8u32.to_le_bytes());
        xcfg[44..52].copy_from_slice(b"/cpr.bin");
        // Override record at offset 64: rid=0x103, row=1, val=-8 mV
        xcfg[64..68].copy_from_slice(&0x103u32.to_le_bytes());
        xcfg[68..72].copy_from_slice(&1u32.to_le_bytes());
        xcfg[72..76].copy_from_slice(&(-8i32).to_le_bytes());

        (eb.build(), qf, xcfg)
    }

    #[test]
    fn usage_error_returns_exit_code_2() {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = run(&os_args(&["vsetcpr"]), 0, &mut out, &mut err);
        assert_eq!(code, 2);
        assert!(String::from_utf8_lossy(&err).contains("ERROR usage:"));
    }

    #[test]
    fn golden_v253_xbl_qfprom_and_xcfg_override_computation() {
        let root = temp_dir("golden_v253");
        let (xbl, qf, xcfg) = build_golden_xbl_and_qfprom(true);
        let xbl_p = root.join("xbl.bin");
        let qf_p = root.join("qfprom.bin");
        let xcfg_p = root.join("xbl_config.bin");
        fs::write(&xbl_p, &xbl).unwrap();
        fs::write(&qf_p, &qf).unwrap();
        fs::write(&xcfg_p, &xcfg).unwrap();

        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = run(
            &os_args(&[
                "vsetcpr",
                xbl_p.to_str().unwrap(),
                qf_p.to_str().unwrap(),
                xcfg_p.to_str().unwrap(),
                "2.0",
            ]),
            1,
            &mut out,
            &mut err,
        );
        assert_eq!(code, 0, "stderr={}", String::from_utf8_lossy(&err));
        let stdout_s = String::from_utf8(out).unwrap();
        assert!(
            stdout_s.contains("CPR_OK version=2 engine=v253 chip_ver=0x20000 cpr_rev=2 hash=0123456789abcdef0123456789abcdef cpr_bin_entries=1 qfprom_regions=1"),
            "stdout={stdout_s}"
        );
        // Base: vref 800000 - 2*10000 = 780000; + open 12000 + aging 4000 = 796000 (796 mV)
        // Stock lo: 796000 - 60000 = 736000 (736 mV)
        // Key7 hi: 796000 - 24000 = 772000 (772 mV), lo: 712000 (712 mV)
        assert!(
            stdout_s.contains("MODE id=0x104 idx=0 corner=10 vlvl=72 stock_hi=796 stock_lo=736 key7_hi=772 key7_lo=712 slt_uv=-24000"),
            "stdout={stdout_s}"
        );
        // GFX (0x103) has -8 mV override from /cpr.bin -> stock_hi=788, stock_lo=728, key7_hi=764, key7_lo=704
        assert!(
            stdout_s.contains("MODE id=0x103 idx=0 corner=10 vlvl=72 stock_hi=788 stock_lo=728 key7_hi=764 key7_lo=704 slt_uv=-24000"),
            "stdout={stdout_s}"
        );
        assert!(stdout_s.contains("CPR_END elapsed_us="));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn golden_v251_engine_uses_pakala_vlvl_map() {
        let root = temp_dir("golden_v251");
        let (xbl, qf, _) = build_golden_xbl_and_qfprom(false);
        let xbl_p = root.join("xbl.bin");
        let qf_p = root.join("qfprom.bin");
        fs::write(&xbl_p, &xbl).unwrap();
        fs::write(&qf_p, &qf).unwrap();

        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = run(
            &os_args(&["vsetcpr", xbl_p.to_str().unwrap(), qf_p.to_str().unwrap()]),
            1,
            &mut out,
            &mut err,
        );
        assert_eq!(code, 0, "stderr={}", String::from_utf8_lossy(&err));
        let stdout_s = String::from_utf8(out).unwrap();
        assert!(stdout_s.contains("engine=v251"), "stdout={stdout_s}");
        // Corner 10 maps to vlvl=96 on v251 (Pakala)
        assert!(
            stdout_s.contains("MODE id=0x104 idx=0 corner=10 vlvl=96 stock_hi=796 stock_lo=736 key7_hi=772 key7_lo=712 slt_uv=-24000"),
            "stdout={stdout_s}"
        );

        let _ = fs::remove_dir_all(&root);
    }
}
