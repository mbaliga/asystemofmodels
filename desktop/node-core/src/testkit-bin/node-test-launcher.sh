#!/bin/sh
# TEST ONLY: starts one asom node with the mesh testkit (loopback interface, scripted lender engine, frame tap). Refuses to run without the test flag.
# usage: node-test-launcher.sh [--lender] [--local-fake] [--name N] [--dir D] [--config F] [--decode-tps N] [--fail-after N]
HERE=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
exec java -Dasom.mesh.testLoopback=true --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -cp "$HERE/lib/*" xyz.mdhv.asom.desktop.testkit.NodeTestLauncher "$@"
