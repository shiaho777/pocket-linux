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

## M8 wave 3：BR/RET 解码修复（0x50 SP 错位根因）

wave 2 取证把"0xA 污染 x29"定性为深层 callee 复用已释放帧（SP 系统性偏低），
但真正的 bug 在解码器：分支寄存器组用了 lumped mask 并把 Rn 硬编码为 30，
于是任何 `br xN / ret xM`（N,M≠30）都跳到 x30。真实 XNU 用 `br x16`
（d61f0200，jump-table 分发）时直接落回调用者返回地址，而 callee 的
`sub sp,#0xF0` 尚未恢复——调用者以后续错位的 SP 做 `ldp x29,x30`，
读到垃圾返回地址跳进栈零区（Inval fault @ 栈地址）。同批修复：

- BR/RET 按真实 Rn 跳转；BRAAZ/BLRAAZ（d61f0a1f/d63f0a1f，此前直接 Inval）
  补齐 strip 语义；RETAB（d65f0fff）与 RETAA 的 bit11:10 差异导致旧 mask
  只命中 RETAA，一并修正（FFDF 系 BRAA/BLRAA 本就正确，不动）
- 回归：新增 gen_br_guest.py（br/blr/ret x16/braaz/blraaz/retab/retaa
  七项，`br.bin` 期望 `BLRTAYZOK`），check.sh 19 项全绿
- JIT 无并行 bug：`is_unsafe` 对 0xD6 分支组整体回退解释器

真实内核影响：不再 fault，直接推进到 `82ca9494` 的 WFE 停车循环
（insns≈34.6M，`wfe;b .` 等中断），从"崩溃"变为"等待"——下一步是
M8 剩余项：确认它在等哪路中断（timer/AIC）并让其唤醒。

## M8 wave 4：中断交付链路修复 + 真实停车点定性（不是中断问题）

先把"确认它在等哪路中断"当成可证伪的命题来做：给引擎补全整条
中断交付链路并逐项回归，再用全插桩的真实内核运行来定位等待源。
结论是**反直觉的**——等待的既不是 timer 也不是 AIC。

### 修复（引擎缺陷，逐条回归）

- **AIC 桥掩码不门控**：XNU 只用 AIC 的 MASK_SET/CLR 配置中断，从不写
  GICD ISENABLER，因此共享 GIC 核的 `en_` 永远是 0，任何线路都无法
  `pending()`。现在 AIC 的 MASK_CLR→`gic.enable()`、MASK_SET→`disable()`；
  `ack()`/`pending()` 先查掩码再转发；`bind_gic` 时强制打开 XNU 从不写的
  GICD/GICC 全局使能。
- **WFE 是 no-op**：WFI 有时间快进但 WFE 没有。两者统一为"快进到下一个
  已编程的 timer 比较值"——只有 `cntp/v_ctl` 使能且非掩码、且 `cval>now`
  才算真实 deadline（无期限时保持时间不动，退化为轮询），避免无脑快进
  把紧超时循环瞬间催爆、把真正的停车点淹没在海量同 PC 采样里。
- **CNTPCT 只随批跑 +256**：guest 读 CNTPCT 看不到时间前进，延时循环
  要么瞬间超时要么永不到期。改为**条件式惰性推进**：读 CNTPCT/CNTVCT 时
  若 CNTP 已使能则按 `128/insn` 推进（已使能才推进，防止 cval=0 未布防的
  计时器在启动时就误触发线路）。
- **ICC 组使能从未门控**：`take_irq` 只查 `gic->pending()`，无视
  `ICC_IGRPEN1_EL1`/`ICC_PMR_EL1`——guest 未使能时也会送中断。现在
  `take_irq` 要求 v3 sysreg 组使能或 v2 GICC CPUIF 使能（两者任一），
  且 PMR 非 0。
- 工具：`tools/fetch_real_kc.py`（HTTP Range + zip64 中心目录远控提取
  `kernelcache.release.vma2`，无需整包 18GB IPSW）；观测口 `DD_SMC_TRACE`/
  `DD_AIC_TRACE`/`DD_TMR_TRACE`/`DD_MMIO_TRACE`；回归 `gen_aic_guest.py`
  （AIC 布防 line 30 → WFE 停车 → 计时器中断唤醒 → EVENT ack 出 30，
  `aic.bin` 期望 `A30`）。check.sh 20 项全绿。

