<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>Run a full Linux desktop on Android — no root required</strong>
</p>

<p align="center">
  <a href="#features">Features</a> •
  <a href="#installation">Installation</a> •
  <a href="#architecture">Architecture</a> •
  <a href="#roadmap">Roadmap</a> •
  <a href="README_CN.md">中文文档</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-7.0+-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-GPLv3%2FApache%202.0-blue" alt="License">
  <img src="https://img.shields.io/github/stars/pocketlinux/pocket-linux?style=social" alt="Stars">
  <a href="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml"><img src="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://github.com/pocketlinux/pocket-linux/actions/workflows/build-and-integrate.yml/badge.svg" alt="Build">
  <img src="https://github.com/pocketlinux/pocket-linux/actions/workflows/verify-ndk-build.yml/badge.svg" alt="NDK Build">
</p>

---




## Why PocketLinux?

| Feature | Andronix | UserLAnd | **PocketLinux** |
|---------|----------|----------|-----------------|
| One-tap desktop install | ❌ Manual | ❌ Manual | ✅ **Automated** |
| No root needed | ✅ | ✅ | ✅ |
| CJK out of the box | ❌ | ❌ | ✅ Fonts + IME |
| Display latency | High (VNC) | High (VNC) | **Low (X11)** |
| GPU acceleration | ❌ | ❌ | 📋 virgl (planned) |
| **App mode** (single app, no full desktop) | ❌ | ❌ | ✅ **Implemented** |
| Completely free | ❌ Paid tiers | ✅ | ✅ **Open source** |

> **Legend:** ✅ Done — 🚧 In Progress — 📋 Planned

## Features

### ✅ Working Now
- **PRoot-based container** — runs full ARM64 Linux userspace without root
- **Multiple distros** — Ubuntu, Debian, Arch, Alpine, Fedora, Manjaro, openSUSE
- **Desktop environments** — XFCE, LXQt, KDE Plasma, MATE (installed via package manager)
- **Embedded terminal** — full terminal emulator with JNI-backed PTY
- **Prebuilt rootfs images** — CI pipeline builds ready-to-use desktop images
- **Session management** — foreground service keeps Linux alive in background
- **App mode** — launch Firefox, GIMP, VS Code or any Linux app without loading a full desktop
- **Clipboard sync** — bidirectional Android ↔ Linux via file-based IPC daemon
- **Scene packs** — one-tap install of curated environments (student, dev, pentest, retro, Windows compat)
- **Crash recovery** — OOM/thermal detection, session checkpoint, automatic restart

### 🚧 In Progress
- **Native X11 renderer** — embedded Lorie Xorg display via Unix socket + GLES3 PBO rendering
- **Touch-to-X11 input bridge** — tap, drag, pinch-to-zoom, three-finger desktop switch
- **GPU acceleration** — virglrenderer bridge for OpenGL pass-through

### 📋 Planned
- **First confirmed desktop render** — pending device testing
- **F-Droid listing**

## Installation

### From Source
```bash
git clone https://github.com/pocketlinux/pocket-linux.git
cd pocket-linux
./gradlew assembleDebug
```

### APK Release
Download the latest APK from [Releases](https://github.com/pocketlinux/pocket-linux/releases).

The release APK is built automatically by CI on every version tag.
It bundles `libproot.so`, `libXlorie.so` (Lorie X server), and all renderers.

## Architecture

```
┌─────────────────────────────────────────────┐
│               Android App                    │
│  ┌──────────┐ ┌──────────┐ ┌──────────────┐│
│  │ Compose  │ │ Terminal │ │ X11 Renderer ││
│  │   UI     │ │  (PTY)   │ │ (EGL/GLES2)  ││
│  └────┬─────┘ └────┬─────┘ └──────┬───────┘│
│       │            │               │         │
│  ┌────┴────────────┴───────────────┴───────┐│
│  │         LinuxSessionService              ││
│  │  PRoot + rootfs + X11ServerProcess       ││
│  └──────────────────────────────────────────┘│
└─────────────────────────────────────────────┘
        │                    │
   ┌────┴────┐         ┌────┴────┐
   │  PRoot  │         │  Xorg   │
   │Container│◄───X11──│ Server  │
   │(rootfs) │  socket │(Lorie)  │
   └─────────┘         └─────────┘
```

**Key modules:**
- `app/` — Main Android app, Compose UI, session management
- `x11-server/` — Native X11 renderer (JNI ↔ EGL/GLES3, PBO async upload) + Lorie X server
- `terminal/` — Terminal emulator with native PTY via JNI

## Supported Distributions

| Distro | Version | Status |
|--------|---------|--------|
| Ubuntu | 25.04 (Plucky) | ✅ Supported |
| Debian | Trixie | ✅ Supported |
| Arch Linux | Rolling | ✅ Supported |
| Alpine | Edge | ✅ Supported |
| Fedora | 41 | ✅ Basic |
| Manjaro | Rolling | ✅ Basic |
| openSUSE | Tumbleweed | ✅ Basic |

## System Requirements

- **Android**: 7.0+ (API 24)
- **Architecture**: ARM64 (recommended), ARMv7, x86_64
- **RAM**: 4 GB+ (6 GB+ recommended)
- **Storage**: 2 GB+ free space

## Roadmap

- [x] Project framework + Compose UI
- [x] PRoot container + multi-distro support
- [x] Embedded terminal with PTY
- [x] Prebuilt rootfs CI pipeline
- [x] Native X11 renderer JNI layer (GLES3 PBO, frame-driven rendering)
- [x] App mode (single Linux app without full desktop)
- [x] Clipboard sync (Android ↔ Linux bidirectional)
- [x] Scene packs (dev, student, pentest, Windows compat, code-server)
- [x] Crash recovery + OOM guard + thermal throttle
- [x] Lorie X server bundled (libXlorie.so from termux-x11)
- [ ] First confirmed desktop render on real device
- [ ] GPU acceleration (virglrenderer)
- [ ] F-Droid listing

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines.

## License

```
Copyright 2026 PocketLinux Contributors

Licensed under the Apache License, Version 2.0
```

This project bundles third-party binaries. See [NOTICE](NOTICE) for details.
Notably, `libXlorie.so` from [Termux:X11](https://github.com/termux/termux-x11)
is licensed under GPL-3.0.

## Credits

- [Termux](https://github.com/termux/termux-app) — Terminal emulator and Linux environment
- [proot-distro](https://github.com/termux/proot-distro) — Distribution management
- [Termux:X11](https://github.com/termux/termux-x11) — X11 server (Lorie) for Android

---

<p align="center">
  <a href="https://github.com/pocketlinux/pocket-linux/stargazers">⭐ Star us on GitHub!</a>
</p>
