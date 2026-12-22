#!/usr/bin/env bash
# E3 EMULATOR EVIDENCE driver for the S3 phone mesh (docs/s3/ANDROID.md, "The emulator networking method"). CI only; never device evidence.
#
# The host runs the core TEST KIT (host JVM only; loopback is allowed there, labelled). The emulator runs the NORMAL debug app plus its androidTest APK: nothing test-only
# is in the delivered app. The two never meet through `adb forward`:
#   host -> emulator : `adb emu redir add tcp:<hostPort>:11436` (the emulator console). The host client dials 127.0.0.1:<hostPort>, which is HOST-side loopback.
#   emulator -> host : the host lender advertises 10.0.2.2:<port>; the emulator dials 10.0.2.2 through the emulator NAT. 10.0.2.2 is RFC 1918, so it is an eligible
#                      destination with no test mode.
# If the redirect cannot reach the confirmed interface (the virtual Wi-Fi namespace), the item is BLOCKED(emulator networking) with the evidence below and the case is
# NOT worked around with a loopback path in the app.
#
# Needs: adb on PATH with one booted emulator, the apps installed (installDebug installDebugAndroidTest), KIT=<unzipped mesh-testkit-UNSIGNED-not-for-release>,
# python3, java 17. Writes $OUT/summary.txt (one line per case: PASS | FAIL | BLOCKED(reason)) and exits 1 on any FAIL (BLOCKED never fails the job; it is reported).
set -u
# E3 classification: the Wear emulator image's only network is reported by ConnectivityManager as CELLULAR (eth0, wifi=false ethernet=false). The mesh never uses
# cellular (AndroidInterfaces classification is not negotiable), so the product is right and the emulator offers no eligible transport. This is BLOCKED only when
# the app's own fail.txt (WearMeshE3Test.networkDump) proves it: the failure is "no WIFI or ETHERNET interface offered", at least one network was seen, and EVERY seen
# network line has wifi=false AND ethernet=false. Anything else (no fail.txt, no network line, a wifi or ethernet network that was not offered, another error) is a FAIL.
only_ineligible_networks() { # <fail.txt>
  awk '
    /no WIFI or ETHERNET interface offered/ { want = 1 }
    /^[[:space:]]+[^[:space:]]+ wifi=(true|false) ethernet=(true|false)/ {
      n++
      if ($0 !~ / wifi=false ethernet=false /) bad = 1
    }
    END { exit !(want && n > 0 && !bad) }
  ' "$1" 2>/dev/null
}

if [ "${1:-}" = "--selftest" ]; then
  T="$(mktemp -d)"; rc=0
  expect() { # <0|1> <name>
    only_ineligible_networks "$T/f"; got=$?; [ "$got" = 0 ] || got=1
    if [ "$got" = "$1" ]; then echo "ok   $2"; else echo "FAIL $2 (got $got want $1)"; rc=1; fi
  }
  printf 'AssertionError: no WIFI or ETHERNET interface offered: [] networks seen by ConnectivityManager (1):\n  eth0 wifi=false ethernet=false cellular=true vpn=false bluetooth=false addrs=[10.0.2.15] gw=10.0.2.2 -> offered=null\n' > "$T/f"
  expect 0 "cellular-only network is ineligible (BLOCKED)"
  printf 'AssertionError: no WIFI or ETHERNET interface offered: [] networks seen by ConnectivityManager (2):\n  eth0 wifi=false ethernet=false cellular=true vpn=false addrs=[10.0.2.15] gw=10.0.2.2 -> offered=null\n  tun0 wifi=false ethernet=false cellular=false vpn=true addrs=[10.8.0.2] -> offered=null\n' > "$T/f"
  expect 0 "two networks, none wifi or ethernet (BLOCKED)"
  printf 'AssertionError: no WIFI or ETHERNET interface offered: [] networks seen by ConnectivityManager (2):\n  eth0 wifi=false ethernet=false cellular=true addrs=[10.0.2.15] -> offered=null\n  wlan0 wifi=true ethernet=false cellular=false addrs=[10.0.2.16] -> offered=null\n' > "$T/f"
  expect 1 "a wifi network was seen but not offered stays FAIL"
  printf 'AssertionError: no WIFI or ETHERNET interface offered: [] networks seen by ConnectivityManager (1):\n  eth1 wifi=false ethernet=true cellular=false addrs=[10.0.2.15] -> offered=null\n' > "$T/f"
  expect 1 "an ethernet network seen but not offered stays FAIL"
  printf 'AssertionError: no WIFI or ETHERNET interface offered: [] networks seen by ConnectivityManager (0):\n' > "$T/f"
  expect 1 "no network line at all stays FAIL"
  printf 'AssertionError: enable: null\n  eth0 wifi=false ethernet=false cellular=true addrs=[] -> offered=null\n' > "$T/f"
  expect 1 "a different failure stays FAIL"
  : > "$T/f"; expect 1 "an empty fail.txt stays FAIL"
  rm -f "$T/f"; expect 1 "a missing fail.txt stays FAIL"
  rm -rf "$T"; exit $rc
