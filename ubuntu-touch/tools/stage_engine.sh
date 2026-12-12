#!/usr/bin/env bash
# Stages the llama.cpp libraries for the click (S2): copies engine/build/native/<os>-<arch>/ (engine/tools/build_native.sh) into
# runtime/stage/engine after tools/check_engine_tree.py checked it: every sha256 of native-manifest.json, no unlisted .so, RUNPATH $ORIGIN
# on every library and, with ASOM_UT_ENGINE_ARCH=aarch64 (the default), the aarch64 ELF machine. UNSIGNED, not for release.
#   usage: stage_engine.sh [<engine build dir>]      default: engine/build/native/linux-aarch64
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
repo="$(cd "$root/.." && pwd)"
arch="${ASOM_UT_ENGINE_ARCH:-aarch64}"
src="${1:-$repo/engine/build/native/linux-$arch}"
stage="${ASOM_UT_STAGE:-$root/runtime/stage}/engine"
[ -f "$src/native-manifest.json" ] || { echo "stage_engine: $src/native-manifest.json does not exist: run engine/tools/build_native.sh first" >&2; exit 1; }
python3 "$root/tools/check_engine_tree.py" "$src" --arch "$arch"
rm -rf "$stage"
mkdir -p "$stage"
cp -p "$src"/*.so "$src/native-manifest.json" "$stage/"
python3 "$root/tools/check_engine_tree.py" "$stage" --arch "$arch" >/dev/null
echo "stage_engine: $(ls "$stage" | wc -l) files, $(du -k "$stage" | cut -f1) KiB staged at $stage"
