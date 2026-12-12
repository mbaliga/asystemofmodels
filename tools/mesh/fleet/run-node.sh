#!/bin/sh
# TEST ONLY (labelled, ASOM_TESTKIT=1): starts ONE node of the fleet from the INSTALLED jars with the fleet kit appended to the class path. The package launchers carry no
# such hook (check-no-testkit.py), so this command line is the only place the testkit meets a package. VIRTUALIZED - NOT DEVICE EVIDENCE.
#   env NODE_NAME   the node's device name (A..E)
#   env NODE_FLAGS  extra FleetNodeLauncher flags, e.g. "--scripted-lender --decode-tps 3" for the testkit slow lender E
#   env ENGINE      "native" (default): -Dasom.engine.lib.dir points at the staged llama.cpp build; "none": no engine library (E, and local smoke runs)
set -eu
: "${NODE_NAME:?}"
mkdir -p "$HOME/logs" "$HOME/tap"
[ -f "$HOME/node.json" ] || printf '{"meshPort": 11436, "eligibleHoldMs": 0, "sampleIntervalMs": 1000}\n' > "$HOME/node.json"
ENGINE_OPT=""
if [ "${ENGINE:-native}" = native ] && [ -f /opt/asom-fleet/engine/native-manifest.json ]; then ENGINE_OPT="-Dasom.engine.lib.dir=/opt/asom-fleet/engine"; fi
# shellcheck disable=SC2086
exec /opt/asom/current/lib/runtime/bin/java -Xmx${NODE_XMX:-512m} -Dfile.encoding=UTF-8 -Dasom.mesh.testLoopback=true $ENGINE_OPT \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -Duser.home="$HOME" \
  -cp "/opt/asom/current/lib/app/*:/opt/asom-fleet/kit/lib/*" \
  xyz.mdhv.asom.loadgen.testkit.FleetNodeLauncher --name "$NODE_NAME" --dir "$HOME/tap" --config "$HOME/node.json" ${NODE_FLAGS:-} \
  >> "$HOME/logs/node.out" 2>> "$HOME/logs/node.err"
