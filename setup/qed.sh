#!/usr/bin/env bash
# NOTE: this is the slowest setup step (it compiles QED's prover in Rust): expect 10-20 minutes.
# QED = a parser (Java, SQL -> JSON) plus a prover (Rust), at the pinned commits.
#  - The prover is built with stable Rust; it needs libclang and the Z3 headers to build,
#    and the z3 and cvc5 executables at run time (we use Z3 4.12.2 and cvc5 1.2.0).
#  - The parser targets Java 19 with preview features, which only that exact Java version
#    can compile; we build it for Java 21 instead, with a copy of its pom.xml (setup/qed-parser-pom.xml).
set -e
cd "$(dirname "$0")/.."
mkdir -p tools/qed-solvers/bin

sudo apt-get update -qq
sudo apt-get install -y -qq build-essential pkg-config libclang-dev clang libz3-dev openjdk-21-jdk-headless unzip curl >/dev/null

# solvers used by the prover at run time
if [ ! -x tools/qed-solvers/bin/cvc5 ]; then
  curl -sSLo tools/cvc5.zip https://github.com/cvc5/cvc5/releases/download/cvc5-1.2.0/cvc5-Linux-x86_64-static.zip
  unzip -q -o tools/cvc5.zip -d tools/cvc5 && cp tools/cvc5/*/bin/cvc5 tools/qed-solvers/bin/ && rm -rf tools/cvc5 tools/cvc5.zip
fi
if [ ! -x tools/qed-solvers/bin/z3 ]; then
  curl -sSLo tools/z3-4.12.2.zip https://github.com/Z3Prover/z3/releases/download/z3-4.12.2/z3-4.12.2-x64-glibc-2.31.zip
  unzip -q -o tools/z3-4.12.2.zip -d tools/z3-4.12.2 && cp tools/z3-4.12.2/*/bin/z3 tools/qed-solvers/bin/ && rm -rf tools/z3-4.12.2 tools/z3-4.12.2.zip
fi
tools/qed-solvers/bin/z3 --version
tools/qed-solvers/bin/cvc5 --version | head -1

# Rust (stable), if not installed yet
if ! command -v cargo >/dev/null 2>&1 && [ ! -x "$HOME/.cargo/bin/cargo" ]; then
  curl -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal >/dev/null
fi
export PATH="$HOME/.cargo/bin:$PATH"

# prover
rm -rf tools/qed-prover
git clone -q https://github.com/qed-solver/prover.git tools/qed-prover
# QED's code still has "#![feature(...)]" lines from 2023, for features that are standard Rust today;
# RUSTC_BOOTSTRAP=1 lets the stable compiler accept those lines (QED's code is not changed).
(cd tools/qed-prover && git checkout -q 3b726208be843d59064c06d4c4353e783357dc33 && RUSTC_BOOTSTRAP=1 cargo build -q --release)
ls tools/qed-prover/target/release/qed-prover

# parser (Java 21)
rm -rf tools/qed-parser
git clone -q https://github.com/qed-solver/parser.git tools/qed-parser
(cd tools/qed-parser && git checkout -q 684daf23e5c2595726d3411ff3dc04b1c38a4409 && cp ../../setup/qed-parser-pom.xml pom.xml \
  && JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 mvn -q -DskipTests package)
ls tools/qed-parser/target/*jar-with-dependencies.jar
echo "QED: OK"
