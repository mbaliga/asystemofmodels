# TEST ONLY (labelled): one node of the hosted multi-node fleet (.github/workflows/mesh-e2e.yml, linux-fleet). VIRTUALIZED - NOT DEVICE EVIDENCE.
# Built by tools/mesh/fleet_run.py images, in a stage WITH network (package installs), from a base pinned by digest:
#   BASE      debian:13@sha256:... | archlinux:base@sha256:... | ubuntu:24.04@sha256:...   (digests resolved and recorded in the workflow header)
#   INSTALL   deb  = `apt-get install -y /tmp/pkg/asom-desktop_*.deb`  (never a bare dpkg -i)
#             tar  = the app-image tarball extracted under /opt/asom, /opt/asom/current -> it
#   OFFLINE   1 only for a local run behind a proxy that cannot serve the distro mirrors: `apt-get update` and package installs are then best effort
# The image holds the INSTALLED package, the test-only fleet kit (appended to the class path by run-node.sh), the staged native engine, the models and the loadgen.
# It is never published and never part of a package: check-no-testkit.py scans every package, not this image.
ARG BASE=scratch
FROM ${BASE}
ARG INSTALL=tar
ARG OFFLINE=0
USER root
COPY pkg/ /tmp/pkg/
RUN set -eu; \
    need=""; for c in tar gzip; do command -v "$c" >/dev/null 2>&1 || need="$need $c"; done; \
    if command -v apt-get >/dev/null 2>&1; then \
      export DEBIAN_FRONTEND=noninteractive; \
      if [ "$OFFLINE" = 1 ]; then apt-get update -qq || true; else apt-get update -qq; fi; \
      if [ "$INSTALL" = deb ]; then apt-get install -y -qq /tmp/pkg/asom-desktop_*.deb; fi; \
      if [ -n "$need" ]; then apt-get install -y -qq --no-install-recommends $need; fi; \
      apt-get install -y -qq --no-install-recommends iproute2 ca-certificates >/dev/null 2>&1 || true; \
    elif command -v pacman >/dev/null 2>&1; then \
      if [ -n "$need" ]; then pacman -Sy --noconfirm --needed $need; fi; \
      pacman -S --noconfirm --needed iproute2 >/dev/null 2>&1 || true; \
    fi; \
    if [ "$INSTALL" = tar ]; then \
      mkdir -p /opt/asom && tar -xzf /tmp/pkg/asom-desktop-*.tar.gz -C /opt/asom \
      && ln -s "$(ls -d /opt/asom/asom-desktop-* | head -n 1)" /opt/asom/current && ln -sf /opt/asom/current/bin/asom /usr/local/bin/asom; \
    fi; \
    test -x /opt/asom/current/bin/asom-node; test -x /opt/asom/current/lib/runtime/bin/java; \
    useradd -m -u 1100 -s /bin/sh fleet; \
    mkdir -p /home/fleet/run /home/fleet/state /home/fleet/data/asom/models /home/fleet/tmp /home/fleet/out /home/fleet/logs /home/fleet/tap \
    && chmod 700 /home/fleet/run; \
    rm -rf /tmp/pkg
COPY kit/ /opt/asom-fleet/kit/
COPY loadgen/ /opt/asom-loadgen/
COPY engine/ /opt/asom-fleet/engine/
COPY models/ /home/fleet/data/asom/models/
COPY run-node.sh /opt/asom-fleet/run-node.sh
RUN chmod 755 /opt/asom-fleet/run-node.sh && chown -R fleet /home/fleet && ln -sf /opt/asom-loadgen/bin/asom-loadgen /usr/local/bin/asom-loadgen
USER fleet
ENV HOME=/home/fleet XDG_STATE_HOME=/home/fleet/state XDG_DATA_HOME=/home/fleet/data XDG_RUNTIME_DIR=/home/fleet/run TMPDIR=/home/fleet/tmp \
    ASOM_TESTKIT=1 PATH=/opt/asom/current/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin
ENTRYPOINT ["/opt/asom-fleet/run-node.sh"]
