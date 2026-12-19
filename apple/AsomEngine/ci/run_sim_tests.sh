#!/bin/bash
# Run the conformance suite on one iOS-family simulator. Usage (from apple/AsomEngine): ci/run_sim_tests.sh iphone|ipad
#
# Why this is one script: the 2026-12-18 hosted run resolved the iPad UDID in an earlier step, booted it in a later one
# (bootstatus took 8m35s: data migration, then "Waiting on System App", while the iPhone simulator was still booted),
# and xcodebuild then reported "Unable to find a device matching { id:... }" for a device that simctl had listed.
# Whether the device was reaped or xcodebuild's destination scan missed it cannot be established from that log, so this
# script (1) resolves, creates, boots and checks the device in ONE step, (2) shuts every other simulator down first,
# (3) uses the name+OS destination form, (4) retries once, only on the destination error (no test has run then), and
# (5) writes simctl/CoreSimulator diagnostics to out/<kind>-sim-diag.log so a repeat is decisive.
# No iOS runtime is an infrastructure fact: it writes a BLOCKED evidence row and fails the job. It is never green.
set -euo pipefail
kind="${1:?usage: run_sim_tests.sh iphone|ipad}"
case "$kind" in
  iphone) plat=ios ;;
  ipad) plat=ipados ;;
  *) echo "unknown kind: $kind" >&2; exit 2 ;;
esac
here="$(cd "$(dirname "$0")" && pwd)"
mkdir -p out
diag="out/$kind-sim-diag.log"

snapshot() {
  {
    echo "=== $1 $(date -u +%FT%TZ) ==="
    xcrun simctl list devices | grep -E 'Booted|Booting|Shutting' || echo "(no booted devices)"
    xcrun simctl list runtimes
    pgrep -fl 'CoreSimulator|launchd_sim' | head -20 || true
    vm_stat | head -8 || true
  } >> "$diag" 2>&1 || true
}

resolve() {
  local rc=0
  python3 -I "$here/sim_resolve.py" "$kind" > "$RUNNER_TEMP/sim-$kind.env" || rc=$?
  if [ "$rc" -eq 3 ]; then
    python3 -I scripts/evidence.py --out evidence.jsonl --platform "$plat" --level BLOCKED --job ios-sim \
      --artifact evidence-apple-engine-ios-sim --runner "${RUNNER_LABEL:-macos-26}" \
      --reason "BLOCKED(infrastructure): no usable iOS simulator runtime or device type for $kind on this runner"
    echo "::error::BLOCKED(infrastructure): the runner has no usable iOS simulator runtime for $kind; this is not a test result"
    xcrun simctl list runtimes || true
    exit 1
  fi
  [ "$rc" -eq 0 ] || exit "$rc"
  while IFS='=' read -r k v; do
    case "$k" in SIM_UDID) UDID="$v" ;; SIM_NAME) NAME="$v" ;; SIM_OS) OS="$v" ;; esac
  done < "$RUNNER_TEMP/sim-$kind.env"
  echo "simulator: $NAME ($UDID) iOS $OS"
}

boot() {
  xcrun simctl shutdown all || true   # one simulator at a time on a 3-core runner
  xcrun simctl boot "$UDID" || true
  xcrun simctl bootstatus "$UDID" -b
  if ! xcrun simctl list -j devices | python3 -I -c 'import json,sys;u=sys.argv[1];d=json.load(sys.stdin)["devices"];sys.exit(0 if any(x["udid"]==u and x["state"]=="Booted" for v in d.values() for x in v) else 1)' "$UDID"; then
    snapshot "not Booted after bootstatus"
    return 1
  fi
}

run_tests() {
  TEST_RUNNER_ASOM_MODEL_STORIES260K="$ASOM_MODEL_STORIES260K" \
  TEST_RUNNER_ASOM_MODEL_STORIES15M="$ASOM_MODEL_STORIES15M" \
  TEST_RUNNER_ASOM_CONFORMANCE_PROFILE=mobile \
  xcodebuild test -scheme "$SCHEME" -destination "platform=iOS Simulator,name=$NAME,OS=$OS" \
    -derivedDataPath "build/dd-$kind" \
    -only-testing:AsomEngineTests -only-testing:LogicTests \
    -test-timeouts-enabled YES -maximum-test-execution-time-allowance 900 \
    -resultBundlePath "out/$kind.xcresult" CODE_SIGNING_ALLOWED=NO 2>&1 | tee "out/$kind.log" || true
}

SCHEME=$(xcodebuild -list -json | python3 -I -c 'import json,sys;d=json.load(sys.stdin);s=(d.get("workspace") or d.get("project") or {}).get("schemes",[]);print("AsomEngine-Package" if "AsomEngine-Package" in s else "AsomEngine")')
echo "using scheme: $SCHEME"
UDID="" NAME="" OS=""
resolve
snapshot "before boot"
boot || { resolve; boot; }
snapshot "after boot"
run_tests
if grep -q 'Unable to find a device matching' "out/$kind.log"; then
  echo "::warning::xcodebuild could not see the booted simulator; collecting diagnostics and retrying once"
  snapshot "destination not found"
  xcrun simctl list devices >> "$diag" 2>&1 || true
  mv "out/$kind.log" "out/$kind.attempt1.log"
  rm -rf "out/$kind.xcresult"
  resolve
  boot
  snapshot "after reboot"
  run_tests
fi
grep -F '** TEST SUCCEEDED **' "out/$kind.log"
grep -E "Executed [1-9][0-9]* tests" "out/$kind.log"
grep -E "CONFORMANCE " "out/$kind.log" || true
