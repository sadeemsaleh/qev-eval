#!/usr/bin/env bash
# Download SPES at the pinned commit and build it with the Z3 4.6.0 Java bindings.
# SPES's own pom.xml does not declare Z3, so we use a copy that does (setup/spes-pom.xml).
set -e
cd "$(dirname "$0")/.."
mkdir -p tools
# Z3 4.6.0 (the version SPES's README asks for): Java jar + native libraries
if [ ! -f tools/z3-4.6.0/bin/com.microsoft.z3.jar ]; then
  curl -sSLo tools/z3.zip https://github.com/Z3Prover/z3/releases/download/z3-4.6.0/z3-4.6.0-x64-ubuntu-16.04.zip
  (cd tools && unzip -q -o z3.zip && rm -rf z3-4.6.0 && mv z3-4.6.0-x64-ubuntu-16.04 z3-4.6.0 && rm z3.zip)
fi
rm -rf tools/spes
git clone -q https://github.com/georgia-tech-db/spes.git tools/spes
cd tools/spes
git checkout -q 8049f98d8e64a5c2c43d1ed581e7d5b6e0a006e2
cp ../../setup/spes-pom.xml pom.xml
mvn -q install:install-file -Dfile=../z3-4.6.0/bin/com.microsoft.z3.jar \
    -DgroupId=com.microsoft -DartifactId=z3 -Dversion=4.6.0 -Dpackaging=jar
mvn -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=classpath.txt
echo "SPES: OK"
