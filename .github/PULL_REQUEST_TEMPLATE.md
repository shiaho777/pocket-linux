<!-- One PR = one observed problem. Read STATUS.md before opening; changes off the open row are out of scope. -->

## What was observed

<!-- Say what you observed (failure → fix → result), not "improve/optimize". Name the STATUS.md row. Closes #123 -->

## Evidence

<!-- Paste the actual commands you ran and their results. Environment failures are reported separately, not claimed as source-passing. -->

- [ ] Smallest test covering the changed row: `./gradlew :app:testDebugUnitTest` (or the specific test class) — result:
- [ ] Full JVM suite: `./gradlew testDebugUnitTest` — result:
- [ ] If install/session/display path changed: androidTest on arm64 (`CoreChainSmokeTest` / `X11ChainTest`) — result:
- [ ] If release/R8/packaging changed: local `assembleRelease` verified (CI only builds debug)
- [ ] If `ddvm/` touched: `bash ddvm/tools/check.sh` on Apple Silicon — result:

## Board update

- [ ] STATUS.md updated in this PR **only if new evidence exists** (unit tests / CI / emulator never fill the device column)
- [ ] If catalog changed: `Catalog.kt` + both READMEs + STATUS.md updated together
- [ ] New user-visible strings added to both `values/` and `values-zh-rCN/`

## AI assistance disclosure (optional, verification mandatory)

<!-- Disclosure is optional; understanding is not. The submitter must have read, run, and verified every line — see CONTRIBUTING.md. Unreviewed generation and AI generate→fix→fix loops are not accepted. -->

- AI-assisted: yes / no (model, if you wish to share):
- [ ] I have read and understand every change in this PR, ran the checks above myself, and take responsibility for it.