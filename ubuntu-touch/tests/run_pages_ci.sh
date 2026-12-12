#!/usr/bin/env bash
# The S1 page tests (tests/qml/tst_HylePages.qml) against the REAL Lomiri.Components, in the same image and the same way as
# run_qml_ci.sh (xvfb + Mesa software GL, default scene graph; the software scene graph crashes the real Lomiri widgets, ERR-UT-QML-1).
# Needs no built plugin: these pages use no node. Writes ut-page-<Name>.png (one grab per page) into the directory given as $1 and
# fails when one is missing or empty.
#   usage: run_pages_ci.sh <screenshot-dir>
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="${1:?usage: run_pages_ci.sh <screenshot-dir>}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
command -v qmltestrunner >/dev/null || { echo "run_pages_ci: qmltestrunner not found (this runs in the Clickable ci image)" >&2; exit 1; }
command -v xvfb-run >/dev/null || { echo "run_pages_ci: xvfb-run not found; the real Lomiri widgets need a virtual X display" >&2; exit 1; }
export QML_DISABLE_DISK_CACHE=1
export LC_ALL=C.UTF-8
export LIBGL_ALWAYS_SOFTWARE=1
cd "$out"
run() { xvfb-run -a qmltestrunner -platform xcb -input "$root/tests/qml/tst_HylePages.qml"; }
if command -v dbus-run-session >/dev/null; then
  inner="$(declare -f run); root='$root'; run"
  dbus-run-session -- bash -c "$inner"
else
  run
fi
for n in Models Bench About; do
  f="$out/ut-page-$n.png"
  [ -s "$f" ] || { echo "run_pages_ci: $f is missing or empty" >&2; exit 1; }
  echo "run_pages_ci: $(basename "$f") $(stat -c %s "$f") bytes"
done
echo "run_pages_ci: page tests passed, 3 screenshots in $out"
