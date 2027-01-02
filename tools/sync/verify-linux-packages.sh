#!/usr/bin/env bash
# Verifies the bundled E-Cloudstream Sync launcher and pinned Node.js runtime in every
# Linux package produced by :app:linuxPackages (.tar.gz, .deb, .AppImage,
# .pkg.tar.xz, .rpm). Read-only: extracts into a temporary folder only.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../.." && pwd)"
release_dir="${1:-$repo_root/dist/release}"

version="$(sed -n 's/^val desktopVersion = "\([^"]*\)".*/\1/p' "$repo_root/app/build.gradle.kts" | head -n1)"
if [ -z "$version" ]; then echo "desktopVersion not found in app/build.gradle.kts" >&2; exit 1; fi
node_version="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["version"])' "$repo_root/tools/sync/node-runtime.json")"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

check_bundle() {
  local root="$1" label="$2"
  local sync="$root/eimon-sync"
  python3 - "$sync" "$repo_root/tools/sync/allowlist.json" "$repo_root/tools/sync/node-runtime.json" <<'PY'
import hashlib, json, os, sys
sync, allowlist_path, pin_path = sys.argv[1:4]
allow = json.load(open(allowlist_path, encoding='utf-8'))
pin = json.load(open(pin_path, encoding='utf-8'))
target = pin['targets']['linux-x64']
forbidden_modules = {'src/server.mjs', 'src/owner.mjs'}
if set(allow['files']) & forbidden_modules:
    raise SystemExit(f'tools/sync/allowlist.json includes excluded server-only modules: {sorted(set(allow["files"]) & forbidden_modules)}')
expected_files = set(allow['files']) | {'vendor-manifest.json', 'RUNTIME-NOTICE.txt', target['bundleBinary'], target['bundleLicense']}
if not os.path.isdir(sync):
    raise SystemExit(f'missing eimon-sync folder: {sync}')
actual_files = set()
actual_dirs = set()
for cur, dirs, files in os.walk(sync):
    for d in dirs:
        actual_dirs.add(os.path.relpath(os.path.join(cur, d), sync).replace(os.sep, '/'))
    for name in files:
        full = os.path.join(cur, name)
        if os.path.islink(full):
            raise SystemExit(f'symlink in bundle: {full}')
        actual_files.add(os.path.relpath(full, sync).replace(os.sep, '/'))
if actual_files & forbidden_modules:
    raise SystemExit(f'bundle contains excluded server-only modules: {sorted(actual_files & forbidden_modules)}')
if actual_files != expected_files:
    raise SystemExit(f'file mismatch: missing={sorted(expected_files - actual_files)} unexpected={sorted(actual_files - expected_files)}')
unexpected_dirs = actual_dirs - {'src'}
if unexpected_dirs:
    raise SystemExit(f'unexpected folders: {sorted(unexpected_dirs)}')
def sha(path):
    h = hashlib.sha256()
    with open(path, 'rb') as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()
manifest = json.load(open(os.path.join(sync, 'vendor-manifest.json'), encoding='utf-8'))
if set(manifest.get('files', {})) != set(allow['files']):
    raise SystemExit('vendor-manifest.json does not match tools/sync/allowlist.json')
for rel in allow['files']:
    path = os.path.join(sync, *rel.split('/'))
    entry = manifest['files'][rel]
    if os.path.getsize(path) != entry['size'] or sha(path) != entry['sha256']:
        raise SystemExit(f'{rel} does not match vendor-manifest.json')
node = os.path.join(sync, target['bundleBinary'])
if os.path.getsize(node) != target['binarySize'] or sha(node) != target['binarySha256']:
    raise SystemExit('node binary does not match the pin')
license_file = os.path.join(sync, target['bundleLicense'])
if os.path.getsize(license_file) != target['licenseSize'] or sha(license_file) != target['licenseSha256']:
    raise SystemExit('Node.js license does not match the pin')
PY
  local node="$sync/node"
  if [ ! -x "$node" ]; then echo "$label: eimon-sync/node is not executable" >&2; exit 1; fi
  local reported
  reported="$("$node" --version)"
  if [ "$reported" != "v$node_version" ]; then echo "$label: node reported $reported, expected v$node_version" >&2; exit 1; fi
  local safe_label="${label//[^A-Za-z0-9]/_}"
  local scratch="$work/smoke-$safe_label"
  mkdir -p "$scratch/Roaming" "$scratch/Local" "$scratch/data"
  local out
  out="$(env E_CLOUDSTREAM_SYNC_HOME="$scratch/data" XDG_DATA_HOME="$scratch/Local" HOME="$scratch/Roaming" "$node" "$sync/src/launcher.mjs" profile list)"
  if [ "$out" != "No profiles yet." ]; then echo "$label: launcher smoke test failed: $out" >&2; exit 1; fi
  echo "$label: eimon-sync OK (Node v$node_version, launcher smoke test OK)"
}

tar_file="$release_dir/CloudStream-$version-linux-x64.tar.gz"
deb_file="$release_dir/CloudStream-$version-linux-x64.deb"
appimage_file="$release_dir/CloudStream-$version-linux-x64.AppImage"
arch_file="$release_dir/CloudStream-$version-linux-x64.pkg.tar.xz"
rpm_file="$release_dir/CloudStream-$version-linux-x64.rpm"
for f in "$tar_file" "$deb_file" "$appimage_file" "$arch_file" "$rpm_file"; do
  if [ ! -f "$f" ]; then echo "missing Linux package: $f" >&2; exit 1; fi
done

mkdir -p "$work/tar" "$work/deb" "$work/appimage" "$work/arch" "$work/rpm"

tar -xzf "$tar_file" -C "$work/tar"
check_bundle "$work/tar/CloudStream" "tar.gz"

dpkg-deb -x "$deb_file" "$work/deb"
check_bundle "$work/deb/opt/cloudstream" "deb"
for doc in LICENSE-node.txt RUNTIME-NOTICE.txt; do
  if [ ! -f "$work/deb/usr/share/doc/cloudstream/$doc" ]; then echo "deb is missing usr/share/doc/cloudstream/$doc" >&2; exit 1; fi
done

cp "$appimage_file" "$work/appimage/CloudStream.AppImage"
chmod +x "$work/appimage/CloudStream.AppImage"
(cd "$work/appimage" && ./CloudStream.AppImage --appimage-extract >/dev/null)
check_bundle "$work/appimage/squashfs-root/usr/opt/cloudstream" "AppImage"

tar -xJf "$arch_file" -C "$work/arch"
check_bundle "$work/arch/opt/cloudstream" "pkg.tar.xz"
for doc in LICENSE-node.txt RUNTIME-NOTICE.txt; do
  if [ ! -f "$work/arch/usr/share/licenses/cloudstream/$doc" ]; then echo "Arch package is missing usr/share/licenses/cloudstream/$doc" >&2; exit 1; fi
done

for tool in rpm2cpio cpio; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "release package verification requires $tool for full RPM extraction and hash/smoke checks" >&2
    exit 1
  fi
done
(cd "$work/rpm" && rpm2cpio "$rpm_file" | cpio -idm --quiet)
check_bundle "$work/rpm/opt/cloudstream" "rpm"
for doc in LICENSE-node.txt RUNTIME-NOTICE.txt; do
  if [ ! -f "$work/rpm/usr/share/licenses/cloudstream/$doc" ]; then echo "rpm is missing /usr/share/licenses/cloudstream/$doc" >&2; exit 1; fi
done

echo "Linux package verification passed."