fi

OUT="${OUT:-e3-out}"; mkdir -p "$OUT"
KIT="${KIT:?KIT must point at the unzipped test kit}"
PKG=xyz.mdhv.asom
TESTPKG="$PKG.test"
RUNNER=androidx.test.runner.AndroidJUnitRunner
CLS=xyz.mdhv.asom.mesh.MeshE3Test
EXT="/sdcard/Android/data/$PKG/files/e3"
MESHPORT=11436
HOSTPORT="${HOSTPORT:-21436}"     # the host listens here (the emulator reaches it at 10.0.2.2:$HOSTPORT)
REDIRPORT="${REDIRPORT:-21437}"   # the host reaches the emulator here through the console redirect
SELF="${E3_SELF:-0}"              # 1: the native build with stories15m installed (OneClickE2ETest ran first)
FAILS=0
HOSTPID=""

say() { echo "[e3] $*" | tee -a "$OUT/driver.log"; }
result() { echo "$1 $2" >> "$OUT/summary.txt"; say "RESULT $1 $2"; case "$2" in FAIL*) FAILS=$((FAILS + 1));; esac; }

adbsh() { adb shell "$@"; }
push_text() { printf '%s' "$2" > "$OUT/.push"; adbsh "mkdir -p $EXT" >/dev/null; adb push "$OUT/.push" "$EXT/$1" >/dev/null; }
pull_file() { adb pull "$EXT/$1" "$2" >/dev/null 2>&1; }
clear_ext() { adbsh "rm -rf $EXT; mkdir -p $EXT" >/dev/null 2>&1; }
logcat_wait() { # <regex> <seconds>: prints the first matching value
  local end=$((SECONDS + $2)) v
  while [ $SECONDS -lt $end ]; do
    v="$(adb logcat -d -s ASOM_E3:I 2>/dev/null | grep -oE "$1" | tail -1)"
    [ -n "$v" ] && { echo "$v"; return 0; }
    sleep 1
  done
  return 1
}
guest_addr() { adbsh "ip -o -4 addr show" 2>/dev/null | awk '$2=="wlan0"||$2=="eth0"{split($4,a,"/"); print $2" "a[1]}' | head -1; }
stop_host() { [ -n "$HOSTPID" ] && kill "$HOSTPID" 2>/dev/null; HOSTPID=""; }
redir_add() { adb emu redir add "tcp:$REDIRPORT:$MESHPORT" >> "$OUT/redir.log" 2>&1; }
redir_del() { adb emu redir del "tcp:$REDIRPORT" >> "$OUT/redir.log" 2>&1; }
# Guest-side probe: the host-side connect to the redirect always succeeds (it is the emulator's own socket).
# A live guest listener holds the connection open waiting for a TLS ClientHello; when the redirect cannot reach it
# the emulator closes the connection at once. So: connect, wait 3s for a close; still open (read times out) = reachable.
reaches() {
  timeout 8 bash -c "exec 3<>/dev/tcp/127.0.0.1/$REDIRPORT || exit 2; read -t 3 -u 3 -N 1 _x; rc=\$?; [ \$rc -gt 128 ]" 2>/dev/null
}
# a host lender must bind the host loopback (10.0.2.2 is the emulator's alias for it)
lender_bound() { for _ in $(seq 20); do grep -q "^LISTEN 127.0.0.1:$HOSTPORT" "$1" 2>/dev/null && return 0; sleep 1; done; echo "host lender did not bind 127.0.0.1:$HOSTPORT: $1" >&2; return 1; }
blocked_evidence() {
  { echo "--- guest interfaces"; adbsh "ip addr" 2>&1; echo "--- guest routes"; adbsh "ip route" 2>&1; echo "--- console redirects"; adb emu redir list 2>&1
    echo "--- guest listeners"; adbsh "cat /proc/net/tcp" 2>&1 | head -20; } > "$OUT/blocked-networking.txt"
}
inst() { # <case> <method> [extra instrumentation args...]: runs one test in the background, output in $OUT/inst-<case>.txt
  local c="$1" m="$2"; shift 2
  adb logcat -c
  adb shell am instrument -w -e asom.e3.case "$c" "$@" -e class "$CLS#$m" "$TESTPKG/$RUNNER" > "$OUT/inst-$c.txt" 2>&1 &
  INSTPID=$!
}
inst_wait() { wait "$INSTPID" 2>/dev/null; grep -q '^OK (' "$OUT/inst-$1.txt"; }

