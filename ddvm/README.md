# ddvm

第二个执行后端：把 DarwinDroid 的 ARM64 软件虚拟机引擎引入 PocketLinux，用于引导用户自备的 macOS ARM64 kernelcache（PRoot 无法运行 Darwin 用户态）。

## 组成

- `src/main/cpp/` 引擎（来自 DarwinDroid native/，去除 Alpine 启动 hook 层）：ARM64 解释器 + SoftMMU + GIC-400/UART/FB/Input/VirtIO-Blk 设备 + FDT + 实验 JIT
- `src/main/cpp/darwin/` Darwin 引导器：Img4/IM4P 解析、LZVN 解压（自 lzfse，Apple BSD-3）、Mach-O 段装载、boot_args 与 ADT（Apple 设备树）构建
- `src/main/java/dev/pocketlinux/ddvm/DdVm.kt` JNI 封装

## 产品形态

内置渠道是"用户自备内核 + 用户自备系统卷"：App 内导入 kernelcache（IM4P），引擎负责引导。kernelcache/macOS 框架/固件不进仓库与 release。

## Host 回归

```bash
bash ddvm/tools/check.sh
```

14 个 guest 测试 + 快照 + 引导器自测（合成 Mach-O/IM4P 全链路）。

## M3 能力（vmapple 对齐）

- SoftMMU 粒度化：TCR.TG0/TG1 驱动 4K/16K/64K 走表，含 16K 专属 L0/L1 几何与回归 guest（mmu16k roundtrip 断言）
- PAC 族（PACIA/PACIB/AUTIA/AUTIB/XPACI/XPACD 等）与 cache 维护指令（DC CVAP/IC IVAU/HINT 族）no-op 化，DCZID_EL0 报告 64B
- bdif 后门块设备（对齐 QEMU hw/vmapple/bdif.c）：root/aux 双卷、vblk DMA 读写协议，host 单测覆盖

## M4 能力（XNU 引导面）

- 设备面：AIC 占位控制器（ADT reg 0x090A0000，读 0=无挂起）、apple-aes 骨架（key slot + 命令完成 IRQ）
- CPU 身份：MIDR_EL1 报告 Apple implementer (0x610F0220)，ID_AA64PFR/MMFR 系列对齐 Apple 虚拟形态
- boot_args/ADT：ADT 以 FDT 二进制（0xd00dfeed）打包，自测断言 boot_args 内存字段与 devtree 指针一致性
- App 链：导入即建 root.img 空卷，会话启动 attachBdif(root) → darwinSetup

## M5 能力（全链 e2e）

- 端到端压测：合成 IM4P/Mach-O（LC_SEGMENT_64 带 section、LC_UNIXTHREAD entry）经 booter 解析、
  段装载、boot_args/ADT 构建后直载引擎执行，断言 guest UART 输出与 HALT 退出
- booter 修复：IM4P payload 边界（pend 少加 16B 头）、kernel_entry 转物理地址
  （load_base + entry - min_addr）、section 字段偏移（addr@+32/size@+40/offset@+48）

## M6：真实内核里程碑

从 Apple 公开 CDN 对本机机型（Mac16,7）的 Restore IPSW 用 HTTP Range + zip 中心目录远控提取
`kernelcache.release.vma2`（vmapple2 形态 ARM64 内核，22MB 压缩 / 78MB Mach-O），经
DER/IM4P/bvx2(LZFSE) 解链还原裸内核后直载引擎：

- 真实 XNU 已在解释器中执行 2290 万条指令，跨越 MMU 开启与页表切换点
- 修复 5 处引擎缺陷：L2 表级 10bit 走查错误、TG0/TG1 粒度编码表混用（0b10 对 TG0 是 16K、
  对 TG1 是 4K）、16K 权威几何（L1/L2/L3 各 11bit：VA[46:36]/[35:25]/[24:14]）、
  block shift 按 granule×level 重建、HVC#0 返回 0、RET 家族（含 RETAA/RETAB）用 x30
- `real_kc_test.cpp`（host 工具）保留真实内核引导调试入口：DER 解析 → lzfse 解码 → darwin_setup

## M7：PAC 全家族语义修复（auth=strip）