### 取证定性（真实 vma2 kernelcache，全插桩）

`wfe;b .` 停车点确认是 `machine_idle` 空转。但真实运行给出四个决定性事实：

1. **全程 0 次 timer 写**（CNTP_CVAL/CTL/TVAL、CNTV_*、CNTKCTL 全空）
2. **全程 0 次 ICC 使能写**（ICC_IGRPEN1_EL1 从未置位）
3. **全程 0 次设备 MMIO**（AIC/UART/RTC 都没碰）
4. **UART 和 framebuffer 全空**（FB 只有引擎的 `0x12` 背景填充，无启动日志；
   `-v` 横幅从未输出）

也就是说 XNU **从未配置计时器、中断控制器或 console**，却走到了
`machine_idle`。这不是"等某路中断"，而是 **bootstrap 线程在
时钟/平台/console 初始化之前就阻塞，CPU 掉入 idle 且没有任何已布防的
事件能把它调度回来**。合成 AIC guest 已证明中断交付端到端正确——
瓶颈在更上游。

### 下一里程碑方向（从"中断"转向"bootstrap 取证"）

- 为什么 bootstrap 线程在 console/clock 初始化前阻塞：怀疑 ADT 过简导致
  XNU 的 console/serial/platform attach 失败（无 serial 驱动 → kprintf 无输出
  → 看不到启动阶段）。先让 XNU 的早期 console 起来（补齐 ADT 的
  serial/interrupts/clocks 属性，或确认它用 vc 还是 serial）。
- 计时器中断的 FIQ 形态：Apple 平台计时器走 AIC FIQ 而非 IRQ，
  `take_irq` 目前只处理 IRQ 路径。

## M8 wave 5：真正阻塞点定位 —— Apple vmapple vendor hypercall

wave 4 的"bootstrap 阻塞"方向继续取证，对照 QEMU `hw/vmapple/` 权威源
（bdif.c/aes.c/cfg.c 正是我们已建模的设备）后发现**真正的卡点不是
console/ADT，而是一个未实现的 vendor hypercall**。

### 发现链

1. QEMU vmapple 用 **GICv3**（dist `0x10000000`/redist `0x10010000`）+
   PL011@`0x20010000`，走标准 PSCI-over-HVC，**不实现任何 vendor hypercall**；
   设备树由固件（AVPBooter）构建，QEMU 不装载 DTB。我们的 booter 即此固件。
2. 但真实 XNU 全程发起两个 **Apple vmapple vendor hypercall**
   `0xC1000000`（早，~20K insns）与 `0xC1000001`（晚，~35M）——这是 XNU 的
   paravirt（Hypervisor.framework guest）通道，PSCI 范围之外。
3. 引擎原 HVC 处理对**任何 HVC#0 一律返回 0（成功）**，不管 fid。

### 可证伪实验（决定性）

- 对 vendor fid 返回 **-1（不支持）**：XNU 在 `c1000000` 调用点 `82c58340`
  **立即停车**（仅 7.7M insns），停车前唯一动作是**整屏 framebuffer 写满
  （4608/4608 qword，vc 清屏）** → XNU **依赖**该服务。
- 恢复返回 **0（成功）**：XNU 用 paravirt 路径推进到 `machine_idle`（35.3M），
  但服务实际没实现 → 空等。→ M6 的"HVC#0 返回 0"让它走得最远是对的，但
  属于"假成功"。

### 协议轮廓（已逆向）

反汇编两个调用点给出硬证据：

- **c1000000 @82c5833c**：紧邻 `TTBR0_EL1`/`VBAR_EL1` 写入之后，属**超早期
  hypervisor 握手**。`hvc; cbnz x0, .` —— 返回非零即原地自环（这正是返回
  -1 时 XNU 停在 `82c58340` 的原因）。参数 `a2=0x80848000/a3=0x80840000`
  指向**页表区**：`0x80840000` 内是表描述符 `0x80848003`（bits[1:0]=0b11，
  指向下一级页表 0x80848000）；对 0x80848000 的写观测证实里面填的是
  ARM64 块描述符（`0x4000008…0601`，2MB 步进）。→ **内存管理/页表的
  paravirt 握手，不是 console 环**。
- **c1000001 @82e0c724**：成功后把两个参数存入全局变量，同属握手。