# ---------------------------------------------------------------------------------------------------------------------------------- (2)
case2() {
  say "case 2: the emulator (S, pasted pairing text) pairs with the host lender (D, typed SAS); ten borrows; two-sided join"
  clear_ext; rm -f "$OUT/c2-host.txt"; mkfifo "$OUT/c2-in" 2>/dev/null
  sh "$KIT/bin/test-lender.sh" --role lender --loopback --port "$HOSTPORT" --advertise "10.0.2.2:$HOSTPORT" --sas-stdin --dir "$OUT/c2-state" --model stories15m --decode-tps 40 --ttft-ms 50 < <(tail -f "$OUT/c2-in") > "$OUT/c2-host.txt" 2>&1 &
  HOSTPID=$!
  lender_bound "$OUT/c2-host.txt" || { result case2 "FAIL the host lender did not bind 127.0.0.1:$HOSTPORT"; stop_host; return; }
  for _ in $(seq 60); do grep -q '^QR: ' "$OUT/c2-host.txt" 2>/dev/null && break; sleep 1; done
  local qr; qr="$(sed -n 's/^QR: //p' "$OUT/c2-host.txt" | head -1)"
  [ -n "$qr" ] || { result case2 "FAIL host lender printed no QR"; stop_host; return; }
  push_text qr.txt "$qr"
  inst c2 c2_pairAsSWithHostLenderTypedSasThenTenBorrows
  local sas; sas="$(logcat_wait 'SAS=[0-9]{6}' 90 | sed 's/SAS=//')"
  [ -n "$sas" ] && echo "$sas" > "$OUT/c2-in" || { result case2 "FAIL the emulator showed no SAS"; stop_host; return; }
  if inst_wait c2; then
    pull_file ledger.json "$OUT/c2-emulator-ledger.json"
    if python3 "$(dirname "$0")/join_ledgers.py" "$OUT/c2-emulator-ledger.json" "$OUT/c2-state/ledger.jsonl" 10; then result case2 PASS; else result case2 "FAIL two-sided join"; fi
  else result case2 "FAIL instrumentation: $(tail -5 "$OUT/inst-c2.txt" | tr '\n' ' ')"; fi
  stop_host
}

