# QEV unified evaluation

Runs the selected QEV verifiers under the same conditions:
- one query pair per process;
- the same time limit per pair;
- wall-clock time per pair.

Verifiers so far: **SQLSolver**, **SPES** and **VeriEQL**. Everything is in one Java file, `Evaluate.java`.

| Benchmark | Pairs | Run by | Repetitions |
|---|---|---|---|
| `calcite232`, the shared benchmark | 232 | every verifier | 3 (for timing) |
| `native_calcite`, `native_spark`, `native_tpcc`, `native_tpch` | 232, 127, 19, 22 | SQLSolver (its own suites) | 1 |
| `native_calcite397`, `native_literature`, `native_leetcode400` | 397, 64, 400 | VeriEQL (its own suites; LeetCode is a fixed sample) | 1 |

SPES hard-codes the Calcite schema, so it runs on `calcite232` only.

The pairs run in a different random order in every repetition, with seed = the repetition number. Each pair keeps its fixed ID, so results are still written in ID order.

VeriEQL checks bounds 1 to 5 and stops at the first counterexample. Its `EQ` means "equivalent up to the bound", not a proof.

## Steps

1. **Create the codespace.** Click **Code → Codespaces → Create codespace**. The setup installs Java 17 and 11, Maven and Python, then downloads and builds each verifier. It takes about 10 minutes. When it finishes, `setup.log` contains `SQLSolver: OK`, `SPES: OK` and `VeriEQL: OK`. A failed verifier can be rebuilt alone with `bash setup/sqlsolver.sh`, `bash setup/spes.sh` or `bash setup/verieql.sh`.

2. **Quick test of each verifier** (about 1 minute each). The arguments mean 5 s per pair, 1 repetition, and the first 3 pairs:
   ```
   java Evaluate.java sqlsolver 5 1 3
   java Evaluate.java spes 10 1 12
   java Evaluate.java verieql 10 1 6
   ```
   Many of SPES's first pairs are ones it skips on purpose, so test SPES on at least 12 pairs.
   Every verifier should report some `EQ` or `UNKNOWN` verdicts, not only `ERROR`.

3. **Real run of all verifiers.** This is 60 s per pair and 3 repetitions of calcite232. It keeps running if you close the browser:
   ```
   rm -rf results
   nohup java Evaluate.java all 60 3 > run.log 2>&1 &
   ```
   To see progress, run `tail -c 300 run.log`. It is finished when the log ends with `Done.`

4. **Compare:**
   ```
   java Evaluate.java compare
   ```
   This writes:
   - `results/summary_shared.csv`
   - `results/summary_native.csv`
   - `results/eval_charts.tex`: the two charts for the paper (pgfplots; needs `\usepackage{pgfplots}`)
     - **(a) Verdicts:** for each verifier, how many of the shared pairs it proved, found equivalent up to the bound, refuted, left unknown, timed out on, or did not support.
     - **(b) Definite answers by SQL feature:** for each feature (SPJ, aggregation, outer join, subquery, set operation), the share of pairs each verifier proved or refuted.
   - `results/eval_charts_preview.svg`: the same two charts as an image; click it to look at it in the codespace

5. **Download** the `results` folder and `run.log`, then stop the codespace at github.com/codespaces.

## Verdicts

| Verdict | Meaning |
|---|---|
| `EQ` | proved equivalent |
| `NEQ` | not equivalent |
| `UNKNOWN` | the verifier could not decide |
| `TIMEOUT` | the verifier's own time limit |
| `LIMIT` | our time limit |
| `ERROR` | the verifier crashed, rejected the pair, or skipped it (SPES skips pairs with `EXISTS`, `IN`, `CAST`, ...) |

In the comparison, `TIMEOUT` and `LIMIT` are counted together as timeouts.

## Adding a verifier

Add a class implementing `Verifier` in `Evaluate.java` (see `SQLSolver` and `Spes`), add it to `VERIFIERS`, and add its setup steps as `setup/<name>.sh` and to `setup/all.sh`.
