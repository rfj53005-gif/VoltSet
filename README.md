# VoltSet · SM8850 OEM Set + Adreno GPU 降压与稳定性工具 (`v0.6.11`)

面向 **Qualcomm Snapdragon 8 Elite Gen 5 (`SM8850` / 6.12 Android 16)** 的纯本地 Root 降压、硬件限位分析、功耗监测与稳定性验证工具，同时提供 **Android 客户端 (Jetpack Compose)** 与 **KernelSU WebUI 模块 (`voltset-sm8850-ksu`)**。

> [!CAUTION]
> **仅限个人调试与研究。** 降压、超频或修改 `vendor_boot` GPU 频率电压表存在黑屏、死机、重启或无法开机的风险；**GPU 修改强烈建议先导出原厂备份，并确认设备已解除或处理好 AVB (`vbmeta`) 校验。**

---

## v0.6.11 变更

- **系统电源轨只读解析（CPR Rails / `vsetcpr`）**：新增只读 XBL / `xbl_config` / QFPROM CPRF 电源轨电压表解码与展示（支持 Android 客户端与 KernelSU WebUI 双端及跨端黄金契约校验）。
- **三大原生工具 Rust 重写**：`vsetns`、`vsetqpt`、`vsetcpr` 全部重写为零外部 crate 依赖的静态链接 `aarch64-unknown-linux-musl` Rust 二进制（16 KiB 页对齐），并在 SM8850 真机完成与原 C 版字节/协议对拍验证，新增 18 项宿主机 `cargo test` 单元测试（各 `Makefile` 仍保留 `c-fallback` 目标）。
- **稳定性与并发修复**：
  - 修复 `voltset.sh` 并发读取 `read_power_records` / `read_auto_restore` 时的排他锁冲突，改用 Android Toybox 兼容的 `flock -s -n` 有限重试循环。
  - 修复 Android 端功耗记录双写竞态（`Mutex` 串行化并提示错误）、WebUI 旁路写盘、`LiveTelemetryHub` 启动竞态，以及 GPU 本机基线非原子/主线程 I/O 问题；补全 `ksu-module/customize.sh` 的 `vsetcpr` 权限。
- **架构与源码模块化重构**：统一 Kotlin (`DeviceSnapshotAssembler`) 与 JS (`applyBaselineToSnapshot`) 的快照与基线重算管线；拆解 `VoltSetViewModel` 与三大 Compose 页面（`VoltageScreen` / `GpuEditorScreen` / `SetsScreen`）并共享图表原语；将 KSU WebUI 拆分为 `ksu-module/webroot/src/` 源码模块并新增确定性打包脚本 `scripts/bundle-webui.mjs`。

## v0.6.10 变更

- Android 和 KernelSU WebUI：SDAM 看似 Set 1，但 SCMI 无法区分跨漂移档位时，不再自动或手动保存原厂基线。已有基线不会被自动改写或清除。
- Android 电压页和悬浮窗：供电轨按簇显示，逐核只显示负载和在线状态；没有读数不再当作休眠。

## v0.6.9 变更

- Android 和 KernelSU WebUI：SCMI 无法唯一识别运行档位时明确标注，不再仅凭该结果提示重启（#6）。
- SDAM 显示 Set 1、但 SCMI 仍指向降压档时，可以手动重新暂存 Set 1。是否恢复要在重启后核对；矛盾数据不能保存为原厂基线（#3、#5）。
- 区分可识别的零偏移档位和无法解析的调压表；零偏移候选并列时不再用提示值确认档位（#2、#8）。
- 明确 SM8750 SCMI 只读监测与 CPU OEM Set 调压的支持范围（#4）。

## CPU 调压支持范围

| 设备 / 状态 | 结论 |
|---|---|
| SM8850，且固件提供有效的 OEM Set 调压表及对应内核接口 | 以应用中的兼容性报告为准；支持读取 SCMI 不代表档位已生效。 |
| SM8750（例如红魔 10 / NX789J） | 不在本项目的 CPU OEM Set 调压支持范围内。包中提供的 SM8750 SCMI 模块用于**只读监测**，不会提供 `qcom_voltage_adj` 或新增原厂电压档位。 |
| 任意平台上没有对应内核接口，或有效调压表确认全为 0 mV | 不要强制切换档位。显示的 Set 编号、可读的 SCMI 或兼容性提示，都不是 CPU 已降压的证据。 |

遇到兼容性问题，请提供设备代号、系统版本、VoltSet 版本及脱敏诊断报告。**无需尝试写入档位或刷入其他机型的固件来复现。**

---

## 核心功能 (`v0.6.11`)

