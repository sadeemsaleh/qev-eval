#!/usr/bin/env bash
# Runs once when the codespace is created. Each verifier can also be (re)built alone:
#   bash setup/sqlsolver.sh   bash setup/spes.sh   bash setup/verieql.sh   bash setup/testing.sh   bash setup/qed.sh
cd "$(dirname "$0")/.."
bash setup/sqlsolver.sh || echo "SQLSolver: FAILED"
bash setup/spes.sh      || echo "SPES: FAILED"
bash setup/verieql.sh   || echo "VeriEQL: FAILED"
bash setup/testing.sh   || echo "Testing: FAILED"
bash setup/qed.sh       || echo "QED: FAILED"