# ---------------------------------------------------------------------------------------------------------------------------------- (3)
case3() {
  say "case 3: the emulator lends from the Lend screen; the host requester borrows through the console redirect"
  [ "$SELF" = 1 ] || { result case3 "BLOCKED(no native engine in this run: the lender needs llama.cpp and stories15m; E3_SELF=0)"; return; }
  clear_ext
  inst c3 c3_lendFromTheLendScreenAndTheHostBorrows -e asom.e3.serveSeconds 120
  for _ in $(seq 60); do adbsh "test -f $EXT/my-qr.txt" 2>/dev/null && break; sleep 1; done
  local qr; qr="$(adbsh "cat $EXT/my-qr.txt" 2>/dev/null | tr -d '\r')"
  [ -n "$qr" ] || { result case3 "FAIL the emulator opened no pairing window"; return; }
  logcat_wait 'LISTEN=[0-9.]+:[0-9]+' 30 >/dev/null
  redir_add
  if ! reaches; then blocked_evidence; result case3 "BLOCKED(emulator networking: 127.0.0.1:$REDIRPORT does not reach the confirmed interface; see blocked-networking.txt)"; redir_del; adb shell am force-stop $PKG; return; fi
  # the QR names the guest address; the host dials the redirect (the secret and the pin bind the pairing, the endpoint list is a hint)
  local qr2; qr2="$(printf '%s' "$qr" | sed -E "s/a=[^&]*/a=127.0.0.1:$REDIRPORT/")"
  mkfifo "$OUT/c3-in" 2>/dev/null
  sh "$KIT/bin/test-lender.sh" --role requester --loopback --join "$qr2" --requests 8 --max-tokens 16 --dir "$OUT/c3-state" --model stories15m < <(tail -f "$OUT/c3-in") > "$OUT/c3-host.txt" 2>&1 &
  HOSTPID=$!
  local sas; for _ in $(seq 60); do sas="$(sed -n 's/^SAS: //p' "$OUT/c3-host.txt" | head -1)"; [ -n "$sas" ] && break; sleep 1; done
  [ -n "$sas" ] || { result case3 "FAIL the host requester showed no SAS"; stop_host; return; }
  push_text sas.txt "$sas"; echo "" > "$OUT/c3-in"
  if inst_wait c3; then
    local done_n; done_n="$(grep -c '^ATTEMPT .* Completed' "$OUT/c3-host.txt")"
    pull_file ledger.json "$OUT/c3-emulator-ledger.json"
    # the first attempts may race the owner's "Let this device use my compute" box; three completed borrows prove the lender serves
    if [ "$done_n" -ge 3 ]; then result case3 "PASS ($done_n of 8 host borrows completed)"; else result case3 "FAIL only $done_n host borrows completed"; fi
  else result case3 "FAIL instrumentation: $(tail -5 "$OUT/inst-c3.txt" | tr '\n' ' ')"; fi
  stop_host; redir_del
}

