#!/usr/bin/env bash
# skiko_order_smoke.sh <stage-dir> <model.gguf> <libskiko.so|jar|install-lib-dir>: ERRATA ERR-ENG-15 regression check.
# Compiles engine/tools/skiko_order_driver.c, loads Skiko FIRST and then the staged engine libraries and a model, and prints
# PASS or CRASH. Exit 0 only on PASS. Needs a C compiler (cc, or $ASOM_SMOKE_CC); $ASOM_SMOKE_RUN is an optional launcher
# prefix (for example "qemu-aarch64 -cpu max"). Reads files only, makes no network call.
set -u
stage="${1:?usage: skiko_order_smoke.sh <stage-dir> <model.gguf> <libskiko.so|skiko jar|dir with the jar>}"
model="${2:?model}"
sk="${3:?skiko}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
if [ -d "$sk" ]; then sk="$(ls "$sk"/skiko-awt-runtime-linux-*.jar | head -1)"; fi
case "$sk" in
  *.jar) (cd "$tmp" && unzip -o -q "$sk" 'libskiko-linux-*.so'); sk="$(ls "$tmp"/libskiko-linux-*.so | head -1)" ;;
esac
echo "skiko: $sk"
${ASOM_SMOKE_CC:-cc} -O1 "$here/skiko_order_driver.c" -o "$tmp/drv" -ldl || { echo "CRASH-NOT-RUN: driver did not compile"; exit 2; }
# shellcheck disable=SC2086
${ASOM_SMOKE_RUN:-} "$tmp/drv" "$(cd "$stage" && pwd)" "$model" "$sk"
rc=$?
if [ "$rc" -eq 0 ]; then echo "PASS skiko-first load order (exit 0)"; exit 0; fi
echo "CRASH skiko-first load order (exit $rc; 139 = SIGSEGV)"; exit 1
