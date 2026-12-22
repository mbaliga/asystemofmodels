#!/usr/bin/env bash
# diag_native_linux.sh <stage-dir>: read-only diagnostics of a staged Linux engine (CI evidence for native crashes).
# Prints, for every shipped .so: RUNPATH/NEEDED/SONAME (readelf -d), the GLIBC/GLIBCXX/CXXABI versions it requires (readelf -V),
# whether it defines libstdc++ symbols (a bundled or interposing C++ runtime), and ldd. Then the host: CPU features and the
# libstdc++ versions installed. It changes nothing and sends nothing.
set -u
stage="${1:?usage: diag_native_linux.sh <stage-dir>}"
echo "== host"; uname -a; (lscpu 2>/dev/null | head -30) || true
echo "== /proc/cpuinfo (first CPU block)"; awk 'BEGIN{n=0} /^$/{n++} n==0{print}' /proc/cpuinfo
echo "== CPU feature flags relevant to ggml ARM variants"
for f in asimddp fphp asimdhp sve sve2 i8mm bf16 sme; do
  if grep -qw "$f" /proc/cpuinfo; then echo "  $f: yes"; else echo "  $f: no"; fi
done
echo "== libstdc++ on the host"
ldconfig -p | grep -E "libstdc\+\+|libgcc_s" || true
for l in $(ldconfig -p | awk '/libstdc\+\+\.so\.6 /{print $NF}' | sort -u); do
  echo "-- $l ($(readlink -f "$l"))"; strings -a "$l" | grep -E '^GLIBCXX_3\.4\.[0-9]+$' | sort -V | tail -1
done
echo "== shipped libraries in $stage"
for f in "$stage"/*.so; do
  echo "---- $(basename "$f")"
  readelf -d "$f" | grep -E "RUNPATH|RPATH|SONAME|NEEDED" || true
  echo "  required versions:"; readelf -V "$f" | grep -oE "(GLIBC|GLIBCXX|CXXABI|GCC)_[0-9.]+" | sort -uV | tr '\n' ' '; echo
  echo "  defined libstdc++-style symbols: $(nm -D --defined-only "$f" 2>/dev/null | grep -cE ' _ZNSt| _ZSt| _ZNKSt| _ZTVSt| _ZTVN9__gnu_cxx')"
  echo "  defined codecvt symbols: $(nm -D --defined-only "$f" 2>/dev/null | grep -c codecvt)"
  ldd "$f" 2>&1 | sed 's/^/  ldd: /'
done
echo "== variant files present"; ls -l "$stage" | grep ggml-cpu || true
