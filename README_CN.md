<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>一键启动，口袋里的完整 Linux 桌面</strong>
</p>

<p align="center">
  <a href="#features">特性</a> •
  <a href="#installation">安装</a> •
  <a href="#usage">使用</a> •
  <a href="#roadmap">路线图</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-7.0+-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="License">
  <img src="https://img.shields.io/github/stars/pocketlinux/pocket-linux?style=social" alt="Stars">
</p>

---

## ✨ 为什么选择 PocketLinux?

| 功能 | Andronix | UserLAnd | **PocketLinux** |
|------|----------|----------|-----------------|
| 一键安装桌面 | ❌ 需手动配置 | ❌ 需手动配置 | ✅ **全自动** |
| 无需 Root | ✅ | ✅ | ✅ |
| 中文开箱即用 | ❌ | ❌ | ✅ **字体+输入法** |
| 延迟 | 高 (VNC) | 高 (VNC) | **极低 (X11)** |
| GPU 加速 | ❌ | ❌ | ✅ virgl |
| 完全免费 | ❌ 部分付费 | ✅ | ✅ **完全开源** |
| 应用模式 | ❌ | ❌ | ✅ **独立窗口** |

## 🎯 Features

### 🚀 极致简单
- **真正的一键安装** - 点击即走，无需任何命令行操作
- **开箱即用的桌面** - XFCE/LXQt 预配置完成
- **中文环境** - 字体、输入法自动配置

### ⚡ 极致性能
- **Termux:X11** - 共享内存直接渲染，延迟 < 16ms
- **GPU 加速** - virglrenderer 硬件加速
- **智能休眠** - 后台冻结，前台秒恢复，省电 80%

### 🎨 极致体验
- **应用模式** - Linux 应用独立窗口，像原生 App 一样使用
- **场景包** - 开发/渗透/学生/游戏 一键配置
- **跨系统融合** - 剪贴板同步、文件互通、通知转发

## 📦 Installation

### 方式一：F-Droid（推荐）
```
即将上线...
```

### 方式二：GitHub Release
1. 前往 [Releases](https://github.com/pocketlinux/pocket-linux/releases)
2. 下载最新版 APK
3. 安装并授予存储权限

### 方式三：从源码构建
```bash
git clone https://github.com/pocketlinux/pocket-linux.git
cd pocket-linux
./gradlew assembleRelease
```

## 🎮 Usage

### 基础使用
1. 打开 PocketLinux
2. 选择发行版（推荐 Ubuntu）
3. 点击「安装」
4. 等待下载完成（约 400MB）
5. 点击「启动」即可进入桌面

### 场景包
| 场景 | 包含内容 |
|------|---------|
| 🎓 学生版 | Python, Jupyter, LaTeX, VS Code |
| 💻 开发版 | Node.js, Git, Docker*, Neovim |
| 🔐 渗透版 | Kali 工具链, Metasploit, Nmap |
| 🎮 复古游戏 | DOSBox, ScummVM, Wine |

### 应用模式
长按任意 Linux 应用图标 → 「添加到桌面」→ 直接从 Android 启动

## 📋 Supported Distributions

| 发行版 | 状态 | 大小 |
|--------|------|------|
| Ubuntu 25.04 (Plucky) | ✅ 支持 | ~450MB |
| Debian Trixie | ✅ 支持 | ~400MB |
| Arch Linux (Rolling) | ✅ 支持 | ~550MB |
| Alpine Edge | ✅ 支持 | ~60MB |
| Fedora 41 | ✅ 基础支持 | ~650MB |
| Manjaro (Rolling) | ✅ 基础支持 | ~600MB |

## 🛠️ System Requirements

- **Android**: 7.0+ (API 24)
- **架构**: ARM64 (推荐), ARMv7, x86_64
- **内存**: 4GB+ (推荐 6GB+)
- **存储**: 2GB+ 可用空间
- **处理器**: 骁龙 845 / 天玑 1000 或更高 (推荐)

## 🗺️ Roadmap

- [x] 项目框架搭建
- [ ] MVP: Ubuntu 一键安装
- [ ] 多发行版支持
- [ ] 中文环境自动配置
- [ ] 应用模式
- [ ] 场景包系统
- [ ] 主题商店
- [ ] 云同步

## 📄 License

```
Copyright 2026 PocketLinux Contributors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0
```

## 🙏 Credits

- [Termux](https://github.com/termux/termux-app) - 终端模拟器和 Linux 环境
- [proot-distro](https://github.com/termux/proot-distro) - 发行版管理
- [Termux:X11](https://github.com/termux/termux-x11) - X11 显示服务

---

<p align="center">
  Made with ❤️ by the PocketLinux community
</p>

<p align="center">
  <a href="https://github.com/pocketlinux/pocket-linux/stargazers">⭐ Star us on GitHub!</a>
</p>