即：vendor hypercall 必须返回 0（否则 XNU 立即停车），返回 0 则 XNU 继续。
它与 FB console 有耦合（返回 0 时 XNU 走 paravirt、跳过 FB 清屏），但缓冲
语义是页表而非 console 环。M8 wave 5 初稿将其混为一谈，已更正。

### console 是独立未解问题

与 hypercall 分开：**kprintf 全程零输出**。用 `DD_MMIO_TRACE`（现改为
"每设备首次触碰"低开销日志）跑完整 35M 指令，XNU 对设备的全部触碰是
**一次 fbmem 读**（连一次写都没有），另加两个 HVC 握手——即**从未初始化
任何设备寄存器**。然而二进制里确有同步 UART 路径（`WARNING: Forcing uart
driver to output synchronously … 'drain_uart_sync' boot-arg`）——console
通道存在，只是从未激活。

## M9a：console 失声根因 —— XNU 在 DT 解析阶段 panic（serial init 之前）

wave 5 把"console 未激活"当成 XNU 懒得上设备，但 M9a 反汇编真实停车函数后
**彻底改写了结论**：`82ca9494` 的 `wfe;b .` 不是 `machine_idle`，而是
**`panic()` 的早期停车路径**（"Kernel panicked very early before serial
init, spinning forever…"）。XNU 早就 panic 了，panic 又发生在 serial init
之前，所以连 panic 消息都打不出来——这就是"kprintf 全程零输出、0 次设备
MMIO"的真正原因，与 console/中断/设备都无关。

### 根因链（硬证据）

1. 反汇编停车点：函数依次调 `kprintf("panic: %s",…)` 和
   `kprintf("Kernel panicked very early before serial init…")`，然后
   `bl → wfe;b .` 死循环 → 是 `panic()` 的早期停车。
2. panic 格式串（x19）：`Device tree pointer outside of device tree region:
   pointer %p, DTEnd %lx @device_tree.c:65`（`pexpert/gen/device_tree.c`
   的 `assert_in_dt_region`）。
3. 栈上 vararg 区：`p=0x90c1002c`、`DTEnd=0x84c10958`、`"device_tree.c"`、
   行号 `0x41=65` —— 指针 `p` 落在 `[deviceTreeP=0x84c10000, DTEnd]` 之外。
4. **排除 ADT 结构 bug**：用与 XNU `next_prop/skipTree` 完全一致的 walker
   校验我们的 ADT（`build_adt` 产物），全程无越界 —— 结构合法。
5. **机制**：`pe_init.c` 的 `PE_slide_devicetree(slide)` 把
   `deviceTreeHead = deviceTreeP + slide`（KASLR slide≈`0xC000000`）。
   XNU 算出的 DTEntry 是滑动 VA（`0x84c10000+0xC000000+0x2c=0x90c1002c`），
   但首个 `SecureDTInit` 的 region 基准仍是物理 `0x84c10000` ——
   **VA 指针 vs 物理基准，region 校验必挂**。
6. **实证确认**：运行时把 `boot_args->deviceTreeP` 从 `0x84c10000` 补丁成
   `0x90c10000`（dt_pa+slide），XNU **越过 DT 解析 panic**，推进到
   `machine_routines.c` 的 `_enable_timebase_event_stream` panic（一个更晚
   的时基/事件流阶段）。

### 顺带修复（本轮已验证）

- **boot_args Video 结构体布局错位**：XNU `Boot_Video` 是 6 个 `unsigned long`
  （`v_baseAddr` 在 offset 40），我们的旧布局把 `video_base` 放在最后
  （offset 64），XNU 会读出野帧缓冲基址。已按 `pexpert/arm64/boot.h`
  逐字段重写并对齐（含 static_assert 锁偏移），同步更新 booter_selftest
  的 `deviceTreeP@96`/`deviceTreeLength@104` 读取偏移。check.sh 全绿。
- 工具：`DD_MMIO_TRACE` 改为每设备首次触碰低开销日志；`DD_HVC_VENDOR_FAIL`
  可强制 XNU 走本地 console 路径取证。

### 关键认知修正 + 下一里程碑

- 之前所有里程碑把"35M 指令后 machine_idle"当成合理 idle —— **错**，
  那其实一直是 DT panic 停车（只是没符号没认出来）。M6–M8 的"推进"是在
  panic 之后的死循环里空转。
