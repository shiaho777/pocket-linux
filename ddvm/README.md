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

## 当前边界

- 真实 kernelcache 的 XNU 引导调试尚未开始（缺 SPTM/TXM 相关路径与 RTKit 响应逻辑，需真机日志迭代）
- 显示走 FB blit（ANativeWindow），无 GPU 加速
- APFS 卷只读挂载在后续里程碑
