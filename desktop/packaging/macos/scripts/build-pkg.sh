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
# the bundle must NOT be relocatable: otherwise `installer` updates any other copy with the same identifier (the CI image, a dmg copy) instead of writing /Applications/asom-node.app
cplist="$root/../asom-components.$$.plist"; trap 'rm -rf "$root" "$cplist"' EXIT
pkgbuild --analyze --root "$root" "$cplist" >/dev/null
n="$(/usr/libexec/PlistBuddy -c "Print" "$cplist" | grep -c 'BundleIsRelocatable' || true)"
[ "$n" -ge 1 ] || { echo "build-pkg: the component plist lists no bundle" >&2; exit 1; }
i=0; while [ "$i" -lt "$n" ]; do /usr/libexec/PlistBuddy -c "Set :$i:BundleIsRelocatable false" "$cplist"; i=$((i+1)); done
pkgbuild --root "$root" --component-plist "$cplist" --identifier xyz.mdhv.asom.desktop.pkg --version "$appver" --install-location /Applications "$pkg" >/dev/null
echo "pkg: $pkg"
