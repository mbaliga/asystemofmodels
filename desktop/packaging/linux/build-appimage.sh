#!/usr/bin/env bash
# build-appimage.sh: the AppImage of the asom app image (S3 stage C, brief H). UNSIGNED, not for release.
#
#   build-appimage.sh --image <asom-desktop-<ver>-linux-<arch> dir> [--out <dir>] [--appimagetool <path> --runtime <path>]
#
# The AppImage holds the SAME jlink app image as the tarball, the deb and the rpm (no extra file, no test kit). `./asom-<ver>-<arch>.AppImage` runs the node (`--foreground`,
# `--mode=user`, ...); `./asom-<ver>-<arch>.AppImage cli <args>` runs the owner CLI. The systemd units are NOT in an AppImage (it is a per-user, run-in-place format): run it
# from a terminal or from your own user unit. FUSE 2 is needed to mount it; without FUSE use `--appimage-extract-and-run` (the tool says so).
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
image=""; out=""; tool=""; runtime=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --image) image="${2:-}"; shift 2 ;;
    --out) out="${2:-}"; shift 2 ;;
    --appimagetool) tool="${2:-}"; shift 2 ;;
    --runtime) runtime="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "build-appimage: unknown argument: $1" >&2; exit 2 ;;
  esac
done
die() { echo "build-appimage: $1" >&2; exit "${2:-1}"; }
[ -d "$image/lib/runtime" ] && [ -x "$image/bin/asom-node" ] || die "--image must be an app image made by build-app-image.sh" 2
image="$(cd "$image" && pwd)"; name="$(basename "$image")"
case "$name" in asom-desktop-*-linux-x86_64|asom-desktop-*-linux-aarch64) ;; *) die "unexpected image directory name '$name'" 2 ;; esac
arch="${name##*-linux-}"; ver="${name#asom-desktop-}"; ver="${ver%-linux-*}"
[ "$(uname -m)" = "$arch" ] || die "host is $(uname -m), image is $arch: an AppImage is built on its own architecture" 2
command -v mksquashfs >/dev/null || die "mksquashfs (squashfs-tools) is needed" 2
if [ -z "$tool" ]; then
  fetched="$("$here/fetch-appimagetool.sh")"; tool="$(printf '%s\n' "$fetched" | tail -2 | head -1)"; runtime="$(printf '%s\n' "$fetched" | tail -1)"
  echo "build-appimage: appimagetool and runtime: pinned downloads, checksum-verified by fetch-appimagetool.sh"
else
  [ -n "$runtime" ] || die "--runtime is required with --appimagetool" 2
  echo "build-appimage: appimagetool given explicitly, NOT verified by this script"
fi
[ -x "$tool" ] && [ -f "$runtime" ] || die "appimagetool or runtime missing" 2
[ -n "$out" ] || out="$(dirname "$image")/dist"
mkdir -p "$out"; out="$(cd "$out" && pwd)"

work="$(mktemp -d "$out/.appimage.XXXXXX")"; trap 'rm -rf "$work"' EXIT
dir="$work/AppDir"
mkdir -p "$dir/opt"
cp -a "$image" "$dir/opt/asom"
rm -f "$dir/opt/asom/install.sh" "$dir/opt/asom/uninstall.sh"
cat > "$dir/AppRun" <<'RUN'
#!/bin/sh
# asom AppImage entry: no argument expansion beyond the node's own, no environment hook.
HERE="$(dirname "$(readlink -f "$0")")"
if [ "${1:-}" = "cli" ]; then shift; exec "$HERE/opt/asom/bin/asom" "$@"; fi
exec "$HERE/opt/asom/bin/asom-node" "$@"
RUN
chmod 0755 "$dir/AppRun"
cat > "$dir/asom.desktop" <<'DESK'
[Desktop Entry]
Type=Application
Name=asom node
Comment=Sovereign model routing for your own devices (UNSIGNED, not for release)
Exec=AppRun --mode=user
Icon=asom
Categories=Utility;
Terminal=true
DESK
python3 - "$dir/asom.png" <<'PY'
import struct, sys, zlib
w = h = 64
row = b"\x00" + bytes([0x8E, 0x7B, 0xFF]) * w   # violet #8E7BFF, a plain tile: no brand art
raw = row * h
def chunk(t, d): return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
open(sys.argv[1], "wb").write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))
PY
cp "$dir/asom.png" "$dir/.DirIcon"
python3 "$here/../check-no-testkit.py" "$dir" >/dev/null || die "the AppDir failed the package check (test kit or launcher hook)" 1

target="$out/asom-$ver-$arch-UNSIGNED-not-for-release.AppImage"
rm -f "$target"
ARCH="$arch" "$tool" --appimage-extract-and-run --runtime-file "$runtime" --no-appstream "$dir" "$target" >"$work/tool.log" 2>&1 || { cat "$work/tool.log" >&2; die "appimagetool failed" 1; }
[ -x "$target" ] || die "no AppImage was produced" 1
echo "build-appimage: $(basename "$target") $(du -h "$target" | cut -f1)"
echo "appimage: $target"
