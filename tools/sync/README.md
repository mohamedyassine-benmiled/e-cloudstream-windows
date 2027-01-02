# E-Cloudstream Sync launcher in e-cloudstream packages

Every Windows and Linux package built from this repository carries the E-Cloudstream Sync
launcher together with a pinned, verified official Node.js 24 runtime. The app's
Sync settings page starts that bundled launcher; users do not need to install
Node.js themselves.

## Layout inside the packages

The launcher sits next to the jpackage application:

| Package | Launcher path relative to the app executable |
|---|---|
| Windows portable folder, portable ZIP, MSI, setup EXE | `<folder of CloudStream.exe>/eimon-sync/` |
| Linux app image, `.tar.gz`, `.deb`, `.AppImage`, `.pkg.tar.xz`, `.rpm` | `<parent of bin>/eimon-sync/` (for example `/opt/cloudstream/eimon-sync/`) |

Inside `eimon-sync/`:

```
node.exe                  Windows only: official Node.js v24.23.0 x64 binary
node                      Linux only:   official Node.js v24.23.0 x64 binary (executable)
src/launcher.mjs          launcher entry point
src/*.mjs                 allowlisted runtime modules imported by the launcher
package.json              runtime manifest from e-cloudstream-sync
vendor-manifest.json      exact vendored files, sizes and SHA-256 hashes
RUNTIME-NOTICE.txt        provenance summary for the launcher and Node.js runtime
LICENSE-node.txt          official Node.js LICENSE (Node.js and bundled components)
```

The existing application `LICENSE` stays at the package root; the Linux `.deb`,
`.pkg.tar.xz` and `.rpm` also install `LICENSE-node.txt` and `RUNTIME-NOTICE.txt`
under their documentation/license folders.

## Pinned Node.js runtime

`tools/sync/node-runtime.json` is the single source of truth:

- Version `24.23.0`, official builds from `https://nodejs.org/dist/v24.23.0/`.
- Windows x64 archive `node-v24.23.0-win-x64.zip` and Linux x64 archive
  `node-v24.23.0-linux-x64.tar.xz`, with pinned archive, binary and license
  SHA-256 hashes and sizes (hashes taken from the official `SHASUMS256.txt` and
  computed from the verified archives).
- The Gradle task `stageSyncBundle` downloads an archive only when the local
  cache (`app/build/eimon-sync/cache`, or `-PsyncNodeCache=<dir>`) is missing or
  fails verification, checks archive SHA-256 and size, extracts only the
  `node`/`node.exe` binary and `LICENSE`, checks those hashes, and runs
  `node --version` to confirm `v24.23.0` before anything is packaged.
- The archive is never committed; the build output stays under the ignored
  `app/build/` and `dist/` folders.

To update Node.js later, update the version, URLs, sizes and all hashes in
`node-runtime.json` from the official release checksums, then run the package
gates below.

## Vendored launcher sources and allowlist

The launcher source lives in the private `e-cloudstream-sync` repository.
`tools/sync/allowlist.json` lists the exact runtime closure of `src/launcher.mjs`
(10 files: `package.json` plus 9 modules under `src/`: `client.mjs`,
`connect.mjs`, `crypto.mjs`, `launcher.mjs`, `merge.mjs`, `pairing.mjs`,
`prefs.mjs`, `profile.mjs` and `types.mjs`).

`src/server.mjs` and `src/owner.mjs` are server-only and deliberately not
published: `parsePairing` and `ID_RE` live in `src/types.mjs`, so the launcher
imports them from `types.mjs` instead of `server.mjs`. `src/healthcheck.mjs`,
`web/`, tests, Docker/Compose files, documentation, `.env`, certificates,
databases, backups and any server data are intentionally excluded as well.

`tools/sync/vendor-sync.mjs` (Node.js built-ins only, no network, no git, no
credentials):

```sh
# Re-vendor the allowlisted files into tools/eimon-sync/ from the sibling checkout
node tools/sync/vendor-sync.mjs --source ../e-cloudstream-sync

# Re-check tools/eimon-sync/ against the source and manifest
node tools/sync/vendor-sync.mjs --source ../e-cloudstream-sync --check
```

