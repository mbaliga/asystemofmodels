#!/usr/bin/env bash
# Builds the UNSIGNED asom-loadgen package for the machine it runs on (jlink needs the target OS's own JDK, so each OS builds its own; hosted CI does that).
#
#   tools/mesh/package_loadgen.sh --os linux|windows|macos --arch <x86_64|aarch64|x64|arm64> [--out <dir>]
#
# Output: <out>/asom-loadgen-<os>-<arch>-UNSIGNED-not-for-release.zip (+ .sha256). Layout inside: asom-loadgen/{bin,lib,runtime}.
# lib = the :loadgen jars + their runtime closure + the OS host module (the DesktopPlatform the control-socket client is found through):
#   linux  -> :node (LinuxPlatform; the only host with a control transport in S3)
#   macos  -> :packaging:macos:macplatform, windows -> :packaging:windows:winplatform (BOTH have no control transport in S3, so the packaged tool exits 69 there and says why;
#             see docs/s3/FLEET.md "BLOCKED(node-defect)". They are included so that the day a transport exists no repackaging of the tool is needed.)
# runtime = a jlink image from the same module list the node packages use (desktop/packaging/linux/jlink-modules.txt, derived + added).
# This is never a release artifact: the name says so, and CI keeps it 7 days.
set -euo pipefail

os="" arch="" out=""
while [ $# -gt 0 ]; do
  case "$1" in
    --os) os="$2"; shift 2 ;;
    --arch) arch="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
case "$os" in linux|windows|macos) ;; *) echo "--os must be linux, windows or macos" >&2; exit 2 ;; esac
[ -n "$arch" ] || { echo "--arch is required" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
out="${out:-$repo/desktop/loadgen/build/dist}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"

case "$os" in
  linux) host=":node" ;;
  macos) host=":packaging:macos:macplatform" ;;
  windows) host=":packaging:windows:winplatform" ;;
esac

gradle_args=(-p "$repo/desktop" :loadgen:installDist "$host:jar" --console=plain -q)
if [ "$os" = linux ]; then gradle_args+=(:node:installDist); fi
"$repo/gradlew" "${gradle_args[@]}"

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
pkg="$stage/asom-loadgen"
mkdir -p "$pkg/bin" "$pkg/lib"
cp "$repo"/desktop/loadgen/build/install/asom-loadgen/lib/*.jar "$pkg/lib/"
if [ "$os" = linux ]; then
  # the node's runtime closure is a superset of what the host needs; names are unique per artifact, so a plain copy-if-absent merges them
  for j in "$repo"/desktop/node/build/install/asom-node/lib/*.jar; do [ -e "$pkg/lib/$(basename "$j")" ] || cp "$j" "$pkg/lib/"; done
else
  hostdir="$repo/desktop/$(echo "${host#:}" | tr ':' '/')"
  for j in "$hostdir"/build/libs/*.jar; do cp "$j" "$pkg/lib/"; done
fi

# the jlink image: the node packages' own module list (derived + added), so the TLS and JNA behaviour of the tool is the node's
# shellcheck source=/dev/null
source "$repo/desktop/packaging/linux/modules.sh"
mods="$( { modules_section "$repo/desktop/packaging/linux/jlink-modules.txt" derived; modules_section "$repo/desktop/packaging/linux/jlink-modules.txt" added; } | sort -u | modules_join )"
jlink --add-modules "$mods" --strip-debug --no-header-files --no-man-pages --output "$pkg/runtime"

cat > "$pkg/bin/asom-loadgen" <<'EOF'
#!/bin/sh
# asom-loadgen (UNSIGNED, not for release). Runs on the bundled runtime; no JAVA_OPTS or CLASSPATH hook is read.
SELF=$(readlink -f -- "$0" 2>/dev/null || echo "$0")
HERE=$(CDPATH= cd -- "$(dirname -- "$SELF")/.." && pwd)
exec "$HERE/runtime/bin/java" -Dfile.encoding=UTF-8 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -cp "$HERE/lib/*" xyz.mdhv.asom.loadgen.MainKt "$@"
EOF
chmod 755 "$pkg/bin/asom-loadgen"
cat > "$pkg/bin/asom-loadgen.bat" <<'EOF'
@echo off
rem asom-loadgen (UNSIGNED, not for release). Runs on the bundled runtime.
set HERE=%~dp0..
"%HERE%\runtime\bin\java.exe" -Dfile.encoding=UTF-8 --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -cp "%HERE%\lib\*" xyz.mdhv.asom.loadgen.MainKt %*
EOF
printf 'asom-loadgen for %s %s. UNSIGNED, not for release. Built by tools/mesh/package_loadgen.sh. See docs/s3/FLEET.md and docs/s3/INSTALL.md.\n' "$os" "$arch" > "$pkg/README.txt"

name="asom-loadgen-$os-$arch-UNSIGNED-not-for-release"
rm -f "$out/$name.zip"
( cd "$stage" && if command -v zip >/dev/null 2>&1; then zip -qr "$out/$name.zip" asom-loadgen; else python3 -I -c "
import shutil,sys
shutil.make_archive(sys.argv[1], 'zip', sys.argv[2], 'asom-loadgen')" "$out/$name" "$stage"; fi )
( cd "$out" && if command -v sha256sum >/dev/null 2>&1; then sha256sum "$name.zip" > "$name.zip.sha256"; else shasum -a 256 "$name.zip" > "$name.zip.sha256"; fi )
echo "package_loadgen: $out/$name.zip ($(du -h "$out/$name.zip" | cut -f1)) UNSIGNED, not for release"
