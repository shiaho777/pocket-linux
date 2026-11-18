# AGENTS.md — PocketLinux

> Project conventions for coding agents. Living document — evolves with the architecture. CLAUDE.md points here.
> Authoritative docs: current work scope → [STATUS.md](STATUS.md); phase contract → [PLAN_A.md](PLAN_A.md); submission policy → [CONTRIBUTING.md](CONTRIBUTING.md). This file only records project-specific conventions agents repeatedly get wrong; details are linked, not duplicated.

## Project overview

Full Linux desktop on Android, no root: PRoot userspace container + embedded Lorie X server (Termux:X11) + direct EGL/GLES presentation, no VNC. Stack: Kotlin 2.0 + Jetpack Compose (Material 3) + NDK C; minSdk 24 / target 34 / JDK 17 / NDK 26.1.10909125.

## Read before any change

1. [STATUS.md](STATUS.md): the open row is the first step in the table missing evidence for the current phase. One change advances only that row, or fixes only a failure already reproduced on that row.
2. The three evidence columns (implementation / automated tests / device record) are independent. Unit tests, CI, and emulator results never fill the device column.
3. Update STATUS.md in the same change; no new evidence, no cell change.

## Architecture map & dependency direction

```
app/  ──depends──▶  x11-server/   ──depends──▶  (no project deps)
  └───depends──▶  ddvm/           ──depends──▶  (no project deps)
```

- `app/src/main/java/dev/pocketlinux/core/`: install pipeline Catalog → Downloader → Extractor → Registry → Installer; `Vm.kt`/`ProotCommand.kt` assemble the PRoot command; `RootfsSetup.kt` writes guest launch scripts.
- `app/.../service/`: `LinuxSessionService` (foreground service) starts the X server and proot **in parallel** via `SessionStartup.startWhenDisplayReady`; RUNNING is published only after the X socket is ready.
- `app/.../ui/`: 7 Compose screens; navigation is a hand-written sealed `Route` + `AnimatedContent` in `MainActivity.kt`. **No Navigation library, no ViewModels** — state is collected directly from service-singleton StateFlows. Do not "helpfully" introduce a ViewModel/Navigation refactor.
- `x11-server/`: `XServerService.java` loads `libXlorie.so` in a separate `:xserver` process; `X11DisplayManager.kt` orchestrates; input/IME/clipboard/toolbar live in `dev/pocketlinux/x11/`.
- `ddvm/`: experimental Darwin VM, **frozen, regression-only** (`ddvm/tools/check.sh`).

**Boundary rules (violating these is a bug):**
- `x11-server` and `ddvm` never depend back on `app`; they do not depend on each other.
- A Linux session must never fail because of ddvm: `LinuxSessionService` lazy-loads it and catches `LinkageError` (see `obtainDdVm()`). Do not turn this into eager startup initialization.
- `:xserver` must stay a separate process: libXlorie's global conn_fd forbids server and client in one process. Do not merge processes "to save overhead".

## Commands (exact)

Run from the repo root:

```bash
./gradlew assembleDebug                      # build debug APKs for all modules
./gradlew :app:testDebugUnitTest             # minimal JVM regression (run the tests covering the row you changed first)
./gradlew testDebugUnitTest                  # full JVM unit suite (same as CI)
./gradlew :app:connectedDebugAndroidTest     # instrumentation tests, needs an arm64 device/emulator
bash ddvm/tools/check.sh                     # ddvm host regression, Apple Silicon macOS only
```

Traps:
- CI builds **debug only**; release R8/minify changes must be verified locally with `./gradlew assembleRelease`.
- Without signing env vars, release produces an unsigned APK and the release workflow refuses to publish; signing goes through CI secrets, the keystore never enters the repo.
- x86 emulators are UI-development only — they cannot run PRoot containers; arm64 emulators can run the install→proot→X11 chain, but still never fill the device column.
- JVM unit tests rely on `unitTests.isReturnDefaultValues = true` (android.util.Log returns defaults). Do not remove it.

## Hard rules (Do / Don't)

