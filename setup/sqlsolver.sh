#!/usr/bin/env bash
# Download SQLSolver at the pinned commit and build it (needs Java 17; uses SQLSolver's own Gradle wrapper).
set -e
cd "$(dirname "$0")/.."
rm -rf tools/SQLSolver
git clone -q https://github.com/SJTU-IPADS/SQLSolver.git tools/SQLSolver
cd tools/SQLSolver
git checkout -q dcc2a91d8971a4c4d30b055f99d7d8428a1b754b
./gradlew -q compileJava fatjar
ls build/libs && echo "SQLSolver: OK"
