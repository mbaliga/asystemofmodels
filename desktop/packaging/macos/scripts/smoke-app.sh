#!/usr/bin/env bash
# smoke-app.sh: the INSTALLED macOS bundle starts (S3 stage C). Runs on macOS only. UNSIGNED, VIRTUALIZED, NOT DEVICE EVIDENCE.
#   smoke-app.sh <path to an installed asom-node.app> [<evidence.jsonl>]
# Checks: the Info.plist carries NSLocalNetworkUsageDescription and no NSBonjourServices, the bundle passes the package check, `asom-node --version`, `--mode=selftest` exits 0,
# `asom-node --mode=user` (in a scratch HOME, in the background) prints listeners=none and holds NO listening TCP socket while the mesh is off, `asom status` runs, and
# `asom-node --interactive` REFUSES without a terminal (stdin is not a terminal here).
set -uo pipefail
app="${1:?usage: smoke-app.sh <asom-node.app> [evidence.jsonl]}"; ev="${2:-}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fail=0
rec() { # step ok detail
  if [ "$2" = 1 ]; then echo "ok   $1: $3"; else echo "FAIL $1: $3"; fail=1; fi
  [ -z "$ev" ] || printf '{"step":"%s","ok":%s,"detail":"%s","os":"macOS","arch":"%s","label":"VIRTUALIZED - NOT DEVICE EVIDENCE"}\n' "$1" "$([ "$2" = 1 ] && echo true || echo false)" "$(printf '%s' "$3" | tr -d '"\\' | cut -c1-200)" "$(uname -m)" >> "$ev"
}
plist="$app/Contents/Info.plist"
if /usr/libexec/PlistBuddy -c "Print :NSLocalNetworkUsageDescription" "$plist" >/dev/null 2>&1; then rec plist-local-network 1 "NSLocalNetworkUsageDescription present"; else rec plist-local-network 0 "missing"; fi
if /usr/libexec/PlistBuddy -c "Print :NSBonjourServices" "$plist" >/dev/null 2>&1; then rec plist-no-bonjour 0 "NSBonjourServices present"; else rec plist-no-bonjour 1 "NSBonjourServices absent"; fi
if python3 "$here/../../check-no-testkit.py" "$app" >/dev/null; then rec package-check 1 "no testkit or FrameTap class, no launcher hook"; else rec package-check 0 "package check failed"; fi
v="$("$app/Contents/MacOS/asom-node" --version 2>&1)"; [ "$?" = 0 ] && rec version 1 "$v" || rec version 0 "$v"
"$app/Contents/MacOS/asom-node" --mode=selftest >/dev/null 2>&1; [ "$?" = 0 ] && rec selftest 1 "exit 0" || rec selftest 0 "selftest failed"
home="$(mktemp -d)"; err="$home/err.txt"
HOME="$home" TMPDIR="$home/tmp/" "$app/Contents/MacOS/asom-node" --mode=user >/dev/null 2>"$err" </dev/null &
pid=$!
for _ in $(seq 1 120); do grep -q "listeners=" "$err" 2>/dev/null && break; sleep 0.5; done
line="$(grep "listeners=" "$err" | tail -1)"
case "$line" in *listeners=none*) rec start 1 "$line" ;; *) rec start 0 "${line:-$(tail -c 200 "$err")}" ;; esac
n="$(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN 2>/dev/null | tail -n +2 | wc -l | tr -d ' ')"
[ "$n" = 0 ] && rec no-listener 1 "0 TCP listeners while the mesh is off" || rec no-listener 0 "$n TCP listeners"
st="$(HOME="$home" "$app/Contents/MacOS/asom" status --json 2>&1 </dev/null)"; src=$?
if [ "$src" = 0 ]; then rec status 1 "asom status --json exit 0 (with a not-yet-built control socket it answers from the local snapshot)"; else rec status 0 "asom status --json exit $src: $(printf '%s' "$st" | tail -c 160)"; fi
kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
HOME="$home" "$app/Contents/MacOS/asom-node" --mode=user --interactive </dev/null >/dev/null 2>"$home/ierr.txt"; rc=$?
[ "$rc" = 78 ] && rec interactive-needs-terminal 1 "refused with 78 without a terminal" || rec interactive-needs-terminal 0 "exit $rc: $(tail -c 160 "$home/ierr.txt")"
rm -rf "$home"
exit $fail
