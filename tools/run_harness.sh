#!/bin/sh
# Compiles the Android-free core classes and runs the JVM harness against tools/mock_camera.py.
# Four independent parts run at the same time, each with its own mock cameras, ports and folder.
# Usage: tools/run_harness.sh [scratch dir]
set -eu
cd "$(dirname "$0")/.."
SCRATCH=${1:-${TMPDIR:-/tmp}/dashcam-test}
rm -rf "$SCRATCH/out"
mkdir -p "$SCRATCH/out"
javac -nowarn -encoding UTF-8 -d "$SCRATCH/out" src/com/trydent/dashcamsync/core/*.java tools/HarnessTest.java
pids=
for part in main guard guard2 probe; do
    rm -rf "$SCRATCH/$part"
    mkdir -p "$SCRATCH/$part"
    java -cp "$SCRATCH/out" HarnessTest "$PWD/tools/mock_camera.py" "$SCRATCH/$part" "$part" > "$SCRATCH/$part.log" 2>&1 &
    pids="$pids $!"
done
rc=0
for p in $pids; do wait "$p" || rc=1; done
cat "$SCRATCH/main.log" "$SCRATCH/guard.log" "$SCRATCH/guard2.log" "$SCRATCH/probe.log"
exit $rc
