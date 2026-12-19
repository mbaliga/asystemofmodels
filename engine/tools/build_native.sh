#!/usr/bin/env bash
# build_native.sh: build the asom_engine native library for THIS Linux or macOS host.
#
#   engine/tools/build_native.sh [--profile P] [--build-type Release] [--jobs N] [--src DIR] [--skip-fetch] [--cmake-arg ARG]...
#
# Fetches llama.cpp by engine/llama.lock (tools/engine/fetch_llama.py, never committed), configures engine/native with the
# mandatory no-network options, builds, runs tools/engine/check_no_network_symbols.py on EVERY produced library, stages
#   <repo>/engine/build/native/<os>-<arch>/   (os: linux|macos, arch: x86_64|aarch64)
# with every .so/.dylib and native-manifest.json, then runs engine/tools/check_native_layout.py on the stage.
# Prints the stage directory as the last line ("STAGE=<dir>"). Other packages call this script unchanged.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
profile=""
build_type="Release"
jobs=""
src=""
skip_fetch=0
extra=()
while [ $# -gt 0 ]; do
  case "$1" in
    --profile) profile="$2"; shift 2 ;;
    --build-type) build_type="$2"; shift 2 ;;
    --jobs) jobs="$2"; shift 2 ;;
    --src) src="$2"; shift 2 ;;
    --skip-fetch) skip_fetch=1; shift ;;
    --cmake-arg) extra+=("$2"); shift 2 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

case "$(uname -s)" in
  Linux) os=linux ;;
  Darwin) os=macos ;;
  *) echo "build_native.sh supports Linux and macOS; use build_native.ps1 on Windows" >&2; exit 2 ;;
esac
case "$(uname -m)" in
  x86_64|amd64) arch=x86_64 ;;
  aarch64|arm64) arch=aarch64 ;;
  *) echo "unsupported CPU: $(uname -m)" >&2; exit 2 ;;
esac

if [ -z "$profile" ]; then
  if [ "$os" = macos ] && [ "$arch" = aarch64 ]; then profile=macos-arm64-metal
  elif [ "$os" = macos ]; then profile=macos-x86_64-avx2
  else profile=dl; fi
fi
if [ -z "$jobs" ]; then
  jobs="$( (nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 2) )"
fi

build="$repo/engine/build"
stage="$build/native/$os-$arch"
llama_src="${src:-$build/llama-src}"
cbuild="$build/cmake-$os-$arch"
mkdir -p "$build"

if [ "$skip_fetch" -eq 0 ] && [ -z "$src" ]; then
  rm -rf "$llama_src"
  python3 -I "$repo/tools/engine/fetch_llama.py" --lock "$repo/engine/llama.lock" --dest "$llama_src"
fi

cmake_args=(-S "$repo/engine/native" -B "$cbuild" -DCMAKE_BUILD_TYPE="$build_type"
  -DLLAMA_SRC_DIR="$llama_src" -DASOM_PROFILE="$profile")
if [ "$os" = macos ]; then
  if [ "$arch" = aarch64 ]; then cmake_args+=(-DCMAKE_OSX_ARCHITECTURES=arm64); else cmake_args+=(-DCMAKE_OSX_ARCHITECTURES=x86_64); fi
  cmake_args+=(-DCMAKE_OSX_DEPLOYMENT_TARGET=13.3)
fi
# Test the length first: expanding an EMPTY array is an unbound variable under `set -u` in bash 3.2 (the macOS system bash).
if [ "${#extra[@]}" -gt 0 ]; then cmake_args+=("${extra[@]}"); fi

echo "== configure ($os-$arch, profile $profile)"
cmake "${cmake_args[@]}"
echo "== build"
cmake --build "$cbuild" --config "$build_type" -j "$jobs"

echo "== no-network symbol check"
libs=()
for f in "$cbuild"/out/*.so "$cbuild"/out/*.dylib; do [ -e "$f" ] && libs+=("$f"); done
[ "${#libs[@]}" -gt 0 ] || { echo "no libraries were produced" >&2; exit 1; }
python3 -I "$repo/tools/engine/check_no_network_symbols.py" "${libs[@]}"

echo "== stage"
cnote="$( (c++ --version 2>/dev/null || true) | head -1 )"
python3 -I "$repo/engine/tools/make_manifest.py" --build-dir "$cbuild" --stage-dir "$stage" --os "$os" --arch "$arch" --compiler-note "$cnote"

echo "== library resolution and loadOrder"
python3 -I "$repo/engine/tools/check_native_layout.py" "$stage"

echo "STAGE=$stage"
