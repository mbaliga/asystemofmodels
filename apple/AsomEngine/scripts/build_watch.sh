#!/usr/bin/env bash
# Spike S2-W1: CPU-only llama.cpp for watchOS, packaged as Artifacts/LlamaWatch.xcframework (module LlamaWatch).
# macOS with Xcode and cmake only. CI-ONLY here: the authoring container has no Xcode.
#
#   apple/AsomEngine/scripts/build_watch.sh
#
# Slices (static libllama + libggml* + vendor-hash combined into one libLlamaWatch.a each):
#   watchos            arm64 + arm64_32 (lipo)     device. arm64_32 is ILP32: if it fails to compile the script
#                                                   records BLOCKED(S2-W1 arm64_32: <error>) and continues with arm64
#   watchos-simulator  arm64                        simulator (inference runs here, E3)
#
# Output (gitignored):
#   Artifacts/LlamaWatch.xcframework
#   Artifacts/watch-status.json    per-slice result, the S2-W1 record
#   Artifacts/watch-manifest.json  lock commit/tree + sha256 per slice binary
#
# Exit codes: 0 = at least the arm64 device slice and the simulator slice built; 1 = BLOCKED(S2-W1 ...);
#             2 = not macOS.
set -uo pipefail

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "BLOCKED(not macOS): build_watch.sh needs Xcode" >&2
  exit 2
fi

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
pkg="$(cd "$here/.." && pwd)"
repo="$(cd "$pkg/../.." && pwd)"
lock="$repo/engine/llama.lock"
src="$pkg/build/llama.cpp"
work="$pkg/build/watch"
out="$pkg/Artifacts"
toolchain="$pkg/cmake/watchos.toolchain.cmake"
jobs="$(sysctl -n hw.logicalcpu)"

if [[ "${ASOM_WATCH_REUSE_SOURCE:-0}" != "1" || ! -d "$src/.git" ]]; then
  echo "== fetching the pinned llama.cpp (commit + tree verified)"
  rm -rf "$src"
  python3 -I "$repo/tools/engine/fetch_llama.py" --lock "$lock" --dest "$src" || { echo "BLOCKED(S2-W1 fetch)"; exit 1; }
fi

rm -rf "$work"
mkdir -p "$work" "$out"
: > "$work/options.txt"
status="$work/status.tsv"
: > "$status"

# The mandatory network-safety floor (tools/engine/README.md) plus the CPU-only watch settings.
CMAKE_OPTS=(
  -DCMAKE_BUILD_TYPE=Release
  -DBUILD_SHARED_LIBS=OFF
  -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_EXAMPLES=OFF
  -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_APP=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF
  -DLLAMA_CONNECT=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_TOOLS_INSTALL=OFF
  -DGGML_METAL=OFF -DGGML_NATIVE=OFF -DGGML_BLAS=OFF -DGGML_ACCELERATE=OFF -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF
  # ggml's _DARWIN_C_SOURCE is keyed on the CMake system names Darwin/iOS/tvOS, not watchOS.
  "-DCMAKE_C_FLAGS=-D_DARWIN_C_SOURCE -Wno-unused-command-line-argument"
  "-DCMAKE_CXX_FLAGS=-D_DARWIN_C_SOURCE -Wno-unused-command-line-argument"
)

