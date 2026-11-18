<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>在 Android 上运行完整 Linux 桌面 —— 下载镜像、点开即用、免 Root。</strong>
</p>

<p align="center">
  <a href="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml"><img src="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="License">
</p>

<!-- TODO(hero): A1 真机记录（见 STATUS.md）产出后，替换为 Ubuntu XFCE 桌面的真机截图/GIF。不放示意图——截图必须来自真实会话。建议路径: docs/media/hero.png -->

---

## 工作方式

PocketLinux v1 是"镜像即产品":产品就是可视化桌面本身。

1. **选择** 内置目录中的预构建桌面镜像(Ubuntu / Debian × XFCE / LXQt)。
2. **安装** —— 断点续传下载 + SHA-256 校验,解压自动完成。
3. **点开** 已装系统,经 PRoot + 应用内 X11 进入桌面。界面还有终端、实例设置和会话日志。

没有首次启动脚本安装,没有 VNC。客户机用 llvmpipe 画,Lorie X server 把帧交给 EGL/GLES 贴进应用。

## 特性

- **预构建镜像** —— 桌面环境开箱即用,附带 SHA-256 校验,来自公开的 [images-v1](https://github.com/shiaho777/pocket-linux-images/releases/tag/images-v1)。Ubuntu XFCE 是参考镜像;另外三个可以安装,但还没有真机验收。
- **显示** —— 客户机用 llvmpipe(软件 OpenGL)渲染。内嵌 X server(Termux:X11 的 libXlorie)由 EGL/GLES 贴到屏幕上。设备支持时走 AHardwareBuffer 零拷贝,否则用 PBO 或 `glTexSubImage2D` 上传。
- **触摸优先** —— 点按=左键、长按=右键、双指滚动、捏合缩放、触控板模式、输入法支持
- **剪贴板** —— 桌面会话连接后,X11 剪贴板与 Android 剪贴板同步
- **CJK 开箱即用** —— 中文字体与区域设置内置
- **多系统** —— 可并存安装多个系统,随时重命名或删除
- **安全容器** —— PRoot 用户态虚拟化,全程免 Root

## 模块

| 模块 | 职责 |
|------|------|
| `app/` | Compose UI、安装流水线(Catalog · Downloader · Extractor · Registry · Installer)、精简 proot 运行器(`Vm`)、前台会话服务 |
| `x11-server/` | Lorie X server 封装、原生 GLES 渲染器(`cpp/`)、触摸处理、IME 桥、剪贴板、浮动工具栏 |
| `ddvm/` | 实验性 ARM64 Darwin 虚拟机。macOS 新工作已暂停;库加载失败不影响 Linux 会话。 |

## 支持的镜像

| 发行版 | 桌面 | 架构 | 验收 |
|--------|------|------|------|
| Ubuntu | XFCE | arm64 | 参考镜像 |
| Ubuntu | LXQt | arm64 | 可安装,尚未真机验收 |
| Debian | XFCE | arm64 | 可安装,尚未真机验收 |
| Debian | LXQt | arm64 | 可安装,尚未真机验收 |

## 系统要求

- Android 7.0+(API 24),推荐 arm64
- 内存 4 GB+,每个系统约需 2 GB 存储

## 构建

```bash
git clone https://github.com/shiaho777/pocket-linux.git
cd pocket-linux
./gradlew assembleDebug
```

## 状态

当前做到哪一行看 [STATUS.md](STATUS.md)。阶段合同是 [PLAN_A.md](PLAN_A.md)。现在缺的是 Ubuntu XFCE 参考镜像在 ARM64 真机上、从干净安装到第一帧桌面的一次记录。GPU、音频、其他镜像和 Darwin 虚拟机都不在这条路上。

## 社区与贡献

- 💬 提问、晒配置、聊想法 → [GitHub Discussions](https://github.com/shiaho777/pocket-linux/discussions)
- 🐛 报缺陷 → [提交 issue](https://github.com/shiaho777/pocket-linux/issues/new/choose)（模板会问 STATUS.md 的哪一行、失败日志的最后几行）
- 🔒 安全问题 → 走 [SECURITY.md](SECURITY.md) 的私密上报，不公开发 issue
- 🤝 代码、文档、翻译、真机测试 → [CONTRIBUTING.md](CONTRIBUTING.md)；编码代理遵循 [AGENTS.md](AGENTS.md)

所有变更经 Issue → PR → CI 门禁进入 `main`。非代码贡献同样算数——当前项目最需要的贡献是一份干净的真机记录。

## 许可证

Apache License 2.0。捆绑的第三方二进制见 [NOTICE](NOTICE);其中来自 [Termux:X11](https://github.com/termux/termux-x11) 的 `libXlorie.so` 为 GPL-3.0。

## 致谢

- [Termux](https://github.com/termux/termux-app) · [proot-distro](https://github.com/termux/proot-distro) · [Termux:X11](https://github.com/termux/termux-x11)
