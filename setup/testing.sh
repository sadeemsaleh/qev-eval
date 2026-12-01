#!/usr/bin/env bash
# The testing baseline (testing/difftest.py) needs only DuckDB's Python package, in its own environment.
set -e
cd "$(dirname "$0")/.."
mkdir -p tools
rm -rf tools/testing-venv
python3 -m venv tools/testing-venv
tools/testing-venv/bin/pip install -q duckdb==2.0.0
tools/testing-venv/bin/python -c 'import duckdb; print("duckdb", duckdb.__version__)'
echo "Testing: OK"
