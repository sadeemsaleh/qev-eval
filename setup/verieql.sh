#!/usr/bin/env bash
# Download VeriEQL at the pinned commit and give it its own Python environment.
# VeriEQL only works with z3-solver 4.12.2 plus its own patched copies of the Z3 Python files.
set -e
cd "$(dirname "$0")/.."
mkdir -p tools
rm -rf tools/VeriEQL tools/verieql-venv
git clone -q https://github.com/VeriEQL/VeriEQL.git tools/VeriEQL
(cd tools/VeriEQL && git checkout -q 493cbb81000205e33b0623cfd1c39106fa035fae)
python3 -m venv tools/verieql-venv
# setuptools < 81 still provides pkg_resources, which Z3 4.12.2 imports (Python 3.12 venvs no longer include it)
tools/verieql-venv/bin/pip install -q "setuptools<81" z3-solver==4.12.2.0 "mo-sql-parsing==8.205.22260" ujson ordered_set lark tqdm pandas pyyaml prettytable
Z3DIR=$(tools/verieql-venv/bin/python -c 'import z3, os; print(os.path.dirname(z3.__file__))')
cp tools/VeriEQL/z3py_libs/*.py "$Z3DIR/"
tools/verieql-venv/bin/python -c 'import z3; print("z3", z3.get_version_string())'
echo "VeriEQL: OK"