# ---------------------------------------------------------------------------------------------------------------------------------- (4)
case4() {
  say "case 4: the host lender is killed mid-stream; interruption, then SELF serves (llama.cpp stories15M)"
  clear_ext; mkfifo "$OUT/c4-in" 2>/dev/null
  sh "$KIT/bin/test-lender.sh" --role lender --loopback --port "$HOSTPORT" --advertise "10.0.2.2:$HOSTPORT" --sas-stdin --dir "$OUT/c4-state" --model stories15m --decode-tps 5 --ttft-ms 100 < <(tail -f "$OUT/c4-in") > "$OUT/c4-host.txt" 2>&1 &
  HOSTPID=$!
  lender_bound "$OUT/c4-host.txt" || { result case4 "FAIL the host lender did not bind 127.0.0.1:$HOSTPORT"; stop_host; return; }
  for _ in $(seq 60); do grep -q '^QR: ' "$OUT/c4-host.txt" 2>/dev/null && break; sleep 1; done
  push_text qr.txt "$(sed -n 's/^QR: //p' "$OUT/c4-host.txt" | head -1)"
  inst c4 c4_hostLenderKilledMidStreamIsAnInterruptionThenSelfServes -e asom.e3.self "$([ "$SELF" = 1 ] && echo true || echo false)"
  local sas; sas="$(logcat_wait 'SAS=[0-9]{6}' 90 | sed 's/SAS=//')"
  [ -n "$sas" ] && echo "$sas" > "$OUT/c4-in" || { result case4 "FAIL no SAS"; stop_host; return; }
  logcat_wait 'STREAMING=' 90 >/dev/null; sleep 6
  say "killing the host lender (SIGKILL) mid-stream"; kill -9 "$HOSTPID" 2>/dev/null; HOSTPID=""
  if inst_wait c4; then
    if [ "$SELF" = 1 ]; then result case4 "PASS (interruption observed; SELF served stories15m locally)"; else result case4 "PASS (interruption observed) ; SELF half BLOCKED(no native engine in this run)"; fi
  else result case4 "FAIL instrumentation: $(tail -5 "$OUT/inst-c4.txt" | tr '\n' ' ')"; fi
}

# ---------------------------------------------------------------------------------------------------------------------------------- (5)
case5() {
  say "case 5: quiescence; the emulator's own packet capture (-tcpdump) shows 0 packets on the mesh port for 3 minutes"
  [ -f "${PCAP:-}" ] || { result case5 "BLOCKED(the emulator was not started with -tcpdump \$PCAP)"; return; }
  clear_ext
  inst c5 c5_quiescenceIdleWithTheMeshOnSendsNothing -e asom.e3.idleSeconds 180
  logcat_wait 'IDLE_START=[0-9]+' 90 >/dev/null; sleep 2
  local before; before="$(tcpdump -nn -r "$PCAP" "tcp port $MESHPORT" 2>/dev/null | wc -l)"
  if inst_wait c5; then
    local after; after="$(tcpdump -nn -r "$PCAP" "tcp port $MESHPORT" 2>/dev/null | wc -l)"
    if [ "$((after - before))" -eq 0 ]; then result case5 "PASS (0 packets on tcp/$MESHPORT in 180 s idle; capture $PCAP)"; else result case5 "FAIL $((after - before)) packets on tcp/$MESHPORT while idle"; fi
  else result case5 "FAIL instrumentation: $(tail -5 "$OUT/inst-c5.txt" | tr '\n' ' ')"; fi
}

# ---------------------------------------------------------------------------------------------------------------------------------- (6)
case6() {
  say "case 6a: the host D types a WRONG code and refuses"
  clear_ext; rm -f "$OUT/c6a-host.txt"
  sh "$KIT/bin/test-lender.sh" --role lender --loopback --port "$HOSTPORT" --advertise "10.0.2.2:$HOSTPORT" --sas 000000 --dir "$OUT/c6a-state" --model stories15m > "$OUT/c6a-host.txt" 2>&1 &
  HOSTPID=$!
  lender_bound "$OUT/c6a-host.txt" || { result case6a "FAIL the host lender did not bind 127.0.0.1:$HOSTPORT"; stop_host; return; }
  for _ in $(seq 60); do grep -q '^QR: ' "$OUT/c6a-host.txt" 2>/dev/null && break; sleep 1; done
  push_text qr.txt "$(sed -n 's/^QR: //p' "$OUT/c6a-host.txt" | head -1)"
  inst c6a c6a_hostTypesAWrongCodeAndRefuses
  if inst_wait c6a && ! grep -q '^PAIRED ' "$OUT/c6a-host.txt"; then result case6a PASS; else result case6a "FAIL"; fi
  stop_host

  say "case 6b: the emulator D types a WRONG code and refuses"
  clear_ext
  inst c6b c6b_emulatorTypesAWrongCodeAndRefuses
  for _ in $(seq 60); do adbsh "test -f $EXT/my-qr.txt" 2>/dev/null && break; sleep 1; done
  local qr; qr="$(adbsh "cat $EXT/my-qr.txt" 2>/dev/null | tr -d '\r')"
  redir_add
  if ! reaches; then blocked_evidence; result case6b "BLOCKED(emulator networking: see blocked-networking.txt)"; redir_del; return; fi
  local qr2; qr2="$(printf '%s' "$qr" | sed -E "s/a=[^&]*/a=127.0.0.1:$REDIRPORT/")"
  sh "$KIT/bin/test-lender.sh" --role requester --loopback --join "$qr2" --approve --dir "$OUT/c6b-state" > "$OUT/c6b-host.txt" 2>&1 &
  HOSTPID=$!
  if inst_wait c6b; then result case6b PASS; else result case6b "FAIL instrumentation: $(tail -5 "$OUT/inst-c6b.txt" | tr '\n' ' ')"; fi
  stop_host; redir_del
}

