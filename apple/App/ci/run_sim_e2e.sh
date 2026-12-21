#!/bin/bash
# One simulator scenario of apple-mesh-app.yml (macOS runner only): fresh simulator, two real desktop nodes on the runner's en0 address (mesh_bridge.py), the XCUITest
# MeshE2EUITests as a separate process, and the join of the app's ledger against the lenders' ledgers.
#   run_sim_e2e.sh iphone|ipad <simulator udid> <en0 ipv4>
# Writes out/<kind>.PASS only when xcodebuild printed TEST SUCCEEDED, the test case is reported passed (not skipped) and the bridge exited 0 with every attempt joined.
set -uo pipefail
kind="$1"; udid="$2"; ip="$3"
cd "$(dirname "${BASH_SOURCE[0]}")/../../.." || exit 2
mkdir -p out
rm -f "out/$kind.PASS"
echo "$ip" > "out/$kind.ip"
bridge="/tmp/asom-bridge-$kind"
work="${RUNNER_TEMP:-/tmp}/bridge-$kind"
rm -rf "$bridge" "$work"
mkdir -p "$bridge" "$work"

# a fresh simulator: no earlier install, no keychain, no defaults
xcrun simctl shutdown "$udid" 2>/dev/null || true
xcrun simctl erase "$udid"
xcrun simctl boot "$udid" || true
xcrun simctl bootstatus "$udid" -b

python3 -u apple/App/ci/mesh_bridge.py --lib "${RUNNER_TEMP:-/tmp}/lib" --bridge "$bridge" --work "$work" --bind-ip "$ip" --host mac --java "$(command -v java)" \
  --jvm-opt="-Dasom.mac.helper=$PWD/desktop/packaging/macos/helper/.build/release/asom-mac-helper" \
  --native-lib-dir "$PWD/engine/build/native/macos-aarch64" --native-models "${RUNNER_TEMP:-/tmp}/models" --timeout 3000 > "out/bridge-$kind.log" 2>&1 &
bp=$!
# Fail fast and legibly if the bridge died at startup (bad arguments, no java) instead of letting the test wait for ready.json for ten minutes.
sleep 3
if ! kill -0 "$bp" 2>/dev/null; then
  wait "$bp"; bc=$?
  echo "bridge exited $bc before the test started; its output:"; cat "out/bridge-$kind.log"
  echo "$kind: FAILED"; exit 1
fi

set +e
# Simulator app is AD-HOC signed (identity "-", no profile, not a release signature) so the keychain entitlement is embedded; an unsigned one fails SecItemAdd with -34018.
run_xcodebuild() {
  rm -rf "out/$kind.xcresult"
  TEST_RUNNER_ASOM_MESH_BRIDGE="$bridge" xcodebuild test -project apple/App/AsomApp.xcodeproj -scheme AsomMobile -destination "id=$udid" -derivedDataPath build/dd \
    -only-testing:AsomMobileUITests/MeshE2EUITests -test-timeouts-enabled YES -maximum-test-execution-time-allowance 2700 \
    -resultBundlePath "out/$kind.xcresult" CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES CODE_SIGNING_REQUIRED=NO 2>&1 | tee "out/$kind.log"
  return "${PIPESTATUS[0]}"
}
run_xcodebuild
xc=$?
# ONE bounded retry, and only for the known simulator infrastructure error on the very first launch of the app ("Failed to get background assertion ... Timed out while
# acquiring background assertion": the freshly erased simulator was still starting system apps, hosted run 156261590467 showed 'Waiting on System App' for minutes) while
# the scenario had not yet taken a single step (the bridge saw no pairing request). Any assertion failure, and any failure after the scenario began, is never retried.
if [ "$xc" -ne 0 ] && grep -q 'Timed out while acquiring background assertion' "out/$kind.log" && ! ls "$bridge"/*.want-uri.* >/dev/null 2>&1; then
  echo "WARNING: simulator infrastructure error on the first app launch before any scenario step; retrying the test run once (first log kept as out/$kind.attempt1.log)"
  cp "out/$kind.log" "out/$kind.attempt1.log"
  run_xcodebuild
  xc=$?
fi
if [ "$xc" -ne 0 ]; then kill "$bp" 2>/dev/null; fi
wait "$bp"
bc=$?

# keep what a person needs to read after a failure: the lenders' own stderr and the bridge directory
mkdir -p "out/$kind-lenders"
for l in a b; do cp "$work/lender-$l/node.err" "out/$kind-lenders/lender-$l.err" 2>/dev/null || true; done
cp "$bridge"/* "out/$kind-lenders/" 2>/dev/null || true
cp "$work"/ledger-*.jsonl "out/$kind-lenders/" 2>/dev/null || true

echo "xcodebuild exit $xc, bridge exit $bc"
cat "$bridge/join.json" 2>/dev/null || echo "no join.json"
fail=0
grep -F '** TEST SUCCEEDED **' "out/$kind.log" || fail=1
# the test must have RUN: a skipped test (no bridge directory) would also print TEST SUCCEEDED
grep -E "Test Case '.*MeshE2EUITests testPairBorrowFailoverRevokeAndJoin\]' passed" "out/$kind.log" || fail=1
if grep -E "Test Case '.*MeshE2EUITests.*' skipped" "out/$kind.log"; then fail=1; fi
[ "$bc" -eq 0 ] || fail=1
if [ "$fail" -eq 0 ]; then touch "out/$kind.PASS"; echo "$kind: PASS (E3 SIMULATOR)"; else echo "$kind: FAILED"; exit 1; fi
