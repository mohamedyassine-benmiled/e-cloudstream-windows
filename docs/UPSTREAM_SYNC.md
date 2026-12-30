# Upstream synchronization

Before code changes, follow the mandatory sync procedure in [AGENTS.md](../AGENTS.md). Fetch upstream, compare ancestry and merge missing default-branch commits without rewriting fork history. Review conflicts and rerun affected tests. Report blocked/offline checks explicitly.

## Last verified: 2026-12-30

- Upstream: `https://github.com/lelouchcodes11/cs3d.git`
- Default branch checked: `main`
- Commit: `afde8f50d31b4587fb240d8c9a88ed0dcaf26301` (upstream 1.6.1).
- Result: merged into `feature/cs3d-1.6-linux-tv` in a separate worktree. The fork now has the version number 1.6.1.
- Retained: e-cloudstream branding, installer identity and data location, fork-owned update URLs and prerelease rules, account rows, cloud title progress and the fork's documentation. The Android `InAppUpdater.kt` stays deleted.
- New because of upstream's extension sandbox: account rows of sandboxed extensions go through `isolate/ResumeLink.kt`, see [NATIVE_EXTENSION_RESUME.md](NATIVE_EXTENSION_RESUME.md).
- Hardware, signed-in and Linux acceptance remain separate from the automated tests.

## Earlier: 2026-10-25

- Commit `b9085f8` (upstream 1.0.7), merged with the fork's branding, updater, touch controls and cloud progress retained.

Do not treat this record as permission to skip fetching on the next task. `UPSTREAM_COMMIT` at the repository root describes the inherited engine import, not the last cs3d fork synchronization.
