#!/usr/bin/env bash
# smoke-two-node.sh: two real node processes on this Mac, on the PACKAGED runtime (S3 stage C). VIRTUALIZED when run on a hosted runner, NOT DEVICE EVIDENCE.
#   smoke-two-node.sh <asom-node.app> <asom-mac-helper> [<evidence.jsonl>]
# Needs `./gradlew -p desktop :packaging:macos:macplatform:testkitInstall` first (the test-only node: MacTestLauncher, the file key tier injected; never a package).
set -euo pipefail
app="${1:?usage: smoke-two-node.sh <asom-node.app> <asom-mac-helper> [evidence.jsonl]}"; helper="${2:?need the helper binary}"; ev="${3:-}"
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
lib="$repo/desktop/packaging/macos/macplatform/build/testkit/lib"
[ -d "$lib" ] || { echo "smoke-two-node: $lib is missing: run :packaging:macos:macplatform:testkitInstall" >&2; exit 2; }
args=(--lib "$lib" --main xyz.mdhv.asom.desktop.testkit.MacTestLauncher --java "$app/Contents/runtime/Contents/Home/bin/java" --jvm-opt="-Dasom.mac.helper=$helper")
[ -z "$ev" ] || args+=(--evidence "$ev")
exec python3 "$repo/desktop/packaging/ci/mesh_two_process.py" "${args[@]}"
