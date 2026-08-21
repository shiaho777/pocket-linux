# Contributing to PocketLinux

Thank you for your interest in contributing! Here's how to get started.

## Development Setup

1. **Clone the repo**
   ```bash
   git clone https://github.com/pocketlinux/pocket-linux.git
   cd pocket-linux
   ```

2. **Requirements**
   - Android Studio Hedgehog (2023.1) or later
   - JDK 17
   - Android SDK 34
   - NDK 26.1.10909125 (installed automatically by Gradle)

3. **Build**
   ```bash
   ./gradlew assembleDebug
   ```

4. **Run**
   - Install the debug APK on an ARM64 Android device (7.0+)
   - x86 emulators work for UI development but cannot run PRoot containers

## Project Structure

```
pocket-linux/
├── app/                    # Main Android app module
│   ├── core/               # PRoot runner, GPU bridge, session service
│   ├── data/               # Distro catalog, repositories
│   └── ui/                 # Compose screens (distro list, session, setup)
├── x11-server/             # X11 display module
│   ├── cpp/                # Native renderer (EGL/GLES2 + Lorie protocol)
│   └── java/               # Kotlin: SurfaceView, touch handler, display manager
├── terminal/               # Terminal emulator module
│   ├── cpp/                # Native PTY (forkpty, JNI bridge)
│   └── java/               # Kotlin: TerminalView, emulator
└── .github/workflows/      # CI: rootfs builds, native lib bundling
```

## How to Contribute

### Bug Reports
- Open an issue with device model, Android version, and logcat output
- Include the distro and desktop environment you were using

### Code Changes
1. Fork the repo and create a feature branch
2. Make your changes
3. Run `./gradlew compileDebugKotlin` to verify compilation
4. Submit a PR with a clear description of the change

### Areas We Need Help
- **Native X11 rendering** — optimizing the EGL renderer, AHardwareBuffer support
- **Distro compatibility** — testing on more distributions and fixing package lists
- **UI/UX** — Compose UI improvements, Material 3 theming
- **Documentation** — tutorials, wiki pages, translations
- **Testing** — device compatibility reports, automated tests

## Code Style

- **Kotlin**: Follow [Kotlin coding conventions](https://kotlinlang.org/docs/coding-conventions.html)
- **C**: Linux kernel style (tabs, K&R braces)
- **Commits**: Clear, concise messages. Reference issues with `#123`

## License

By contributing, you agree that your contributions will be licensed under the Apache License 2.0.