- **M9b（DT slide，当前最高优先）**：让 `deviceTreeP`/DT 放置与 XNU 的
  phys-to-virt 一致。slide=ptov_va−end_kern，随内核大小变，不能硬编码；
  且 **QEMU vmapple 的 RAM 在 `0x70000000`，我们在 `0x80000000`**，
  内存基址不匹配很可能就是 slide 怪异的根源 —— 优先对齐 QEMU vmapple
  内存布局（RAM_BASE 0x70000000）。
- **M9c（时基）**：越过 DT 后的 `_enable_timebase_event_stream` panic。

## M9b：六连修复 —— XNU 从 DT panic 推进到 arm_vm_init 深处

M9a 的"slide 理论"被证伪后（RAM_BASE 改 0x70000000 无效），逐 panic
硬核取证连修六个根因，每个都用 clang 汇编出的权威编码 + 原生 CPU 对照
验证，XNU 从 35.0M 停车推进到 **27.4M 指令处 arm_vm_init 的页表切换**。

### 修复清单（全部回归全绿）

1. **ADT 字节序（真正根因）**：booter 的 ADT 写入器把 `nProperties/
   nChildren/length/reg` 全部按**大端**序列化（OpenFirmware 遗产），
   而 arm64 XNU 的 `device_tree.c` 按**原生小端**直接读结构体字段。
   `nprops` 读成 `0x04000000`、length 读成 `0x0c000000` —— walker 直接
   飞出 DT region。M9a 的"VA/物理不匹配"是误诊：停车点确实是
   `assert_in_dt_region`，但越界指针是**大端垃圾**，不是 slide。
   顺带把 booter_selftest 的 walker 从大端 bswap 改为小端 +
   全树逐节点校验（value 不得越界、children 紧跟 properties）。
2. **`/chosen` 缺 dram-base/dram-size**：`arm_init_sptm.c` 直接
   `panic("Unable to find 'dram-base' entry in the 'chosen' DT node")`。
   按 iBoot 语义补 RAM 基址/大小（uint64）。
3. **`/chosen` 缺 random-seed**：`bootseed_init_bootloader` panic
   "Expected %u seed bytes"。补 256 字节固定非零 pattern
   （全零会被当无 seed），`PE_get_random_seed` 按请求截断。
4. **PACIA M-form 实现 bug（最深的坑）**：PAC 指令组把 **Rn（修饰符）
   当数据源写进 Rd**。`ccdrbg_factory_nisthmac` 用 `pacia x16, x17`
   签函数指针 —— x16 被**替换成 x17 的值**，`erandom.drbg_info.init`
   存进去了修饰符而不是代码地址，`blraa` 跳进数据区执行垃圾后
   "返回" 0x83913b50 → `cbnz` → `panic("ccdrbg_init() returned %d")`。
   正确语义：**Xd 才是数据源（就地签名），Xn 只是 crypto 修饰符**。
   按 clang 权威编码重写整组（op 0/1/8/9=PAC* 原样保留；
   4/5/12/13/16/17=AUT*/XPAC* strip）。
5. **AT/PAR_EL1 缺失**：`kvtophys` 用 `at s1e1r, x0; mrs x1, par_el1`
   硬件翻译。AT 落进了 0xD5080000 TLB-flush 吞噬分支（静默 no-op），
   PAR 默认 0 → "翻译成功 PA=0" → `phystokv(0)` panic "illegal PA"。
   实现 AT 全变体（S1E1R/W…S1E0R/W）：走引擎 MMU 填 PAR
   （bit0=fault，PA[51:12]），PAR_EL1 进 sysreg 表。
6. **SIMD 大片缺口**（XNU corecrypto 路径连踩）：
   - **SSHL/USHL**（按 lane 变量移位，USHL 逻辑右移/SSHL 算术右移，
     越界移位符号填充）—— XNU 在 `82e0c504` 停车；
   - **SQDMULH/SQRDMULH/SQRDMLAH/SQRDMLSH**（加倍乘取高半）——
     需注意 `(a*b)<<1` 在 a=b=INT_MIN 时 int64 溢出，折叠为
     `(ab)>>(bits-1)`；accumulate 变体**先加后饱和**（中间项可为
     2^esize）；门控要避开 INS catch-all（op6 0x21/0x23 是奇数）；
   - **LD1-4/ST1-4 结构化 load/store**（whole-register 非交错 +
     交错 + single-structure 按 lane + LDnR 复制 + post-index）——
     XNU 的 `ld1 {v1.d}[1], [x9]` 停车；
   - **TBL/TBX**（向量表查找，越界索引 TBL 补零/TBX 保留）。
   全部用 **native 对照法**验证：`simd_extra_ref.c` 在 arm64 host 上
   跑真机语义算 FNV-1a hash，`gen_simd_extra_guest.py` 生成在引擎里
   跑同样 12 组向量的 guest（clang 汇编器直接产编码，杜绝手写位域
   错误），hash 必须一致 —— 已入 check.sh 回归。
