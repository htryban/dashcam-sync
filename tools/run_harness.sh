#!/bin/sh
# Compiles the Android-free core classes and runs the JVM harness against tools/mock_camera.py.
# Usage: tools/run_harness.sh [scratch dir]
set -eu
cd "$(dirname "$0")/.."
SCRATCH=${1:-/tmp/claude-0/s/390941742534/scratchpad/dashcam-test}
rm -rf "$SCRATCH/out" "$SCRATCH"/case-*
mkdir -p "$SCRATCH/out"
javac -nowarn -encoding UTF-8 -d "$SCRATCH/out" src/com/trydent/dashcamsync/core/*.java tools/HarnessTest.java
exec java -cp "$SCRATCH/out" HarnessTest "$PWD/tools/mock_camera.py" "$SCRATCH"
