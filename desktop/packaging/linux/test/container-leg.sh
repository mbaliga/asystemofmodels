#!/usr/bin/env bash
# container-leg.sh: install the built package in a distro container, start the packaged node, pair two real processes (S3 stage C). VIRTUALIZED, NOT DEVICE EVIDENCE.
#
#   container-leg.sh --kind debian|arch --image <image@sha256:...> --dist <dir with the built artifacts> --testkit <dir/lib of the test-only node> [--evidence <file.jsonl>]
#
# It runs `docker run` on the CI runner (no systemd in the container: the unit files are checked statically by check-units.py, and are not started). Inside: install the artifact the
# way that distro installs (apt install ./x.deb ; makepkg then pacman -U), run packaged-node-smoke.py against /opt/asom/current, run mesh_two_process.py on the PACKAGED
# jlink runtime's java with the test kit's jars (the shipped runtime really runs the two nodes), then uninstall and require /opt/asom to be gone.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../../.." && pwd)"
kind=""; image=""; dist=""; testkit=""; ev=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --kind) kind="$2"; shift 2 ;; --image) image="$2"; shift 2 ;; --dist) dist="$2"; shift 2 ;; --testkit) testkit="$2"; shift 2 ;; --evidence) ev="$2"; shift 2 ;;
    *) echo "container-leg: unknown argument $1" >&2; exit 2 ;;
  esac
done
case "$kind" in debian|arch) ;; *) echo "container-leg: --kind debian|arch" >&2; exit 2 ;; esac
[ -n "$image" ] && [ -d "$dist" ] && [ -d "$testkit" ] || { echo "container-leg: --image, --dist and --testkit are required" >&2; exit 2; }
dist="$(cd "$dist" && pwd)"; testkit="$(cd "$testkit" && pwd)"
[ -z "$ev" ] || { : > "$ev"; ev="$(cd "$(dirname "$ev")" && pwd)/$(basename "$ev")"; }
mkdir -p "$dist/../out-$kind"; out="$(cd "$dist/../out-$kind" && pwd)"
docker run --rm -v "$repo:/repo:ro" -v "$dist:/dist:ro" -v "$testkit:/testkit:ro" -v "$out:/out" -e KIND="$kind" "$image" bash -s <<'INNER'
set -euo pipefail
RUNAS="setpriv --reuid=65534 --regid=65534 --clear-groups"
if [ "$KIND" = debian ]; then
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends python3 util-linux procps ca-certificates >/dev/null
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends /dist/asom-desktop_*.deb >/dev/null
  dpkg -s asom-desktop | sed -n '1,4p'
  python3 /repo/desktop/packaging/check-no-testkit.py /opt/asom/current | tail -1
else
  pacman -Sy --noconfirm --needed python util-linux fakeroot binutils sudo libarchive >/dev/null
  useradd -m builder
  install -d -o builder -m 0755 /home/builder/w
  cp /dist/asom-desktop-*-linux-x86_64.tar.gz /repo/desktop/packaging/linux/package-user-unit.sh /home/builder/w/
  chown builder /home/builder/w/*
  su builder -c "bash /repo/desktop/packaging/linux/build-arch-pkg.sh --tarball /home/builder/w/asom-desktop-*-linux-x86_64.tar.gz --out /home/builder/w/out"
  cp /home/builder/w/out/asom-desktop-*.pkg.tar.* /out/
  bash /repo/desktop/packaging/check-package.sh /out/asom-desktop-*.pkg.tar.*
  pacman -U --noconfirm /out/asom-desktop-*.pkg.tar.* >/dev/null
  pacman -Qi asom-desktop | sed -n '1,4p'
fi
test -x /opt/asom/current/bin/asom-node
python3 /repo/desktop/packaging/linux/test/packaged-node-smoke.py --prefix /opt/asom/current --runas "$RUNAS" --work /tmp/smoke --evidence /out/smoke.jsonl
mkdir -p /tmp/mesh && chmod 777 /tmp/mesh
python3 /repo/desktop/packaging/ci/mesh_two_process.py --lib /testkit/lib --java /opt/asom/current/lib/runtime/bin/java --runas "$RUNAS" --work /tmp/mesh/w --evidence /out/mesh.jsonl
if [ "$KIND" = debian ]; then dpkg -r asom-desktop >/dev/null; else pacman -R --noconfirm asom-desktop >/dev/null; fi
if [ -e /opt/asom/current ] || [ -e /usr/bin/asom ]; then echo "uninstall left /opt/asom/current or /usr/bin/asom behind"; ls -la /opt/asom 2>&1 | head; exit 1; fi
echo "uninstall: /opt/asom/current and /usr/bin/asom are gone"
INNER