7. ~~**MMU TG1 编码错误**~~（**M10 更正：此项是误诊**）：当时把 TG1
   记成了 `00=16K,01=4K,10=64K`。Linux `tools/sysreg` 与 XNU
   `proc_reg.h` 双重确认正确编码是 **01=16K、10=4K、11=64K**——
   旧引擎代码本来就对。M9b 那次"修复"反而在 M10 的高半区启动中
   显形（TG1=1 被错走 4KB），已回退。保留条目以记录教训。

### 新天花板：SPTM

AT 修复后 XNU 越过 kvtophys/phystokv 深入 arm_vm_init，在 27.4M 指令处
`memset(0x8083c000, 0, 0x4000)` **清零整个 16KB 引导 L1 页表**（TTBR0
仍指向它），下一条取指即 fault，向量页也随 idmap 一起消失 →
instruction abort 死循环（`DD_INJECT_TRACE` 可取证：esr=0x82000005
far=elr=0x82c4e200）。

这不是新 bug，而是**架构墙**：该 kernelcache 是 CONFIG_SPTM 构建，
TTBR0/页表切换由 Apple 专有 SPTM 固件完成（`SPTM_DOMAIN_ENTER` 陷阱），
XNU 自己从不写 TTBR0。真机引导里 iBoot 加载 SPTM 固件并先进入；
我们直接进 XNU，没有 SPTM 可调 —— 内核"以为"已经切换、放心拆引导表。
推过这堵墙需要模拟 SPTM 接口（或换 non-SPTM 构建的老 kernelcache，
如 macOS 12 时代的文件，走 classic `msr ttbr0` 路径）—— 记为 **M10**。

### 排查方法沉淀（都已入仓库）

- `DD_INJECT_TRACE`：注入异常时打印 esr/far/elr + 首异常前 24 条
  执行轨迹（cpu.cpp，env-gated）；
- real_kc_test：XNU-WALK（按 XNU 语义逐属性走我们 ADT）、DTSTATS
  （DTRootNode/DTSize/DTEnd 静态变量扫描）、panic 字符串 ARGS 扫描、
  ESR/FAR/ELR sysreg dump；
- `gen_simd_extra_guest.py` + `simd_extra_ref.c`：native 对照回归。

## M10：高半区启动 —— SPTM 墙不攻自破

反汇编冷启动入口（`_start → 0x…38070`）推翻了 M9b 的"SPTM 墙"定性：
内核冷启动**自带完整的页表构建序列**，根本不依赖 SPTM 切页表——
依赖的是 **boot_args 的三个字段**，我们之前全传错了。

### 冷启动协议（从反汇编提取）

```
x20 = x0（boot_args）
x22 = [x20+8]  virtBase      ← slide = x22 - x23 由 boot_args 决定！
x23 = [x20+16] physBase
x24 = [x20+24] memSize
x25 = 0x…83c000              ← 静态引导表区
…  建表：TTBR0 恒等映射 + TTBR1 线性映射 [virtBase,…)→[physBase,…)
…  msr tcr_el1 = 0x800226511a511（TG1=01 → 16KB 页表，T1SZ=17）
…  msr ttbr1_el1 = x25+0x4000
…  msr sctlr_el1（开 MMU）
…  ret → 链接地址 + slide    ← 内核从此运行在高半区（0xfffffe00…）
```

真机上 iBoot 传 `virtBase = kernelcache 链接基址`（arm64e 高半区
0xfffffe0007004000）、`physBase = 实际物理加载地址`；我们原来传
`virt_base = phys_base = ram_base`（slide=0），内核跑在低地址——
arm_vm_init 把 TTBR0 换成 invalid_ttep 时把自己的执行映射整个拆了
（就是 M9b 观察到的"memset 引导 L1 后取指崩"）。

### 三项修复