# build_slice <sdk> <arch>  ->  $work/<sdk>-<arch>/libLlamaWatch.a ; records a status line; returns 0/1
build_slice() {
  local sdk="$1" arch="$2" dir="$work/$1-$2"
  local log="$work/$sdk-$arch.log"
  echo "== configure + build $sdk $arch"
  {
    cmake -S "$src" -B "$dir" -G "Unix Makefiles" \
      -DCMAKE_TOOLCHAIN_FILE="$toolchain" -DASOM_WATCH_SDK="$sdk" -DASOM_WATCH_ARCH="$arch" \
      "${CMAKE_OPTS[@]}" \
    && cmake --build "$dir" --target llama -j "$jobs"
  } > "$log" 2>&1
  local rc=$?
  if [[ $rc -ne 0 ]]; then
    local tail_msg
    tail_msg="$(grep -E 'error|Error|FAILED' "$log" | tail -n 5 | tr '\n\t' '  ' | cut -c1-600)"
    [[ -z "$tail_msg" ]] && tail_msg="$(tail -n 5 "$log" | tr '\n\t' '  ' | cut -c1-600)"
    printf '%s\t%s\tFAIL\t%s\n' "$sdk" "$arch" "$tail_msg" >> "$status"
    echo "FAILED $sdk $arch: $tail_msg" >&2
    tail -n 40 "$log" >&2
    return 1
  fi
  bash "$here/verify_cmake_cache.sh" "$sdk-$arch" "$dir/CMakeCache.txt" "$work/options.txt" \
    GGML_METAL GGML_NATIVE BUILD_SHARED_LIBS || { printf '%s\t%s\tFAIL\tCMake options not as required\n' "$sdk" "$arch" >> "$status"; return 1; }
  local libs=()
  while IFS= read -r f; do libs+=("$f"); done < <(find "$dir" -name '*.a' -type f | sort)
  if [[ ${#libs[@]} -eq 0 ]]; then
    printf '%s\t%s\tFAIL\tno static libraries produced\n' "$sdk" "$arch" >> "$status"
    return 1
  fi
  printf '   archives: %s\n' "${libs[*]##*/}"
  xcrun libtool -static -o "$dir/libLlamaWatch.a" "${libs[@]}" 2>/dev/null || {
    printf '%s\t%s\tFAIL\tlibtool combine failed\n' "$sdk" "$arch" >> "$status"; return 1; }
  printf '%s\t%s\tOK\t%s\n' "$sdk" "$arch" "$dir/libLlamaWatch.a" >> "$status"
  return 0
}

ok_dev_arm64=0; ok_dev_arm6432=0; ok_sim=0
build_slice watchos arm64 && ok_dev_arm64=1
build_slice watchos arm64_32 && ok_dev_arm6432=1
build_slice watchsimulator arm64 && ok_sim=1

if [[ $ok_dev_arm6432 -eq 0 ]]; then
  err="$(awk -F'\t' '$1=="watchos" && $2=="arm64_32" {print $4}' "$status")"
  echo "BLOCKED(S2-W1 arm64_32: ${err}) -- continuing with arm64 slices; arm64_32 runtime is device-only (NDV)"
fi

# Headers: llama.h pulls in these (all textual includes of the one LlamaWatch module).
hdrs="$work/Headers"
rm -rf "$hdrs"; mkdir -p "$hdrs"
for h in include/llama.h ggml/include/ggml.h ggml/include/ggml-alloc.h ggml/include/ggml-backend.h \
         ggml/include/ggml-cpu.h ggml/include/ggml-opt.h ggml/include/gguf.h; do
  cp "$src/$h" "$hdrs/"
done
cat > "$hdrs/module.modulemap" <<'EOF'
module LlamaWatch {
    header "llama.h"
    header "ggml.h"
    header "ggml-alloc.h"
    header "ggml-backend.h"
    header "ggml-cpu.h"
    header "ggml-opt.h"
    header "gguf.h"
    link "c++"
    export *
}
EOF

# Assemble slices and the xcframework.
XC_ARGS=()
if [[ $ok_dev_arm64 -eq 1 ]]; then
  dev="$work/device"; mkdir -p "$dev"
  if [[ $ok_dev_arm6432 -eq 1 ]]; then
    xcrun lipo -create "$work/watchos-arm64/libLlamaWatch.a" "$work/watchos-arm64_32/libLlamaWatch.a" -output "$dev/libLlamaWatch.a"
  else
    cp "$work/watchos-arm64/libLlamaWatch.a" "$dev/libLlamaWatch.a"
  fi
  XC_ARGS+=(-library "$dev/libLlamaWatch.a" -headers "$hdrs")
fi
if [[ $ok_sim -eq 1 ]]; then
  XC_ARGS+=(-library "$work/watchsimulator-arm64/libLlamaWatch.a" -headers "$hdrs")
fi

write_status() {
  python3 -I - "$status" "$out/watch-status.json" "$ok_dev_arm6432" <<'PY'
import json, sys
rows = [l.rstrip("\n").split("\t") for l in open(sys.argv[1]) if l.strip()]
doc = {"spike": "S2-W1", "slices": {}}
for sdk, arch, res, detail in rows:
    key = "%s-%s" % (sdk, arch)
    if res == "OK":
        doc["slices"][key] = "OK"
    elif arch == "arm64_32":
        doc["slices"][key] = "BLOCKED(S2-W1 arm64_32: %s)" % detail
    else:
        doc["slices"][key] = "BLOCKED(S2-W1 %s: %s)" % (key, detail)
doc["arm64_32_runtime"] = "NEEDS-DEVICE-VALIDATION"
open(sys.argv[2], "w").write(json.dumps(doc, indent=2, sort_keys=True) + "\n")
PY
}
write_status
cat "$out/watch-status.json"

if [[ $ok_dev_arm64 -eq 0 || $ok_sim -eq 0 ]]; then
  echo "BLOCKED(S2-W1): the arm64 device slice or the simulator slice did not build; see above" >&2
  exit 1
fi

rm -rf "$out/LlamaWatch.xcframework"
xcrun xcodebuild -create-xcframework "${XC_ARGS[@]}" -output "$out/LlamaWatch.xcframework" || {
  echo "BLOCKED(S2-W1 xcframework packaging)" >&2; exit 1; }

echo "== no-network symbol check on every slice archive"
python3 -I "$repo/tools/engine/check_no_network_symbols.py" \
  "$work/watchsimulator-arm64/libLlamaWatch.a" "$work/watchos-arm64/libLlamaWatch.a" \
  $( [[ $ok_dev_arm6432 -eq 1 ]] && echo "$work/watchos-arm64_32/libLlamaWatch.a" ) || exit 1

cp "$work/options.txt" "$out/watch-build-options.txt"
python3 -I "$here/make_manifest.py" watch --lock "$lock" --xcframework "$out/LlamaWatch.xcframework" \
  --out "$out/watch-manifest.json" --options "$out/watch-build-options.txt" --status "$out/watch-status.json" || exit 1
cat "$out/watch-manifest.json"
echo "build_watch.sh: OK (UNSIGNED, not for release)"
