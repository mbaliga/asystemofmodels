#!/bin/sh
# TEST-ONLY (mesh-testkit-UNSIGNED-not-for-release): W08 against a real node. --role lender|requester|both (default both). Exit 1 on any failure.
D=$(cd "$(dirname "$0")/.." && pwd)
exec java -Dasom.mesh.testLoopback=true -cp "$D/lib/*" xyz.mdhv.asom.mesh.testkit.W08ServerMain "$@"