# ---------------------------------------------------------------------------------------------------------------------------------- (7)
case7() {
  say "case 7: a new Network closes the listener until the owner reconfirms"
  clear_ext
  inst c7 c7_aNewNetworkClosesTheListenerUntilReconfirmed
  logcat_wait 'READY_FOR_NETWORK_CHANGE=' 90 >/dev/null || { result case7 "FAIL the emulator never became ready"; return; }
  adbsh "svc wifi disable" >/dev/null 2>&1; sleep 5; adbsh "svc wifi enable" >/dev/null 2>&1
  if inst_wait c7; then result case7 PASS; else
    if adbsh "ip -o -4 addr show wlan0" 2>/dev/null | grep -q inet; then result case7 "FAIL instrumentation: $(tail -5 "$OUT/inst-c7.txt" | tr '\n' ' ')"
    else result case7 "BLOCKED(emulator networking: this image has no Wi-Fi interface to toggle; an Ethernet-only emulator never changes Network)"; fi
  fi
}

# ---------------------------------------------------------------------------------------------------------------------------------- the wear emulator
wear_w1() {
  say "wear w1: the watch (D) shows its code; the host requester joins; one borrow from the host lender at 10.0.2.2"
  clear_ext
  adb shell am instrument -w -e asom.e3.case w1 -e class xyz.mdhv.asom.wear.WearMeshE3Test "$PKG.test/$RUNNER" > "$OUT/inst-w1.txt" 2>&1 &
  INSTPID=$!
  # wait for the code, but stop as soon as the instrumentation has ended (it ends early on any failure before the window opens)
  for _ in $(seq 120); do
    adbsh "test -f $EXT/my-qr.txt" 2>/dev/null && break
    kill -0 "$INSTPID" 2>/dev/null || break
    sleep 1
  done
  local qr; qr="$(adbsh "cat $EXT/my-qr.txt" 2>/dev/null | tr -d '\r')"
  if [ -z "$qr" ]; then
    adb logcat -d -s ASOM_E3:I AndroidRuntime:E 2>/dev/null | tail -60 > "$OUT/logcat-w1.txt"
    local why; why="$(adbsh "cat $EXT/fail.txt" 2>/dev/null | tr -d '\r' | head -3 | tr '\n' ' ')"
    blocked_evidence
    { echo "--- dumpsys connectivity (networks, transports)"; adbsh "dumpsys connectivity" 2>&1 | head -150
      echo "--- instrumentation output"; cat "$OUT/inst-w1.txt"; echo "--- fail.txt (offered networks and why)"; adbsh "cat $EXT/fail.txt" 2>&1; } >> "$OUT/blocked-networking.txt"
    adbsh "cat $EXT/fail.txt" 2>/dev/null | tr -d '\r' > "$OUT/w1-fail.txt"
    if only_ineligible_networks "$OUT/w1-fail.txt"; then
      # The product is right: ConnectivityManager classes this image's only network as cellular and the mesh never uses cellular (invariant). Evidence: w1-fail.txt.
      result wear_w1 "BLOCKED(emulator networking: the Wear image's only network is classified cellular by ConnectivityManager; the mesh never uses cellular; see w1-fail.txt and blocked-networking.txt)"
    elif [ -z "$(adbsh "ip -o -4 addr show" 2>/dev/null | awk '$2=="wlan0"||$2=="eth0"')" ]; then
      # BLOCKED only on evidence, as case7 does: the guest really has no Wi-Fi or Ethernet link
      result wear_w1 "BLOCKED(emulator networking: the guest has no inet address on wlan0 or eth0; see blocked-networking.txt)"
    else
      result wear_w1 "FAIL the watch opened no pairing window although the guest has $(guest_addr): ${why:-no fail.txt; instrumentation: $(tail -5 "$OUT/inst-w1.txt" | tr '\n' ' ')} (see blocked-networking.txt, logcat-w1.txt, inst-w1.txt)"
    fi
    return
  fi
  redir_add
  if ! reaches; then blocked_evidence; result wear_w1 "BLOCKED(emulator networking: see blocked-networking.txt)"; redir_del; return; fi
  local qr2; qr2="$(printf '%s' "$qr" | sed -E "s/a=[^&]*/a=127.0.0.1:$REDIRPORT/")"
  mkfifo "$OUT/w1-in" 2>/dev/null
  sh "$KIT/bin/test-lender.sh" --role requester --loopback --join "$qr2" --advertise "10.0.2.2:$HOSTPORT" --port "$HOSTPORT" --dir "$OUT/w1-state" --model stories15m < <(tail -f "$OUT/w1-in") > "$OUT/w1-host.txt" 2>&1 &
  HOSTPID=$!
  local sas; for _ in $(seq 60); do sas="$(sed -n 's/^SAS: //p' "$OUT/w1-host.txt" | head -1)"; [ -n "$sas" ] && break; sleep 1; done
  [ -n "$sas" ] || { result wear_w1 "FAIL the host requester showed no SAS"; stop_host; return; }
  push_text sas.txt "$sas"; echo "" > "$OUT/w1-in"
  wait "$HOSTPID" 2>/dev/null; HOSTPID=""
  # phase B: the SAME host identity (same --dir) serves as a lender advertised at 10.0.2.2
  sh "$KIT/bin/test-lender.sh" --role lender --loopback --port "$HOSTPORT" --advertise "10.0.2.2:$HOSTPORT" --dir "$OUT/w1-state" --model stories15m --decode-tps 40 --ttft-ms 50 > "$OUT/w1-lender.txt" 2>&1 &
  HOSTPID=$!
  lender_bound "$OUT/w1-lender.txt" || { result wear_w1 "FAIL the host lender did not bind 127.0.0.1:$HOSTPORT"; stop_host; return; }
  for _ in $(seq 30); do grep -q '^READY' "$OUT/w1-lender.txt" 2>/dev/null && break; sleep 1; done
  push_text phase-b.txt "$HOSTPORT"
  if inst_wait w1; then result wear_w1 PASS; else result wear_w1 "FAIL instrumentation: $(tail -5 "$OUT/inst-w1.txt" | tr '\n' ' ')"; fi
  stop_host; redir_del
}

: > "$OUT/summary.txt"
say "guest interface: $(guest_addr)"
CASES="${CASES:-case2 case3 case4 case5 case6 case7}"
case "${WEAR:-0}" in 1) wear_w1 ;; *) for c in $CASES; do "$c"; done ;; esac
cat "$OUT/summary.txt"
[ "$FAILS" -eq 0 ]
