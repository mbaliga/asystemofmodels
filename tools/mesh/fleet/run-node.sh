#!/bin/sh
# TEST ONLY (labelled, ASOM_TESTKIT=1): starts ONE node of the fleet from the INSTALLED jars with the fleet kit appended to the class path. The package launchers carry no
# such hook (check-no-testkit.py), so this command line is the only place the testkit meets a package. VIRTUALIZED - NOT DEVICE EVIDENCE.
#   env NODE_NAME   the node's device name (A..E)
#   env NODE_FLAGS  extra FleetNodeLauncher flags, e.g. "--scripted-lender --decode-tps 3" for the testkit slow lender E
#   env ENGINE      "native" (default): -Dasom.engine.lib.dir points at the staged llama.cpp build; "none": no engine library (E, and local smoke runs)
set -eu
: "${NODE_NAME:?}"
mkdir -p "$HOME/logs" "$HOME/tap"
# The lender's contention governor drains a lender after other CPU stays above cpuOtherDrainPermille (default 40%) for 10 s and holds a 10-minute presence hold-down after it. In a container
# the "other CPU" is the whole runner (five JVMs, two load generators, tcpdump and Docker on 4 vCPU), so every lender left SERVING at load +26 s and stayed gone (hosted CI 2026-12-12: GOAWAY:shutdown
# on B, C and D at +26 s, then MODEL_UNKNOWN on A for 270 s). This is a CI-only testkit launcher: the contention gates are made non-binding (1000 permille); power, thermal, the FSM and the host gate stay real.
[ -f "$HOME/node.json" ] || printf '{"meshPort": 11436, "eligibleHoldMs": 0, "sampleIntervalMs": 1000, "cpuOtherDrainPermille": 1000, "gpuOtherDrainPermille": 1000, "eligiblePermille": 1000}\n' > "$HOME/node.json"
ENGINE_OPT=""
if [ "${ENGINE:-native}" = native ] && [ -f /opt/asom-fleet/engine/native-manifest.json ]; then ENGINE_OPT="-Dasom.engine.lib.dir=/opt/asom-fleet/engine"; fi
# shellcheck disable=SC2086
exec /opt/asom/current/lib/runtime/bin/java -Xmx${NODE_XMX:-512m} -Dfile.encoding=UTF-8 -Dasom.mesh.testLoopback=true $ENGINE_OPT \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Duser.home="$HOME" \
  -cp "/opt/asom/current/lib/app/*:/opt/asom-fleet/kit/lib/*" \
  xyz.mdhv.asom.loadgen.testkit.FleetNodeLauncher --name "$NODE_NAME" --dir "$HOME/tap" --config "$HOME/node.json" ${NODE_FLAGS:-} \
  >> "$HOME/logs/node.out" 2>> "$HOME/logs/node.err"
