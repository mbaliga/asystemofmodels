#!/usr/bin/env bash
# check-package.sh: the package check (S3 acceptance 8) on a BUILT artifact: it is unpacked and check-no-testkit.py scans the result (no test kit or FrameTap class,
# no classpath or option hook in a launcher). An artifact that unpacks to nothing fails.
#
#   check-package.sh <artifact>...    .tar.gz .tgz .deb .rpm .AppImage .pkg.tar.zst .pkg.tar.xz .zip .msi (msiexec administrative image, Windows) .dmg (hdiutil, macOS) .pkg (pkgutil, macOS)
#                                    or a directory (an app image, an installed prefix)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
[ "$#" -gt 0 ] || { sed -n '2,7p' "$0"; exit 2; }
py="python3"; command -v python3 >/dev/null 2>&1 || py="python"
rc=0
for a in "$@"; do
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  case "$a" in
    *.tar.gz|*.tgz) tar -xzf "$a" -C "$tmp" ;;
    *.deb) dpkg-deb -x "$a" "$tmp" ;;
    *.rpm) (cd "$tmp" && rpm2cpio "$a" 2>/dev/null | cpio -idm --quiet --no-absolute-filenames || true) ;;
    *.AppImage) (cd "$tmp" && "$(cd "$(dirname "$a")" && pwd)/$(basename "$a")" --appimage-extract >/dev/null 2>&1) ;;
    *.pkg.tar.zst|*.pkg.tar.xz) bsdtar -xf "$a" -C "$tmp" ;;
    *.zip) "$py" -c "import sys,zipfile; zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])" "$a" "$tmp" ;;
    *.msi) msiexec //a "$(cygpath -w "$a")" //qn "TARGETDIR=$(cygpath -w "$tmp")" ;;
    *.dmg) mnt="$(mktemp -d)"; hdiutil attach -nobrowse -readonly -mountpoint "$mnt" "$a" >/dev/null; cp -R "$mnt"/. "$tmp"/ ; hdiutil detach "$mnt" >/dev/null ;;
    *.pkg) pkgutil --expand-full "$a" "$tmp/x" ;;
    *) if [ -d "$a" ]; then cp -R "$a"/. "$tmp"/; else echo "check-package: unknown artifact type: $a" >&2; exit 2; fi ;;
  esac
  echo "check-package: $(basename "$a")"
  "$py" "$here/check-no-testkit.py" "$tmp" || rc=1
  rm -rf "$tmp"
done
exit $rc
