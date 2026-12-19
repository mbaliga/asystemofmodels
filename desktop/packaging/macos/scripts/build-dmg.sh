#!/usr/bin/env bash
# build-dmg.sh: an UNSIGNED disk image around the app bundle (S3 stage C). Not notarised, not for release.
#   build-dmg.sh --app <asom-node.app> [--out <dir>] [--version <ver>]
set -euo pipefail
app=""; out=""; ver="0.0.0-scaffold"
while [ "$#" -gt 0 ]; do case "$1" in --app) app="$2"; shift 2 ;; --out) out="$2"; shift 2 ;; --version) ver="$2"; shift 2 ;; -h|--help) sed -n '2,4p' "$0"; exit 0 ;; *) echo "build-dmg: unknown argument $1" >&2; exit 2 ;; esac; done
[ "$(uname -s)" = Darwin ] && [ -d "$app/Contents/MacOS" ] || { echo "build-dmg: needs macOS and --app <asom-node.app>" >&2; exit 2; }
[ -n "$out" ] || out="$(dirname "$app")"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
stage="$(mktemp -d)"; trap 'rm -rf "$stage"' EXIT
cp -R "$app" "$stage/"
ln -s /Applications "$stage/Applications"
printf 'UNSIGNED, ad-hoc signed, not notarised, NOT FOR RELEASE.\nFirst start: right-click asom-node.app, Open (Gatekeeper asks once for an unsigned app).\n' > "$stage/README-UNSIGNED.txt"
dmg="$out/asom-desktop-$ver-macos-$(uname -m)-UNSIGNED-not-for-release.dmg"
rm -f "$dmg"
hdiutil create -volname "asom (UNSIGNED)" -srcfolder "$stage" -ov -format UDZO "$dmg" >/dev/null
echo "dmg: $dmg"
