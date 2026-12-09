#!/usr/bin/env bash
# Builds Artifacts/llama.xcframework (iOS simulator, iOS device, macOS) from the llama.cpp tree pinned in
# engine/llama.lock, using the pin's own build-xcframework.sh. macOS with Xcode and cmake only. CI-ONLY here.
#
#   apple/AsomEngine/scripts/build_xcframework.sh
#
# Output (all gitignored, never committed):
#   build/llama.cpp                     the fetched, tree-verified source
#   Artifacts/llama.xcframework         the framework slices
#   Artifacts/manifest.json             lock commit + tree, slices, sha256 of every slice binary
#   Artifacts/build-options.txt         the CMake cache values that were verified
#
# FACTS about the pin (b12650, read from its build-xcframework.sh):
#   * it takes build names as arguments; we pass: ios-sim ios-device macos
#   * LLAMA_BUILD_APP/COMMON/EXAMPLES/TOOLS/TESTS/SERVER are ASSIGNED at the top of that script, not read from
#     the environment (only GGML_METAL_EMBED_LIBRARY has a ${VAR:-default}); exporting them would change nothing.
#     So the options are VERIFIED after the build from each build dir's CMakeCache.txt, and the build fails if
#     any mandatory option is not OFF. There is no environment override to fall back on at this pin.
#   * it passes -DLLAMA_OPENSSL=OFF on every build, sets LLAMA_BUILD_MTMD=ON (libmtmd.a is combined into the
#     framework; mtmd is a library, no tool, and the no-network symbol check below covers it)
#   * LLAMA_BUILD_UI, LLAMA_CONNECT default OFF; LLAMA_USE_PREBUILT_UI defaults ON but only matters when the UI
#     or server is built (ui/apps/chat), which LLAMA_BUILD_SERVER=OFF excludes. This script records the cached
#     value and fails if LLAMA_BUILD_UI is not OFF or any server/tool binary exists in a build dir.
set -euo pipefail

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "BLOCKED(not macOS): build_xcframework.sh needs Xcode" >&2
  exit 2
fi

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
pkg="$(cd "$here/.." && pwd)"
repo="$(cd "$pkg/../.." && pwd)"
lock="$repo/engine/llama.lock"
src="$pkg/build/llama.cpp"
out="$pkg/Artifacts"
BUILDS=(ios-sim ios-device macos)

echo "== fetching the pinned llama.cpp (commit + tree verified)"
rm -rf "$src"
python3 -I "$repo/tools/engine/fetch_llama.py" --lock "$lock" --dest "$src"

echo "== running the pin's build-xcframework.sh ${BUILDS[*]}"
(
  cd "$src"
  bash ./build-xcframework.sh "${BUILDS[@]}"
)

echo "== verifying the mandatory CMake options from each CMakeCache.txt"
mkdir -p "$out"
: > "$out/build-options.txt"
fail=0
for b in "${BUILDS[@]}"; do
  bash "$here/verify_cmake_cache.sh" "build-$b" "$src/build-$b/CMakeCache.txt" "$out/build-options.txt" || fail=1
done
if [[ "$fail" != 0 ]]; then
  echo "BLOCKED(llama.cpp CMake options): the pin's build script did not give the mandatory OFF options." >&2
  echo "The pin has no environment override for them; fix by changing engine/llama.lock or patching the script in a reviewed change." >&2
  exit 1
fi

echo "== collecting Artifacts/llama.xcframework"
rm -rf "$out/llama.xcframework"
cp -R "$src/build-apple/llama.xcframework" "$out/llama.xcframework"

echo "== no-network symbol check on every slice binary"
bins=()
while IFS= read -r f; do bins+=("$f"); done < <(find "$out/llama.xcframework" -type f -path '*llama.framework*' ! -name '*.plist' ! -name '*.h' ! -name '*.modulemap' ! -name '*.metallib' | while read -r f; do
  if file "$f" | grep -q 'Mach-O'; then echo "$f"; fi
done)
if [[ "${#bins[@]}" -lt 3 ]]; then echo "FAIL: expected >= 3 slice binaries, found ${#bins[@]}" >&2; exit 1; fi
python3 -I "$repo/tools/engine/check_no_network_symbols.py" "${bins[@]}"

echo "== manifest.json"
python3 -I "$here/make_manifest.py" xcframework \
  --lock "$lock" --xcframework "$out/llama.xcframework" --out "$out/manifest.json" \
  --options "$out/build-options.txt"
cat "$out/manifest.json"
echo "build_xcframework.sh: OK (UNSIGNED, not for release)"
