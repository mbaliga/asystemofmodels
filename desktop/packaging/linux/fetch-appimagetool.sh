#!/usr/bin/env bash
# fetch-appimagetool.sh: download the pinned appimagetool and the pinned type2 runtime and verify both SHA-256 before either is run or embedded.
#
#   fetch-appimagetool.sh [--dest <dir>]      prints, on the last two lines, the verified appimagetool path and the verified runtime path
#   APPIMAGETOOL_BASE_URL / APPIMAGE_RUNTIME_BASE_URL and APPIMAGETOOL_DEST override the download locations (tests use file://); the pinned sums still decide.
#
# The sums were computed from the downloads of 2026-12-10 (appimagetool 1.9.0, type2-runtime "continuous" build of that day). They detect a changed or corrupted
# download from then on; they do not prove the release itself is honest (a same-origin check). The runtime is a rolling "continuous" asset upstream: if it is rebuilt, this
# script FAILS, and a human re-reads the new sum on purpose. Bump the versions and the sums together.
set -euo pipefail

TOOL_VERSION="1.9.0"
TOOL_SUM_X86_64="46fdd785094c7f6e545b61afcfb0f3d98d8eab243f644b4b17698c01d06083d1"
TOOL_SUM_AARCH64="04f45ea45b5aa07bb2b071aed9dbf7a5185d3953b11b47358c1311f11ea94a96"
RT_SUM_X86_64="617aa77314d57c8b8e4fae9c3f0b35af7b30d5529cb69e98f64f92510ed98a46"
RT_SUM_AARCH64="9a72a744d221576c9347ec074243acc5c3c7568896b12714e0e82e9f0bf47900"

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
dest="${APPIMAGETOOL_DEST:-$here/build/tools}"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dest) dest="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "fetch-appimagetool: unknown argument: $1" >&2; exit 2 ;;
  esac
done
case "$(uname -m)" in
  x86_64) arch=x86_64; want_tool="$TOOL_SUM_X86_64"; want_rt="$RT_SUM_X86_64" ;;
  aarch64) arch=aarch64; want_tool="$TOOL_SUM_AARCH64"; want_rt="$RT_SUM_AARCH64" ;;
  *) echo "fetch-appimagetool: no pinned appimagetool for $(uname -m)" >&2; exit 2 ;;
esac
mkdir -p "$dest"; dest="$(cd "$dest" && pwd)"
sum_of() { sha256sum "$1" | awk '{print $1}'; }
get() { # url file sum
  if [ -f "$2" ] && [ "$(sum_of "$2")" = "$3" ]; then echo "fetch-appimagetool: cached $(basename "$2") matches the pinned sha256" >&2; return 0; fi
  rm -f "$2"; echo "fetch-appimagetool: downloading $1" >&2
  curl -fsSL --retry 3 --max-time 300 -o "$2.part" "$1"
  got="$(sum_of "$2.part")"
  if [ "$got" != "$3" ]; then rm -f "$2.part"; echo "fetch-appimagetool: sha256 of $(basename "$2") is $got, pinned $3: REFUSING to use it" >&2; exit 1; fi
  mv "$2.part" "$2"
}
tool="$dest/appimagetool-$TOOL_VERSION-$arch.AppImage"
rt="$dest/type2-runtime-$arch"
get "${APPIMAGETOOL_BASE_URL:-https://github.com/AppImage/appimagetool/releases/download/$TOOL_VERSION}/appimagetool-$arch.AppImage" "$tool" "$want_tool"
get "${APPIMAGE_RUNTIME_BASE_URL:-https://github.com/AppImage/type2-runtime/releases/download/continuous}/runtime-$arch" "$rt" "$want_rt"
chmod 0755 "$tool"
echo "$tool"
echo "$rt"
