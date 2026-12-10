#!/usr/bin/env bash
# S3 (s3-ubuntu-touch): tests/qml/tst_Devices.qml (DevicesPage, the Try page's "Use my devices", the ledger's peer words) against the REAL
# Lomiri.Components and the plugin that `clickable build --arch amd64` just built, with the scripted fake node (tests/fake_node.py, python3).
# Same way as run_qml_ci.sh: xvfb + Mesa software GL and the default scene graph (the software scene graph crashes the real Lomiri widgets,
# ERR-UT-QML-1). Writes ut-page-Devices-<step>.png (one grab per page) into the directory given as $1 and fails when one is missing or empty.
# LAB / CI: a hosted VM, not Lomiri on a phone; layout on a phone stays NEEDS-DEVICE-VALIDATION.
#   usage: run_devices_ci.sh <screenshot-dir>
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="${1:?usage: run_devices_ci.sh <screenshot-dir>}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
qmldir="$(find "$root/build" -path '*/qmlmodules/Asom/Bridge/qmldir' 2>/dev/null | head -1)"
[ -n "$qmldir" ] || { echo "run_devices_ci: no built Asom.Bridge plugin under build/ (run: clickable build --arch amd64)" >&2; exit 1; }
modules="$(dirname "$(dirname "$(dirname "$qmldir")")")"
command -v python3 >/dev/null || { echo "run_devices_ci: python3 is needed for the fake node" >&2; exit 1; }
command -v qmltestrunner >/dev/null || { echo "run_devices_ci: qmltestrunner not found (this runs in the Clickable ci image)" >&2; exit 1; }
command -v xvfb-run >/dev/null || { echo "run_devices_ci: xvfb-run not found; the real Lomiri widgets need a virtual X display" >&2; exit 1; }
export QML_DISABLE_DISK_CACHE=1
export LC_ALL=C.UTF-8
export LIBGL_ALWAYS_SOFTWARE=1
cd "$out"
run() { xvfb-run -a qmltestrunner -platform xcb -import "$modules" -input "$root/tests/qml/tst_Devices.qml"; }
if command -v dbus-run-session >/dev/null; then
  inner="$(declare -f run); root='$root'; modules='$modules'; run"
  dbus-run-session -- bash -c "$inner"
else
  run
fi
for n in 1-networks 2-window 3-paired 4-try; do
  f="$out/ut-page-Devices-$n.png"
  [ -s "$f" ] || { echo "run_devices_ci: $f is missing or empty" >&2; exit 1; }
  echo "run_devices_ci: $(basename "$f") $(stat -c %s "$f") bytes"
done
echo "run_devices_ci: tst_Devices.qml passed, 4 screenshots in $out"
