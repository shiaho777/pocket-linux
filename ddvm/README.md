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

## 当前边界

- 引导验证到 Darwin 内核 entry 直载（boot_args v2 + ADT）；XNU 实际启动到用户态需要后续对齐 vmapple PV 设备集（bdif/aosk/rtkit 等）
- 显示走 FB blit（ANativeWindow），无 GPU 加速
- 磁盘走已有 VirtIO-Blk；APFS 卷的接入在后续里程碑
