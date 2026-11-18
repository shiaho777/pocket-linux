# Security Policy

## Reporting a vulnerability

Please **do not open a public issue** for security problems.

Use GitHub private vulnerability reporting:
[Report a vulnerability](https://github.com/shiaho777/pocket-linux/security/advisories/new)

Include: affected version/commit, device and Android version, reproduction steps,
and impact. We aim to acknowledge reports within 7 days. Please give us a
reasonable window to ship a fix before public disclosure.

## Scope and threat model (honest boundaries)

- PocketLinux runs guest Linux via **PRoot userspace virtualization** on the
  Android kernel. PRoot is a compatibility layer, **not a strong security
  isolation boundary**. Do not run untrusted workloads expecting VM-grade
  isolation; a guest escape into the app's sandbox is in scope for reports.
- Rootfs images are downloaded over HTTPS and **SHA-256 verified** against the
  published catalog before extraction. Reports about bypassing verification,
  path traversal during extraction, or malicious symlink handling are in scope.
- The app requests no account, no telemetry, and no sensitive Android
  permissions beyond what a session needs (storage within its own sandbox,
  network for image downloads, foreground service for sessions).
- The experimental `ddvm` backend is frozen and excluded from release APKs;
  reports against it are accepted but low priority.

## Supported versions

Only the latest released version (and `main`) receives security fixes during
the current pre-1.0 phase. See [STATUS.md](STATUS.md) for the live state.