<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>A full Linux desktop on Android — download an image, tap, and you're there. No root.</strong>
</p>

<p align="center">
  <a href="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml"><img src="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="License">
</p>

<!-- TODO(hero): replace with a real device screenshot/GIF of the Ubuntu XFCE desktop once the A1 device record exists (STATUS.md). No mockups — screenshots must come from an actual session. Suggested path: docs/media/hero.png -->

---

## How it works

PocketLinux v1 is image-first: the product is the visual desktop itself.

1. **Pick** a prebuilt desktop image (Ubuntu / Debian × XFCE / LXQt) from the in-app catalog.
2. **Install** — download with resume + SHA-256 verification, then extraction runs automatically.
3. **Tap** the installed system to launch a full Linux desktop via PRoot + a native X11 stack.

No scripted first-run install, no VNC: the Lorie X server renders straight into the app through an EGL/GLES pipeline.

```
┌──────────────────────────────────────────┐
│               Android App                │
│   Compose UI (Home·Install·Desktop·      │
│   Console·Logs·Settings)                 │
│            │                             │
│   LinuxSessionService (foreground)       │
│      │              │                    │
│  ┌───┴────┐    ┌────┴─────────────────┐  │
│  │ PRoot  │◄X11│ Lorie X server +    │  │
│  │ rootfs │sock│ native GLES renderer│  │
│  └────────┘    └─────────────────────┘  │
└──────────────────────────────────────────┘
```

## Features

- **Prebuilt images** — desktop environments included, with SHA-256 checksums, from the public [images-v1](https://github.com/shiaho777/pocket-linux-images/releases/tag/images-v1) catalog. Ubuntu XFCE is the reference image; the other three can be installed but are not yet accepted on a device.
- **Display** — the guest renders with llvmpipe (software OpenGL). The embedded X server (libXlorie from Termux:X11) is presented by an EGL/GLES renderer. Devices that support it use an AHardwareBuffer zero-copy path; others upload the frame through a PBO or `glTexSubImage2D`.
- **Touch-first input** — tap = left click, long-press = right click, two-finger scroll, pinch zoom, trackpad mode, IME support
- **Clipboard** — the X11 clipboard is synced with the Android clipboard while a desktop session is connected
- **CJK ready** — Chinese fonts and locale handling out of the box
- **Multi-system** — install several systems side by side, rename or delete them anytime
- **Per-instance settings** — resolution/DPI, pointer & scroll tuning, custom bind mounts, env vars, launch mode (desktop / shell / single app), isolation level, user, DNS, raw proot args
- **Console mode** — interactive shell over a real guest PTY, no desktop needed
- **Diagnostics built in** — every session writes a full guest log you can view and share in-app
- **Snapshots & archives** — named rollback points, clone, export/import .tar.zst, bring your own rootfs tarball
- **Safe container** — PRoot userspace virtualization, no root required

## Modules

| Module | Purpose |
|--------|---------|
| `app/` | Compose UI, installer pipeline (Catalog · Downloader · Extractor · Registry · Installer), slim proot runner (`Vm`), foreground session service |
| `x11-server/` | Lorie X server wrapper, native GLES renderer (`cpp/`), touch handler, IME bridge, clipboard, floating toolbar |
| `ddvm/` | Experimental ARM64 Darwin VM. New macOS work is paused; a missing library does not break Linux sessions. |

## Supported Images

| Distro | Desktop | Architecture | Acceptance |
|--------|---------|--------------|------------|
| Ubuntu | XFCE | arm64 | Reference |
| Ubuntu | LXQt | arm64 | Installable, not yet device-accepted |
| Debian | XFCE | arm64 | Installable, not yet device-accepted |
| Debian | LXQt | arm64 | Installable, not yet device-accepted |

## System Requirements

- Android 7.0+ (API 24), arm64 recommended
- 4 GB+ RAM, ~2 GB free storage per system

## Building

```bash
git clone https://github.com/shiaho777/pocket-linux.git
cd pocket-linux
./gradlew assembleDebug
```

## Status

The live board is [STATUS.md](STATUS.md). The phase contract is [PLAN_A.md](PLAN_A.md). The open work is one ARM64 device record of the Ubuntu XFCE reference image, from a clean install through the first desktop frame. GPU, audio, other images, and the Darwin VM stay off that path.

## Community & Contributing

- 💬 Questions, setups, ideas → [GitHub Discussions](https://github.com/shiaho777/pocket-linux/discussions)
- 🐛 Bugs → [open an issue](https://github.com/shiaho777/pocket-linux/issues/new/choose) (the template asks for the STATUS.md row and the failing log line)
- 🔒 Security → private reporting via [SECURITY.md](SECURITY.md)
- 🤝 Code, docs, translations, device testing → [CONTRIBUTING.md](CONTRIBUTING.md); coding agents follow [AGENTS.md](AGENTS.md)

Changes land via Issue → PR → CI gate into `main`. Non-code contributions count — a clean device record is currently the most valuable contribution this project can receive.

## License

Apache License 2.0. Bundled third-party binaries are covered by [NOTICE](NOTICE); notably `libXlorie.so` from [Termux:X11](https://github.com/termux/termux-x11) is GPL-3.0.

## Credits

- [Termux](https://github.com/termux/termux-app) · [proot-distro](https://github.com/termux/proot-distro) · [Termux:X11](https://github.com/termux/termux-x11)