The script copies only allowlisted regular files (no symlinks or path escapes),
refuses missing or unexpected files, rejects `src/server.mjs` and `src/owner.mjs`,
requires the allowlist to contain the exact runtime import closure, scans every
file for private keys, common token formats, private IPv4 literals and the
forbidden personal/server literal prefixes in `allowlist.json` (`192.168.`,
`C:\Users`, `I:\`), and writes a deterministic `vendor-manifest.json` with each
file's SHA-256 and size. It defaults `--source` to `$E_CLOUDSTREAM_SYNC_SOURCE` (legacy `$EIMON_SYNC_SOURCE`) or the
sibling `../e-cloudstream-sync`, and `--out` to `tools/eimon-sync`.

`stageSyncBundle` re-checks the manifest, exact file set, allowlist paths and
forbidden content on every packaging build, so a committed vendoring folder is
gated as well as a locally staged one.

## Tracked vendored files and immutable bytes

`tools/eimon-sync/` contains only the allowlisted runtime files plus
`vendor-manifest.json`. `.gitignore` ignores everything else in that folder
(runtime binaries, downloads, data, secrets, `server.mjs`, `owner.mjs`, etc.)
and unignores only those intended runtime paths. `.gitattributes` marks
`tools/eimon-sync/**` with `-text`, so Git never converts line endings and the
vendored files stay byte-for-byte identical to the hashes in
`vendor-manifest.json` on every checkout. The public packaging workflow
(`.github/workflows/native-test-build.yml`) builds from these committed files;
no private repository checkout and no private CI credentials are used by any
workflow.

## Final release procedure

1. In the private `e-cloudstream-sync` checkout, run its full test suite with
   Node.js 24.23.0 (`node --test`). Make sure the working tree has the intended
   launcher revision.
2. From this repository, run
   `node tools/sync/vendor-sync.mjs --source ../e-cloudstream-sync` (Node.js
   24, no dependencies). It rewrites `tools/eimon-sync/` with only the
   allowlisted runtime files and a fresh `vendor-manifest.json`.
3. Review the vendored files: confirm the allowlist still covers the exact
   import closure of `src/launcher.mjs` (add new runtime files to
   `allowlist.json` if needed) and confirm there are no tests, docs, `.env`,
   `data/`, `backups/`, certificates, databases, personal names, LAN addresses,
   `server.mjs`, `owner.mjs` or secrets. `vendor-sync.mjs --check` must pass.
4. Stage `tools/sync/`, `.gitignore`, `.gitattributes` and the intended
   `tools/eimon-sync/` paths, then commit. Verify `git ls-files tools/eimon-sync`
   is exactly the allowlist files plus `vendor-manifest.json` (no `node.exe`,
   `node`, archives, data, docs, `server.mjs` or `owner.mjs`), and that
   `git check-attr text tools/eimon-sync/src/launcher.mjs` reports `unset`.
5. Run the package gates locally or let the public workflow run. No private
   credentials, tokens or repository access are needed in GitHub Actions: the
   workflow builds from the committed `tools/eimon-sync/`, downloads and
   verifies the official Node.js runtime from `nodejs.org`, and the package
   verification scripts check the resulting artifacts before upload/publish.
6. To ship a later launcher change, repeat steps 1-5 and commit the updated
   allowlisted files and manifest.

## Package gates and verification

- Windows `stageSyncBundle` feeds `portableDist`/`portableZip` and
  `installerImage` (used by `installerMsi` and the Inno Setup `-setup.exe`).
  `tools/sync/verify-windows-packages.ps1` verifies the portable folder, the
  installer app image, the MSI File/WixRemoveFolderEx tables, the setup EXE and
  runs the bundled launcher with an isolated temporary home. The MSI File,
  portable folder, installer image and portable ZIP gates require every runtime
  module in `allowlist.json` and reject `server.mjs` and `owner.mjs`.
- Linux `stageSyncBundle` feeds `linuxImage`, which feeds `linuxTar`,
  `linuxDeb`, `linuxAppImage`, `linuxArch` and `linuxRpm`.
  `tools/sync/verify-linux-packages.sh` extracts all five packages into a
  temporary folder, verifies the exact bundle files/hashes, requires every
  runtime module in `allowlist.json`, rejects `server.mjs` and `owner.mjs`,
  checks executable mode and runs the bundled launcher with an isolated
  temporary home.
- Installer cleanup: the Inno Setup script deletes `{app}\eimon-sync` on
  install/uninstall and `tools/patch-msi.ps1` adds an `eimon-sync` folder wipe
  next to `app` and `runtime`. User data lives outside `{app}` (Windows:
  `%LOCALAPPDATA%\EimonSync`, Linux: `~/.local/share/eimon-sync`) and is never
  touched by these cleanups.
- The release workflow still publishes exactly 3 Windows and 5 Linux packages
  plus `SHA256SUMS.txt`, all as an unofficial prerelease.

## Local staging note

Only the allowlisted runtime files and `vendor-manifest.json` belong in
`tools/eimon-sync/`; everything else there and all of `app/build/` and `dist/`
stays ignored. Re-run `vendor-sync.mjs` rather than editing vendored files by
hand. Tests must use isolated `APPDATA`, `LOCALAPPDATA`, `TEMP` and
`E_CLOUDSTREAM_SYNC_HOME` folders and must never touch real user profiles, devices or
installations.