### 1. CPU OEM Set 1–7 切换与双核簇实时频压解析
- 通过 `XBL/PDP -> PMK8850 SDAM2 (0x7151) -> pdp_cdb OEM Set 1–7` 实现免刷 `pdp` 分区的官方降压档位切换（切换需重启生效）。
- 自动提取并解码：
  - **`pdp_cdb`**：7 组 OEM Set 规则（`ALL` / `FREQ` / `PSTATE`、`cx_mv` / `mx_mv`）及 `OVERRIDE` 锁定检测与 SHA-256 指纹。
  - **`pdp` (`CFDB v3`)**：自动按本机 `Set 1` 基线匹配双核簇 PDP0 / PDP1 的硬件 `floor` / `ceil` 限位表，预估各 Set 在本机芯片体质下的实际有效降压范围。
  - **SCMI 计划电压读取与交互式平滑频压曲线**：优先直读内核 `debugfs/energy_model`（零 `.ko`、全内核通用），不支持时自动切换匹配 `kmi` / 4K/16K 页大小的内嵌内核模块；客户端内置 **小核 PDP0 / 大核 PDP1 全频点平滑拟合曲线**，支持 **频压曲线 (`mV`) / 降压差值 (`ΔmV`) / 硬件限位 (`[floor, ceil]`)** 三视图切换与逐档底线余量点选。
  - **`cdt` Key 7 检测**：识别工业测试档 (`SLT+ACD`)，防止与 OEM Set 叠加造成过度欠压。
  - **CPRH 老化熔丝校准 (`QFPROM`)**：结合 `socinfo` 与老化熔丝位判断芯片长期老化裕量与飘移趋势。
  - **系统电源轨只读解析（`vsetcpr` / CPR Rails）**：基于 XBL、`xbl_config` 与 QFPROM 熔丝只读解析系统各供电轨电压表（`stock` / `Key 7` / `SLT` 偏移），供参考核对。

### 2. CPU 稳定性压测与异常重启诊断 (`CpuStress`)
- 应用内置 **CPU 确定性压测引擎**：
  - **单核峰值 (`SINGLE_CORE`)**：锁定单线程高压验证大核/峰值频点。
  - **全核持续 (`ALL_CORES`)**：多线程并发计算与浮点/位运算校验和比对，捕捉静默计算错误。
  - **突发变频 (`BURST_SWITCH`)**：计算与短暂空闲交替触发高频↔低频电压瞬变。
- 支持 **温度保护**（`PowerManager.THERMAL_STATUS_SEVERE` 自动熔断）与 **QPT 功耗联动统计**。
- 自动采集并警告上次启动 **`boot_reason`**（如 `kernel_panic` / `watchdog`）与 **`/sys/fs/pstore` 崩溃日志**，帮助快速定位极限降压导致的异常重启。

### 3. QPT 原生流式功耗监测与温度追踪 (`vsetqpt`)
- 内嵌 `arm64-v8a` 静态 Rust 原生采样器 **`vsetqpt`**（基于 `CLOCK_BOOTTIME`、内核 sysfs 与私有 mount namespace 下的 PMIC regmap）：
  - 毫秒级流式采集 `cpu-m` / `cpu-l` / `gpu` / `nsp` 电源轨功耗（能量寄存器优先，`power_uw` 自动兜底）。
  - 同步采集 **CPU 双簇实时频率** 与 **SoC/CPU 热敏温区温度 (`TEMP_CPU_MC`)**。
  - Android 客户端与 KernelSU WebUI 均支持 **实时功耗曲线 (Sparkline)** 与 **双端互通的 Set 1–7 历史功耗记录**（12 列 CSV 持久化，向后兼容旧 9 列格式）。只有 SCMI 唯一匹配且与当前档位一致时才允许按 Set 归档；仅有 SDAM、依赖提示消歧、存在冲突或因 CDT Key 7 无法核对时仍可查看功耗。

### 4. Adreno GPU `vendor_boot` 编辑器与 GLES3 压测 (`GpuEditor`)
- 解析并修改 `vendor_boot` 中的设备树 `qcom,gpu-pwrlevels-*` 频率、Corner Voltage Level 与 ACD 校准档位：
  - **按机型/DTB 保存与恢复本机原厂基线 (`GpuBaselineStore`)**，与参考数据库共同对照，并提供 **交互式 GPU 频压拟合曲线**（纵轴全频点 MHz、横轴 GFX 电压档/数值双视图切换、平滑拟合曲线 + 实测散点 + 降压阴影带与逐档点选对比）。
  - **单档与批量降压 (`shiftBinVoltage`)**：支持全频段或仅高频段整体升降 Corner 阶梯，并自动维持电压单调递减与 Corner 边界钳位。
  - **安全导出与一键备份原厂分区**：导出前检测 **AVB (`AVB0`) 签名脚注** 与目标分区 / 存储剩余空间，并展示导出镜像的 **SHA-256 校验值**。
  - **内置 GLES3 Vulkan/Shader 重载压测 (`GpuStress`)** 与热状态监测。

