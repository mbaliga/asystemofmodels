#!/usr/bin/env bash
# build-arch-pkg.sh: the Arch package (pkg.tar.zst) from the tarball that build-packages.sh made. UNSIGNED, not for release.
#
#   build-arch-pkg.sh --tarball <asom-desktop-<ver>-linux-<arch>.tar.gz> [--out <dir>] [--render-only]
#
# Fills arch/PKGBUILD.in (version, architecture, the tarball's sha256, the unit rewriter's sha256) and runs `makepkg` in a scratch directory. makepkg refuses root, so run
# this as a normal user (the CI container leg creates one). --render-only writes the PKGBUILD next to the out directory and stops (no Arch tools needed: the tests use it).
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tarball=""; out=""; render_only=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --tarball) tarball="${2:-}"; shift 2 ;;
    --out) out="${2:-}"; shift 2 ;;
    --render-only) render_only=1; shift ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) echo "build-arch-pkg: unknown argument: $1" >&2; exit 2 ;;
  esac
done
die() { echo "build-arch-pkg: $1" >&2; exit "${2:-1}"; }
[ -f "$tarball" ] || die "--tarball must be the .tar.gz of build-packages.sh" 2
tarball="$(cd "$(dirname "$tarball")" && pwd)/$(basename "$tarball")"
base="$(basename "$tarball" .tar.gz)"
case "$base" in asom-desktop-*-linux-x86_64|asom-desktop-*-linux-aarch64) ;; *) die "unexpected tarball name '$base'" 2 ;; esac
arch="${base##*-linux-}"; ver="${base#asom-desktop-}"; ver="${ver%-linux-*}"
pkgver="${ver//-/_}"          # pacman forbids a hyphen in pkgver
[ -n "$out" ] || out="$(dirname "$tarball")"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
sum="$(sha256sum "$tarball" | awk '{print $1}')"
usum="$(sha256sum "$here/package-user-unit.sh" | awk '{print $1}')"
sed -e "s|@PKGVER@|$pkgver|g" -e "s|@CARCH@|$arch|g" -e "s|@TARBALL@|$(basename "$tarball")|g" -e "s|@SHA256@|$sum|g" -e "s|@UNITSUM@|$usum|g" \
    -e "s|@IMGDIR@|$base|g" -e "s|@IMGVER@|$ver|g" "$here/arch/PKGBUILD.in" > "$work/PKGBUILD"
grep -q '@[A-Z]*@' "$work/PKGBUILD" && die "PKGBUILD still holds an unfilled @...@ value" 1
cp "$tarball" "$here/package-user-unit.sh" "$work/"
if [ "$render_only" = 1 ]; then cp "$work/PKGBUILD" "$out/PKGBUILD.rendered"; echo "build-arch-pkg: rendered $out/PKGBUILD.rendered"; exit 0; fi
command -v makepkg >/dev/null || die "makepkg not found: this step runs on Arch Linux (CI: the archlinux container leg)" 2
[ "$(id -u)" != 0 ] || die "makepkg refuses root: run as a normal user" 2
( cd "$work" && PKGDEST="$out" BUILDDIR="$work/build" makepkg --force --nodeps --noconfirm --skippgpcheck )
ls "$out"/asom-desktop-*.pkg.tar.* | tail -1
