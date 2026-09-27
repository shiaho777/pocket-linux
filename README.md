<h1 align="center">🐧 PocketLinux</h1>

<p align="center">
  <strong>A full Linux desktop on Android — download an image, tap, and you're there. No root.</strong>
</p>

<p align="center">
  <a href="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml"><img src="https://github.com/shiaho777/pocket-linux/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-green?logo=android" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="License">
</p>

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
│   Settings)                              │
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

- **Prebuilt images** — desktop environments included; CI builds and publishes them with SHA-256 checksums ([rootfs-v2](https://github.com/shiaho777/pocket-linux/releases/tag/rootfs-v2))
- **Low-latency display** — embedded X server (libXlorie from Termux:X11) + custom EGL/GLES3 renderer with AHardwareBuffer zero-copy path
- **Touch-first input** — tap = left click, long-press = right click, two-finger scroll, pinch zoom, trackpad mode, IME support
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
| `x11-server/` | Lorie X server wrapper, native GLES3 renderer (`cpp/`), touch handler, IME bridge, floating toolbar |

## Supported Images

| Distro | Desktop | Architecture |
|--------|---------|--------------|
| Ubuntu 25.04 | XFCE / LXQt | arm64 (amd64 for emulators) |
| Debian Trixie | XFCE / LXQt | arm64 (amd64 for emulators) |

## System Requirements

- Android 7.0+ (API 24), arm64 recommended
- 4 GB+ RAM, ~2 GB free storage per system

## Building

```bash
git clone https://github.com/shiaho777/pocket-linux.git
cd pocket-linux
./gradlew assembleDebug
```

## Roadmap

- [x] v1 image-first rewrite (installer pipeline, minimal service, Compose UI)
- [x] CI: prebuilt rootfs matrix with SHA-256 → `rootfs-v2` release
- [ ] First confirmed desktop render on real device (E2E)
- [ ] GPU acceleration (virglrenderer)
- [ ] Audio bridge, clipboard sync (add-on modules)

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Changes land via Issue → PR → CI gate into `main`.

## License

Apache License 2.0. Bundled third-party binaries are covered by [NOTICE](NOTICE); notably `libXlorie.so` from [Termux:X11](https://github.com/termux/termux-x11) is GPL-3.0.

## Credits

- [Termux](https://github.com/termux/termux-app) · [proot-distro](https://github.com/termux/proot-distro) · [Termux:X11](https://github.com/termux/termux-x11)
