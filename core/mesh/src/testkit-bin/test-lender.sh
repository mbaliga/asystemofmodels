#!/bin/sh
# TEST-ONLY (mesh-testkit-UNSIGNED-not-for-release): a lender or requester node with a deterministic fake engine. Needs -Dasom.mesh.testLoopback=true (set below).
# See the KDoc of xyz.mdhv.asom.mesh.testkit.TestLenderMain for the options (--port --advertise --decode-tps --ttft-ms --fail-after-tokens --sas --sas-stdin --role requester).
D=$(cd "$(dirname "$0")/.." && pwd)
exec java -Dasom.mesh.testLoopback=true -cp "$D/lib/*" xyz.mdhv.asom.mesh.testkit.TestLenderMain "$@"