1. **高半区 boot_args**：`virtBase = mo.min_addr`（链接基址）、
   `physBase = load_base`、`memSize` 从 load_base 起算；Video/FB 与
   deviceTreeP 也按 slide 换算成链接 VA。
2. **块对称加载地址**：冷启动的 TTBR1 用 32MB L2 block，PA 基址被
   `& ~0x1FFFFFF` 对齐掩掉——线性映射精确成立要求
   `load_base ≡ min_addr (mod 32MB)`。iBoot 就这么加载；新增
   `block_symmetric_base()` 选最小满足的地址（vma2: 0x80104000）。
   不对称时内核会在高半区取指到错位 ~0x67bfa9 的 PA（实测）。
3. **`/defaults` ADT 节点**：越过 VM init 后 IOKit 阶段
   `panic("Unable to find the 'defaults' devicetree node")` —— 补空
   节点即可（缺 key 只是返回 -1，缺节点才 panic）。
4. **LDAPR**：`0xB8BFC000/0xB8FFC000` 家族（RCpc load-acquire）在
   XNU 的时钟路径上出现——单线程引擎按普通 load 处理。

### 更正：M9b 的 TG1 "修复"是错的

Linux `arch/arm64/tools/sysreg`（从 ARM ARM 生成）与 XNU
`proc_reg.h` 双重确认：**TG1 编码 01=16K、10=4K、11=64K**（TG0 才是
00=4K、01=64K、10=16K）。M9b 把 TG1=1 读成 4KB 是基于记错的规格——
原引擎代码本来就对，本轮回退并注释了权威依据。教训：16K 内核写
TG1=1 配 16K 格式表，自洽；当时"侥幸正确"的诊断反转了因果。

### 结果

XNU 完成全部 VM 初始化（cpu_tte/invalid_tte 建好、TTBR0 切到
invalid_ttep、引导表清零回收），**穿过 M9b 的停车点**，在高半区
（0xfffffe00…）运行至 35.6M 指令进入 `wfe` park——寄存器无 panic
痕迹（x19=0x7fffffff 是时钟回调的最大延时值），形态为 idle/等待
事件。timer MMIO 零访问、cntv 未武装——下一里程碑（M11）从
"时钟回调为何没落到硬件"接手（ADT 的 timer/timebase 节点属性可能
不完整，或回调走 AAPL 路径）。

## M11：TBL 表截断 —— kmem_init 的 KERN_NO_SPACE 之谜

XNU 从 35.6M 推进到 651M 指令的路上清掉一串指令缺口（MOVI .2d 的
U 位、INS element 源索引、GIC GICR ISENABLER0/ICC_IGRPEN0、FP
unary/三同家族），随后撞上第一个**数据结构层面**的停车点：

```
panic: kmem_init(0xfffffe000c348000,0xfffffecfffffc000):
       vm_map_enter(0xfffffecfffcfc000,0x300000) error 0x3
```

### 三层定位链

1. **panic 栈还原**：在 panic 调用点（`0x…a5447d8`）下 PC watch，
   栈上 `[sp+0x20]` 读出 `kr=3`（KERN_NO_SPACE）；失败区域是
   region 1（CPU windows `[0xfffffecfffcfc000, +3MB)`），region 0
   （低 64GB 全局区）已成功预留——`kernel_map` 的
   min/max/size/pmap 全部正常。
2. **失败算术**：`vm_map_locate_space_fixed` 调 helper 求固定地址
   上方的可用空间：`available = min(eff_max, B树后继键) − start`。
   引擎里后继键取到 region0 结束地址（低于 start），减法回绕成
   巨大无符号数，`size < available` 判定反转 → NO_SPACE。
3. **SIMD B 树搜索**：XNU 的 vm_map 边界索引是 8 槽 B 树，用
   `dup v0.2d / ld1 {v16..v19.2d} / cmhi .2d / tbl v.8b / clz>>3`
   搜索"第一个大于地址的键"。手工模拟该序列应得 slot 2（键 -1），
   引擎实际返回 slot 1。

### 根因：TBL .8b 的表寄存器被截断

`TBL Vd.8b, {Vn..Vn+3}, Vm.8b` 的**结果**是 8 字节，但**表**永远是
`len×16` 字节——每寄存器取全部 16 字节，与 Q 位无关。引擎原来按
`chunk = q ? 16 : 8` 截表，v17 的 lane0 谓词从表偏移 16 错移到 8，
选择器字节 `0x10`（=16）读到 0、`0x08`（=8）读到 FF——clz 反推出
错一位的槽号。修复一行：表构造恒用 16B/寄存器，仅结果长度随 Q。

