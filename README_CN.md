<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>在 Android 上运行完整 Linux 桌面 —— 下载镜像、点开即用、免 Root。</strong>
</p>

<p align="center">
  <a href="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml"><img src="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="License">
</p>

---

## 工作方式

PocketLinux v1 是"镜像即产品":产品就是可视化桌面本身。

1. **选择** 内置目录中的预构建桌面镜像(Ubuntu / Debian × XFCE / LXQt)。
2. **安装** —— 断点续传下载 + SHA-256 校验,解压自动完成。
3. **点开** 已装系统,经 PRoot + 原生 X11 栈直接进入完整 Linux 桌面。

没有首次启动脚本安装,没有 VNC:Lorie X server 通过 EGL/GLES 管线直接渲染进应用。

## 特性

- **预构建镜像** —— 桌面环境开箱即用,CI 自动构建并附带 SHA-256 校验([rootfs-v2](https://github.com/shiaho777/pocket-linux/releases/tag/rootfs-v2))
- **低延迟显示** —— 内嵌 X server(Termux:X11 的 libXlorie)+ 自研 EGL/GLES3 渲染器,AHardwareBuffer 零拷贝路径
- **触摸优先** —— 点按=左键、长按=右键、双指滚动、捏合缩放、触控板模式、输入法支持
- **CJK 开箱即用** —— 中文字体与区域设置内置
- **多系统** —— 可并存安装多个系统,随时重命名或删除
- **安全容器** —— PRoot 用户态虚拟化,全程免 Root

## 模块

| 模块 | 职责 |
|------|------|
| `app/` | Compose UI、安装流水线(Catalog · Downloader · Extractor · Registry · Installer)、精简 proot 运行器(`Vm`)、前台会话服务 |
| `x11-server/` | Lorie X server 封装、原生 GLES3 渲染器(`cpp/`)、触摸处理、IME 桥、浮动工具栏 |

## 支持的镜像

| 发行版 | 桌面 | 架构 |
|--------|------|------|
| Ubuntu 25.04 | XFCE / LXQt | arm64(模拟器用 amd64) |
| Debian Trixie | XFCE / LXQt | arm64(模拟器用 amd64) |

## 系统要求

- Android 7.0+(API 24),推荐 arm64
- 内存 4 GB+,每个系统约需 2 GB 存储

## 构建

```bash
git clone https://github.com/shiaho777/pocket-linux.git
cd pocket-linux
./gradlew assembleDebug
```

## 路线图

- [x] v1 镜像优先重构(安装流水线、极简服务、Compose UI)
- [x] CI:预构建 rootfs 矩阵 + SHA-256 → `rootfs-v2` 发布
- [ ] 真机桌面渲染验证(E2E)
- [ ] GPU 加速(virglrenderer)
- [ ] 音频桥、剪贴板同步(按需加装)

## 参与贡献

见 [CONTRIBUTING.md](CONTRIBUTING.md)。所有变更经 Issue → PR → CI 门禁进入 `main`。

## 许可证

Apache License 2.0。捆绑的第三方二进制见 [NOTICE](NOTICE);其中来自 [Termux:X11](https://github.com/termux/termux-x11) 的 `libXlorie.so` 为 GPL-3.0。

## 致谢

- [Termux](https://github.com/termux/termux-app) · [proot-distro](https://github.com/termux/proot-distro) · [Termux:X11](https://github.com/termux/termux-x11)