- **The default rendering path is the LorieView client.** The self-built C client (`x11-server/src/main/cpp/`) has a wire protocol that does not match the bundled libXlorie (fixed 64-byte events + memfd vs shared memory + damaged rows); it has caused black screens before. `X11DisplayManager.preferNativeClient` defaults to `false` and is an experiment switch — do not flip the default, and do not wire features onto the C client before the protocol is aligned.
- `.so` files under `jniLibs/` are prebuilt artifacts — **never hand-edit them**; updates go through `scripts/download-natives.sh` and friends, with [NOTICE](NOTICE) kept in sync. The `fast_present.c` binary patch against libXlorie belongs to this category; changes require device/emulator frame evidence.
- Catalog changes sync three places: `Catalog.kt` + READMEs (both languages) + STATUS.md. Do not write a second roadmap.
- New user-visible strings must go into both `res/values/strings.xml` and `res/values-zh-rCN/strings.xml`. No hardcoding.
- The extractor (`Extractor.kt`) rejects path traversal and relativizes absolute symlinks; changing it requires `ExtractorSecurityTest`/`ExtractorSniffTest`-level regressions.
- Never disable TLS verification or skip SHA-256 for downloads/images to work around environment problems (PLAN_A red line).
- Failures have exactly two outcomes: a recoverable action, or an explicit failure. No silent swallowing, no speculative fallbacks, no infinite retries.
- Black screen / launch failure: stop at the failing step and locate it with distinguishing facts from processes / sockets / handshakes / frame callbacks. Do not go on to change later steps (STATUS.md rule 6).

## Change recipes

### Fix one failure on the open row
1. Write the failing reproduction first (JVM test or androidTest); confirm it is red.
2. Fix it, run the smallest test covering the row, then `./gradlew testDebugUnitTest`.
3. Update the matching STATUS.md cell in the same change (only a device observation fills the device column).
4. The commit message states what was observed — not words like "improve" or "polish" that name no observation.

### Add / change a catalog image entry
1. Add/edit the entry in `core/Catalog.kt` (URL + SHA-256; images are published in the pocket-linux-images repo).
2. Cover the new entry in the checksum/parsing tests (`CatalogTest`).
3. Sync the Supported Images tables in README.md and README_CN.md, and the reference-image section in STATUS.md.
4. New images default to "installable, not yet device-accepted"; upgrade to supported only after equivalent acceptance.

### Change PRoot launch args / guest environment
1. Argument assembly lives only in `ProotCommand.kt`/`Vm.buildSpec`; guest-side scripts only in `RootfsSetup.kt`. Naming (bind paths, DISPLAY, env) must match on both sides.
2. Run `ProotCommandTest`, `RootfsSetupTest`; if the startup handshake is involved, also `SessionStartupTest`.
3. Every start rewrites the launcher and clears ICE locks — do not write a second launch script elsewhere.

### Change the X11 startup / rendering chain
1. Server startup and socket waiting live in `X11ServerProcess.kt`; readiness gating in `SessionStartup.kt`. Display failure must not enter RUNNING.
2. JVM side: run `SessionStartupTest`; frame-level verification uses `X11ChainTest` (androidTest, runs on arm64 emulators, asserts non-black pixels via ImageReader).
3. Before touching `cpp/` or libXlorie, re-read the protocol-mismatch trap in the hard rules.

### Update prebuilt native libraries
1. Re-fetch/rebuild via the matching script under `scripts/`; never replace a single `.so` by hand.
2. Sync NOTICE versions and license entries (libXlorie is GPL-3.0).
3. Produce frame evidence with `X11ChainTest` or the corresponding chain test.

## Workflow & Git safety

- Issue first → branch → PR (body carries `Fixes #N`) → CI gate → `main` → **close the issue only after merge**. CI reports status only; it never closes issues.
- Both CI jobs must be green; branch-protection required checks use the real job ids: `DDVM host regression (Apple Silicon)` and `Build APK + unit tests` (see `.github/workflows/ci.yml` — never invent check names). Without merge permission: open the PR + leave the link on the issue + keep it open + hand over to a maintainer.
- Never commit / push / open PRs / tag / release unprompted unless explicitly asked; stage explicit paths only, no `git add .` / `-A`; preserve unrelated worktree changes; no force-push to main; never rewrite existing commit history.
- One commit solves one clear problem; smallest regression first, then the full suite.

## Security / privacy

- Never log credentials / tokens; secrets, keystores, and `local.properties` stay out of the repo.
- Never write a local proxy into project configuration (the user proxy is an in-app setting, not repo config).
- Diagnostic logs get human review before sharing; PRoot is not advertised as a strong security isolation boundary.

## Verification

- Match the check to the risk: pure JVM logic → unit tests; install/session/display chain → androidTest (arm64 emulator); device capabilities (PRoot acceptance, performance) → real device required, green CI ≠ device-correct.
- Report the actual commands run and their results; environment-dependent failures are recorded separately, never claimed as source-passing.
- At most 3 distinguishing experiments per unknown root cause; if it does not converge, output the ruled-out items and the evidence needed (PLAN_A working rules).