回归用例把 XNU 这条真实指令序列（含 4 寄存器表 + 逆序选择器
`38 30 28 20 18 10 08 00`）固化进 `gen_simd_test.py`，期望输出槽号
`2`；修复前引擎输出 `1`。

### 结果

`kmem_init` 顺利通过（所有 pmap_virtual_region 全部预留成功），
XNU 继续深入 startup：**40.0 亿（4×10¹⁰）指令零 fault**，最终停在
`0x…9c8ce5c` 的 `ldxr/eor/wfe` 时钟自旋——正在等 vTimer 中断唤醒
（wfe 循环 + `tpidr_el1` 时钟结构轮询形态）。下一个阻塞点是
vTimer 唤醒链（cntv 武装/中断注入），console 仍待激活。

## M12：BFM/BFXIL 字段插错位 —— waitq 超时 panic 的真根因

40B 后内核撞上 `waitq(...) lock timeout` panic。取证链横跨四个
层面才收敛到一条 ARM64 语义错误：

### 取证链

1. **panic 栈还原**：`waitq(%p)` 的实参回算出 waitq 基址，该
   waitq 是 `g_boot_waitq`（静态 bootstrap 对象）——`g_num_waitqs`
   仍为静态初值 1，`waitq_bootstrap` 尚未跑。
2. **锁写追踪**：物理 mem-watch 显示被卡锁（`a9bc510`，64 位
   lck_mtx 风格锁）在 init（`0x30000`）之后到 panic 之间**只有
   一次写**——park 助手自己的 `cas`（`0x10030000`，置"有等待者"
   位）。即锁字在慢路径自旋全程 = `0x30000` = **free**，但
   `tst` 把它判成了"争用"。
3. **快路径逐指令复核**：XNU 64 位锁的争用检测链是
   `ldxr → sbfx → bfxil → tst & 0x30000`。代入 `x9=0xffffc000`：
   真机 `bfxil x10,x9,#15,#16` → `x10[15:0]=x9[30:15]` →
   `tst` 为 0（free）；引擎算出 `0x37FFC0000` → `tst` 非 0 →
   误判争用 → park → bucket0 的 waitq type=INVALID →
   `waitq_get_safeq` 把 safeq 解析成自己 → 重入自锁 → 超时 panic。
   **`g_num_waitqs=1` 不是根因**——那是 waitq_bootstrap 前的正常
   静态值，只是被错误的慢路径入场暴露了。

### 根因：BFM 非环绕情形字段插错位

`BFM/BFXIL`（opc=1，`imms ≥ immr`）的 ARM 语义是把提取字段放到
**目的寄存器位 0 起**，引擎原来按 `(res & mask) << immr` 插回
immr 位置——恰好 `BFXIL x10,x9,#15,#16`（编码 `0xb34f792a`）
踩中：字段右移 15 位后 `tst & 0x30000` 必然命中。修复：非环绕
分支把 `(res & mask)` 写往位 0（cpu.cpp BFM 块，~1066 行）。
真机 arm64 对照验证：`0xffffc000 → 0x30000ffff`。

### 结果

原 panic 点（~10.4B）安静穿过，**20B+ 指令无 panic**，帧缓冲
console 开始输出真实启动日志：`Darwin Kernel Version 25.6.0 …`
`vm_page_bootstrap: 59398 free pages`、zone_bootstrap 全量枚举、
ADT 设备树打印（framebuffer/apple,virtual-aic/virtio）、kext
符号链接——内核持续初始化，止步于 harness 指令预算而非故障。

## 当前边界

- 真实 XNU（vma2/macOS 26 kernelcache，SPTM 构建）**穿过 kmem_init
  与 waitq 超时 panic**，20B+ 指令零 fault，FB console 持续输出
  启动日志；剩余瓶颈是解释器速度下的 verbose console 流量（M13:
  console/UART 路由与更长预算）。
- JIT 无此风险：jit.cpp 是逐字拷贝翻译（guest 指令原样发射到
  aarch64 宿主），BFM 由宿主硅执行，语义天然正确；仅解释器
  曾受影响。
- 显示走 FB blit（ANativeWindow），无 GPU 加速
- APFS 卷只读挂载在后续里程碑
