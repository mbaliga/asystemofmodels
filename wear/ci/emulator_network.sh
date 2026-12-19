#!/usr/bin/env bash
# Make the Wear OS emulator network usable for the model DOWNLOAD worker (it needs a validated default network) and record evidence.
# The mesh never uses cellular; only the download worker is affected. The last failing run reported
# "activeNetwork=null activeMetered=true restrictBackground=1": Data Saver was on and no default network existed for the app.
# Exit 0 always (the emulator-runner script must reach its next line). On failure it writes $OUT/BLOCKED with the reason, and the workflow turns
# that into BLOCKED(wear emulator network: ...) with the captured dumpsys instead of a red test failure or a fake pass.
set -u
OUT="${WEAR_NET_OUT:-wear-net-out}"
TIMEOUT="${WEAR_NET_TIMEOUT:-120}"
mkdir -p "$OUT"
rm -f "$OUT/BLOCKED"
sh_() { adb shell "$@" 2>&1 | tr -d '\r'; }

snapshot() { # $1 = label
  { echo "=== $1 $(date -u +%FT%TZ)"
    echo "--- dumpsys connectivity (default network and agents)"
    sh_ dumpsys connectivity | grep -E -i 'Active default network|NetworkAgentInfo|VALIDATED|restrict|Data saver|metered' | head -60
    echo "--- cmd netpolicy get restrict-background"; sh_ cmd netpolicy get restrict-background
    echo "--- dumpsys netpolicy (head)"; sh_ dumpsys netpolicy | grep -E -i 'restrict|saver|metered' | head -20
    echo "--- wifi / data state"; sh_ dumpsys wifi | grep -E -i 'Wi-Fi is|mNetworkInfo' | head -5
    sh_ settings get global mobile_data
    echo "--- ip addr (non-loopback)"; sh_ ip -o addr | grep -v ' lo ' | head
    echo "--- ping 8.8.8.8 (informational; ICMP may be filtered)"; sh_ ping -c 1 -W 3 8.8.8.8 | tail -3
  } >> "$OUT/network-evidence.txt" 2>&1
}

adb wait-for-device
for _ in $(seq 1 60); do [ "$(sh_ getprop sys.boot_completed)" = 1 ] && break; sleep 2; done
: > "$OUT/network-evidence.txt"
snapshot "before"

sh_ cmd netpolicy set restrict-background false >> "$OUT/network-evidence.txt" 2>&1 || true
sh_ svc wifi enable >> "$OUT/network-evidence.txt" 2>&1 || true
sh_ svc data enable >> "$OUT/network-evidence.txt" 2>&1 || true

validated() {
  local d; d="$(sh_ dumpsys connectivity)"
  echo "$d" | grep -Eq 'Active default network: [0-9]+' && echo "$d" | grep 'NetworkAgentInfo' | grep -q 'VALIDATED'
}

ok=0
start=$(date +%s)
while :; do
  if validated; then ok=1; break; fi
  [ $(( $(date +%s) - start )) -ge "$TIMEOUT" ] && break
  sleep 3
done
snapshot "after (validated=$ok, waited $(( $(date +%s) - start ))s)"
cat "$OUT/network-evidence.txt"

if [ "$ok" = 1 ]; then
  echo "wear emulator network: validated default network after $(( $(date +%s) - start ))s" | tee "$OUT/network-ok.txt"
else
  echo "no validated default network within ${TIMEOUT}s" > "$OUT/BLOCKED"
  echo "BLOCKED(wear emulator network: no validated default network within ${TIMEOUT}s); captured dumpsys is above and in $OUT/network-evidence.txt"
fi
exit 0