真实 XNU 大量使用 ARMv8.3 PAC（实测 trace：PACIBSP×73、RETAB×68、BLRAA×87），
此前 PAC 指令被 no-op 化，签名后的指针带着脏 top byte 流入取指/访存，把内核
困死在 RETAA/RETAB 返回后的取指循环。本里程碑引入 **auth=strip 模型**：
`pac_strip()` 剥掉 top byte（PAC 字段）并按 bit55 回填符号位，幂等于干净指针；
签无验证（PAC 签名变体保持 copy/no-op），验签即剥位，sign→auth 往返无损。

- 控制流：RETAA/RETAB 跳转前剥位；新增 BRAA/BRAAB/BLRAAZ 处理（此前落 Inval），
  BLRAA/BLRAB 目标剥位；fetch 的 x30 恢复路径同样剥位
- DP 家族（0xDAC1）：XPACI/XPACD 无条件剥位（此前 bit10 判定漏掉 XPACI）；
  Z 形（PACIZ/AUTIZ，无 Rn 字段）改从 Rd 自身取值（此前读 x31 恒 0，销毁指针）；
  补 PACGA（copy 语义）
- 提示空间：AUTIASP/AUTIBSP/AUTIAZ/AUTIBZ 剥 x30，AUTIA1716/AUTIB1716 剥 x17，
  XPACLRI 剥 x30（这些指令与 WFI/NOP 同处 hint 块 0xFFFFFC1F，必须并入处理）
- 数据通路：`Cpu::ld/st` 与 `Mmu::translate` 入口剥位——脏指针的数据访问不再
  被 `looks_bogus_ptr` 静默吞零（一类隐藏数据损坏）
- 解码顺序修正：DP-PAC 块移到 0x5AC（REV/CLZ）块之前（XPACI 的位型被其遮蔽）；
  补普通 RET 解码（`0xD65F03C0` 因 Rn=30 被掩码滤掉，此前直接 Inval）
- JIT 防雷：`is_unsafe()` 加入 PACGA、DP-PAC、hint 空间 PAC——native 块内的
  PACIASP 会签掉 trampoline 的 x30，让块终止符 BR x30 跳飞
- 回归：新增 `gen_pac_guest.py`（P/O/K/S/D/B 六项检查 + BRAA 自环毒证），
  `check.sh` 16 项全绿；`jit_unsafe_test.cpp` 增加 14 条 PAC 测试向量

真实内核验证（`real_kc_test` + 本地 vma2 kernelcache）：修复前内核困死在
WFE 等事件自旋环（insns≈3500 万，x1 可见 PAC 脏指针）；修复后不再停摆，
推进至未实现的 SIMD three-same 指令缺口（pc=82c59cf4）。

## M7.5：SIMD 补齐第一波（XNU strlen 路径）

按真实内核实际使用面补齐向量指令（编码全部经 clang 交叉验证）：

- Across-lanes 归约：{S,U}MINV / {S,U}MAXV / ADDV——结果写入 Vd 低元素，
  不是通用寄存器（UMINV 0x6E31A801 即 XNU strlen 内联的核心指令）
- Three-same 位运算组：AND/BIC/ORR/ORN（U=0）、EOR/BSL/BIT/BIF（U=1），
  按 U+size 分派；BSL/BIT/BIF 语义用 Apple 硬件实测校准
- Three-same 比较/最值组：CMGT/CMHI、CMGE/CMHS、CMEQ/CMTST、SMAX/UMAX、
  SMIN/UMIN
- FMOV (general)：GPR↔标量 FP 原位拷贝，含 v.d[1] 高半形式（低半保留）
- 回归：新增 gen_simd_test.py（12 条 SIMD 单元测试），check.sh 全绿

真实内核影响：XNU 越过 M7 的 UMINV 缺口，strlen 内联循环（UMINV+CMHI+FMOV）
完整执行；后续在异常返回路径出现栈上返回地址损坏（pc=5 停摆），需要 M8 的
内存写追踪基建定位——与 SIMD 编码映射无关（12 条单元测试全对）。

## 当前边界

- 真实 XNU 在 strlen 之后的异常返回路径出现栈损坏，需 M8 内存写追踪定位
- 显示走 FB blit（ANativeWindow），无 GPU 加速
- APFS 卷只读挂载在后续里程碑
