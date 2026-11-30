# QEV unified evaluation

Runs the selected QEV verifiers under the same conditions:
- one query pair per process;
- the same time limit per pair;
- wall-clock time per pair.

Verifiers so far: **SQLSolver** and **SPES**. Everything is in one Java file, `Evaluate.java`.

| Benchmark | Pairs | Run by | Repetitions |
|---|---|---|---|
| `calcite232`, the shared benchmark | 232 | every verifier | 3 (for timing) |
| `native_calcite`, `native_spark`, `native_tpcc`, `native_tpch` | 232, 127, 19, 22 | SQLSolver (its own suites) | 1 |

SPES hard-codes the Calcite schema, so it runs on `calcite232` only.

## Steps

1. **Create the codespace.** Click **Code → Codespaces → Create codespace**. The setup installs Java 17 and 11 and Maven, then downloads and builds each verifier. It takes about 10 minutes. When it finishes, `setup.log` contains `SQLSolver: OK` and `SPES: OK`. A failed verifier can be rebuilt alone with `bash setup/sqlsolver.sh` or `bash setup/spes.sh`.

2. **Quick test of each verifier** (about 1 minute each). The arguments mean 5 s per pair, 1 repetition, and the first 3 pairs:
   ```
   java Evaluate.java sqlsolver 5 1 3
   java Evaluate.java spes 5 1 3
   ```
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
   - `results/eval_charts.tex`: the cactus plot and box plot for the paper (pgfplots)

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
