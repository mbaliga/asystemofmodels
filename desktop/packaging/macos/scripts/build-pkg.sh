#!/usr/bin/env bash
# build-pkg.sh: an UNSIGNED component installer package (pkgbuild) that installs asom-node.app into /Applications and runs no script (mode A: no pre or post install). Not for release.
#   build-pkg.sh --app <asom-node.app> [--out <dir>] [--version <ver>]
set -euo pipefail
app=""; out=""; ver="0.0.0-scaffold"
while [ "$#" -gt 0 ]; do case "$1" in --app) app="$2"; shift 2 ;; --out) out="$2"; shift 2 ;; --version) ver="$2"; shift 2 ;; -h|--help) sed -n '2,4p' "$0"; exit 0 ;; *) echo "build-pkg: unknown argument $1" >&2; exit 2 ;; esac; done
[ "$(uname -s)" = Darwin ] && [ -d "$app/Contents/MacOS" ] || { echo "build-pkg: needs macOS and --app <asom-node.app>" >&2; exit 2; }
[ -n "$out" ] || out="$(dirname "$app")"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
appver="$(printf '%s' "$ver" | sed -n 's/^\([0-9]\{1,\}\(\.[0-9]\{1,\}\)\{0,2\}\).*/\1/p')"; [ -n "$appver" ] || appver="0.0.0"
root="$(mktemp -d)"; trap 'rm -rf "$root"' EXIT
cp -R "$app" "$root/"
pkg="$out/asom-desktop-$ver-macos-$(uname -m)-UNSIGNED-not-for-release.pkg"
rm -f "$pkg"
pkgbuild --root "$root" --identifier xyz.mdhv.asom.desktop.pkg --version "$appver" --install-location /Applications "$pkg" >/dev/null
echo "pkg: $pkg"