### 5. KernelSU WebUI 模块与双端互通
- 提供独立可用的 KernelSU / APatch WebUI 模块（`ksu-module`）：
  - **开机自动写入（可选）**：写入前核对 `pdp_cdb` SHA-256 指纹与 CDT 状态。检测到指定异常重启原因（如 `panic` / `watchdog`）或匹配的 pstore 崩溃记录时，会跳过本次写入并尝试关闭自动写入。**不会自动回退到 Set 1**，也不保证在系统无法启动时提供保护。
  - **手动还原 Set 1**：在同一把锁内先关闭共享的自动写入配置，再暂存 Set 1；关闭未确认时不写入，暂存失败时不会重新开启旧配置。实际档位需在重启后核对。
  - Android 与 WebUI 共用 `/data/adb/voltset/persistent/` 下的 `auto-restore.conf` 与 `power-records.csv`。
  - 支持在应用内一键导出脱敏 **诊断信息 ZIP 包 (`DiagnosticExporter`)**。

---

## 目录结构

- [app/](app/) — Android 客户端源码（Kotlin + Jetpack Compose + Unit Tests）
- [app/src/main/assets/backend/voltset.sh](app/src/main/assets/backend/voltset.sh) — 核心 Root POSIX `/system/bin/sh` 后端脚本
- [native/rust/](native/rust/) — 零外部依赖 Rust 原生工作区（`vsetns` / `vsetqpt` / `vsetcpr`，静态交叉编译至 `aarch64-unknown-linux-musl`）
- [native/qpt/](native/qpt/)、[native/vsetns/](native/vsetns/)、[native/cpr_rails/](native/cpr_rails/) — 原生二进制构建入口、`prebuilt/arm64-v8a/` 产物与 C 回退源码/安全测试
- [ksu-module/](ksu-module/) — KernelSU WebUI 模块（`webroot/src/` 源码模块 + 打包产物 + `boot-completed.sh` + Node 测试）
- [shared-fixtures/](shared-fixtures/) — Android Kotlin 与 WebUI JS 跨语言黄金契约测试样例（状态快照与 CPR Rails）
- [scripts/bundle-webui.mjs](scripts/bundle-webui.mjs) — 零依赖 WebUI 确定性打包与 `--check` 一致性校验脚本
- [scripts/build-ksu-module.sh](scripts/build-ksu-module.sh) — KernelSU ZIP 打包脚本（统一读取 [version.properties](version.properties)）

---

## 构建、测试与打包

版本统一由根目录 [version.properties](version.properties) 管理。

### 1. 编译原生 `arm64-v8a` 二进制（Rust，静态链接）
需要安装 Rust `aarch64-unknown-linux-musl` 目标（含 `rust-lld`）：
```bash
make -C native/vsetns -B
make -C native/qpt -B
make -C native/cpr_rails -B
# 或直接构建整个 Rust 工作区：
cargo build --manifest-path native/rust/Cargo.toml --release --target aarch64-unknown-linux-musl
```
如需回退 NDK C 构建，可设置 `ANDROID_NDK_HOME` 后在对应目录执行 `make c-fallback`。

### 2. 运行全套验证测试
```bash
# 1) Shell 后端与 KernelSU 脚本语法检查
sh -n app/src/main/assets/backend/voltset.sh
sh -n ksu-module/boot-completed.sh ksu-module/action.sh ksu-module/customize.sh ksu-module/uninstall.sh
bash -n scripts/build-ksu-module.sh

# 2) WebUI 源码打包一致性校验
node scripts/bundle-webui.mjs --check

# 3) Rust 原生工具宿主机单元测试 & C 参考安全测试
cargo test --manifest-path native/rust/Cargo.toml
python3 native/cpr_rails/test_cpr_rails_tool.py

# 4) Node.js 跨端核心一致性 + 后端行为 + WebUI DOM 测试
node --test ksu-module/test/core.test.mjs ksu-module/test/backend.test.mjs

# 5) Android JVM 单元测试、Release APK 构建与 Release Lint
./gradlew :app:testDebugUnitTest :app:assembleRelease :app:lintRelease --console=plain
```

### 3. 打包 KernelSU WebUI 模块
```bash
./scripts/build-ksu-module.sh
# 输出产物：build/ksu/VoltSet-KSU-v0.6.11.zip（文件名随 version.properties 自动更新）
```
