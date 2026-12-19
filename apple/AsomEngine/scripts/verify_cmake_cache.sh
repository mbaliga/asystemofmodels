#!/usr/bin/env bash
# Verifies the llama.cpp network-safety options (tools/engine/README.md) in a CMakeCache.txt.
#
#   verify_cmake_cache.sh <label> <CMakeCache.txt> <log-file> [EXTRA_OPTION_THAT_MUST_BE_OFF ...]
#
# Must be OFF: LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER
#              LLAMA_BUILD_APP LLAMA_OPENSSL, plus any extra options given.
# Must be OFF when the cache declares them: LLAMA_BUILD_UI LLAMA_CONNECT.
# Recorded only: LLAMA_USE_PREBUILT_UI LLAMA_TOOLS_INSTALL LLAMA_BUILD_MTMD (the first two only act when the
# server or UI is built, which the options above exclude).
# Prints one "<label> <OPTION>=<value>" line per option to stdout and appends it to <log-file>. Exit 1 on any
# violation (the violation goes to stderr).
set -euo pipefail

label="${1:?label}"
cache="${2:?CMakeCache.txt}"
log="${3:?log file}"
shift 3
extra=("$@")

if [[ ! -f "$cache" ]]; then
  echo "FAIL: $cache missing" >&2
  exit 1
fi

value_of() { sed -n "s/^$1:[A-Z]*=\(.*\)$/\1/p" "$cache" | head -n1; }

fail=0
for opt in LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER \
           LLAMA_BUILD_APP LLAMA_OPENSSL ${extra[@]+"${extra[@]}"}; do
  val="$(value_of "$opt")"
  echo "$label $opt=${val:-<unset>}" | tee -a "$log"
  if [[ "$val" != "OFF" ]]; then
    echo "FAIL: $label $opt is '${val:-<unset>}', must be OFF" >&2
    fail=1
  fi
done
for opt in LLAMA_BUILD_UI LLAMA_CONNECT; do
  val="$(value_of "$opt")"
  echo "$label $opt=${val:-<undeclared>}" | tee -a "$log"
  if [[ -n "$val" && "$val" != "OFF" ]]; then
    echo "FAIL: $label $opt is '$val', must be OFF" >&2
    fail=1
  fi
done
for opt in LLAMA_USE_PREBUILT_UI LLAMA_TOOLS_INSTALL LLAMA_BUILD_MTMD; do
  echo "$label $opt=$(value_of "$opt")" | tee -a "$log"
done

# No server, CLI or tool binary may exist next to the cache.
builddir="$(dirname "$cache")"
stray="$(find "$builddir" -type f \( -name 'llama-server*' -o -name 'llama-cli*' -o -name 'llama-bench*' \
          -o -name 'llama-mtmd-cli*' -o -name 'llama-connect*' \) 2>/dev/null | head -n3)"
if [[ -n "$stray" ]]; then
  echo "FAIL: tool binaries were built in $builddir: $stray" >&2
  fail=1
fi
exit "$fail"
