# Contributing to PocketLinux

Thank you for your interest in contributing! Here's how to get started.

## Development Setup

1. **Clone the repo**
   ```bash
   git clone https://github.com/shiaho777/pocket-linux.git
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
├── app/                    # Compose UI, installer, PRoot session
│   └── src/main/java/dev/pocketlinux/
│       ├── core/           # Catalog, installer, registry, Vm
│       ├── service/        # LinuxSessionService
│       └── ui/             # Home, install, desktop, console, logs, settings
├── x11-server/             # Lorie X server, EGL/GLES presenter, input, clipboard
├── ddvm/                   # Experimental Darwin VM; paused, regression only
└── .github/workflows/      # CI
```

## How to Contribute

Read [STATUS.md](STATUS.md) before changing code. The open row there is the only work in scope. [PLAN_A.md](PLAN_A.md) is the phase contract, not a menu of features.

### Bug Reports
- Open an issue with device model, Android version, and logcat output
- Include the distro and desktop environment you were using
- Name which row of `STATUS.md` failed, and the last log line that shows it

### Code Changes
1. Fork the repo and create a feature branch
2. Change only the open row, or a failure already reproduced on that row
3. Update `STATUS.md` in the same change when the evidence changes. A unit test does not fill the device column
4. Run the smallest test that covers the row, then `./gradlew :app:testDebugUnitTest`
5. Submit a PR whose description says what was observed

### What is in scope

The next piece of work is an ARM64 device record of the Ubuntu XFCE reference image: where the install-to-desktop path stops. Fixes stay on that step.

GPU acceleration, extra distros, UI polish off that path, and new `ddvm` work are out of scope until `STATUS.md` says the reference row has device evidence.

## Code Style

- **Kotlin**: Follow [Kotlin coding conventions](https://kotlinlang.org/docs/coding-conventions.html)
- **C**: Linux kernel style (tabs, K&R braces)
- **Commits**: One subject. Say what was observed, and name the `STATUS.md` row. Reference issues with `#123`

## License

By contributing, you agree that your contributions will be licensed under the Apache License 2.0.
