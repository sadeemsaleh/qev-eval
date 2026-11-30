# QEV evaluation, step 1: SQLSolver

Runs SQLSolver (https://github.com/SJTU-IPADS/SQLSolver, commit dcc2a91) on:
- **calcite232**: the shared benchmark, the original 232-pair Calcite suite. Run 3 times, for timing.
- **native_calcite, native_spark, native_tpcc, native_tpch**: SQLSolver's own suites, with 232, 127, 19 and 22 pairs. Run once.

Everything is in one Java file, `RunSQLSolver.java`.

## Steps

1. **Create the codespace.** On this repository's page, click **Code → Codespaces → Create codespace**. When it opens, the terminal at the bottom installs Java 17, downloads SQLSolver and builds it. This takes about 5 minutes. It is done when the terminal prints a line ending in `.jar`.

2. **Quick test** (about 1 minute). In the terminal:
   ```
   java RunSQLSolver.java 5 1 3
   ```
   This means 5 seconds per pair, 1 repetition, and only the first 3 pairs of each benchmark. Every benchmark should show some `EQ` verdicts.

3. **Real run** (under 1 hour per repetition). In the terminal:
   ```
   nohup java RunSQLSolver.java 60 3 > run.log 2>&1 &
   ```
   This means 60 seconds per pair and 3 repetitions of calcite232. It keeps running if you close the browser. To see progress, run `tail -c 300 run.log`. It is finished when the log ends with `Done.`

4. **Collect the results.** Right-click the `results` folder → **Download**, and also download `run.log`.

5. **Stop the codespace.** On github.com/codespaces, click "…" next to the codespace → **Stop codespace**.

## Output

One file per benchmark and repetition: `results/sqlsolver_<benchmark>_rep<k>.tsv`, with the columns `id`, `verdict` and `seconds`.

| Verdict | Meaning |
|---|---|
| `EQ` | proved equivalent |
| `NEQ` | not equivalent, according to SQLSolver |
| `UNKNOWN` | SQLSolver could not decide |
| `TIMEOUT` | SQLSolver's own time limit was reached |
| `LIMIT` | our 60-second limit was reached |
| `ERROR` | SQLSolver crashed or rejected the pair |

`seconds` is the wall-clock time of one SQLSolver process that checks only that pair, including Java start-up.
