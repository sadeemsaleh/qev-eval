# QEV unified evaluation

Runs the selected QEV verifiers under the same conditions:
- one query pair per process;
- the same time limit per pair;
- wall-clock time per pair.

Verifiers: **SQLSolver**, **QED**, **SPES**, **VeriEQL** and the **testing** baseline (our own; random databases on DuckDB). Everything is in one Java file, `Evaluate.java`.

| Benchmark | Pairs | Run by | Repetitions |
|---|---|---|---|
| **Shared:** `calcite232`, the original Calcite suite | 232 | every verifier | 3 (for timing) |
| **Shared:** `spark127`, the Spark SQL rule pairs (from SQLSolver) | 127 | every verifier except SPES | 3 |
| **Shared:** `literature64`, classic pitfalls, incl. non-equivalent pairs (from VeriEQL) | 64 | every verifier except SPES | 3 |
| `native_calcite`, `native_tpcc`, `native_tpch` | 232, 19, 22 | SQLSolver (its own suites) | 1 |
| `native_calcite397`, `native_leetcode400` | 397, 400 | VeriEQL and testing (VeriEQL's own suites; LeetCode is a fixed sample) | 1 |
| `native_calcite444` | 444 | QED (its own suite, from the Calcite 1.32 release) | 1 |

**How the shared benchmarks were made.** Each shared benchmark comes from one suite, with its query text copied verbatim. Only its *format* was converted for the other verifiers: the schema (tables, types, NOT NULL, keys) is written in each tool's syntax. The conversion is `setup/convert_benchmarks.py`, so anyone can inspect it. The one deliberate difference is that QED's parser cannot read foreign keys, so they are left out for QED.

**Fairness check of the conversions.** `compare` also writes `results/conversion_check.csv`. Where a Calcite pair is both in our shared benchmark and in a verifier's own suite, it compares the verifier's verdicts on the two versions:
- SQLSolver's own Calcite suite has the same 232 pairs, in the same order.
- QED's own suite has 198 of them, matched by Calcite test name.

A pair that a verifier proves in its own version but not in ours may be our conversion's fault, so inspect it before reporting.

SPES hard-codes the Calcite schema, so it runs on `calcite232` only.

QED's time on the shared benchmark includes its parser, which turns the SQL into its JSON input. Its own suite ships already parsed. QED's parser does not support foreign keys, so they are left out of its schema.

`FINDINGS.md` collects what we learned while setting up and testing the evaluation, for the paper.

The pairs run in a different random order in every run, with seed = the run number. Each pair keeps its fixed ID, so results are still written in ID order.

VeriEQL checks bounds 1 to 5 and stops at the first counterexample. Its `EQ` means "equivalent up to the bound", not a proof.

The testing baseline (`testing/difftest.py`) runs both queries on up to 500 random databases, with at most 4 rows per table, that satisfy the integrity constraints, within 10 s per pair. Every `NEQ` it reports comes with a counterexample; its `EQ` only means that no difference was found.

## Steps

1. **Create the codespace.** Click **Code → Codespaces → Create codespace**. The setup installs Java 17 and 11, Maven and Python, then downloads and builds each verifier. It builds QED **last**, and QED is the slow step: its prover is compiled in Rust, which takes **10–20 minutes**. **Wait** until the terminal prints `QED: OK` (about 20–30 minutes in total) before running anything. When it finishes, `setup.log` contains `SQLSolver: OK`, `SPES: OK`, `VeriEQL: OK`, `Testing: OK` and `QED: OK`. A failed verifier can be rebuilt alone with `bash setup/sqlsolver.sh`, `bash setup/spes.sh`, `bash setup/verieql.sh`, `bash setup/testing.sh` or `bash setup/qed.sh`.

2. **Quick test of each verifier** (about 1 minute each). The arguments mean 5 s per pair, run 1, and the first 3 pairs:
   ```
   java Evaluate.java sqlsolver 5 1 3
   java Evaluate.java spes 10 1 12
   java Evaluate.java verieql 10 1 6
   java Evaluate.java testing 12 1 6
   java Evaluate.java qed 10 1 6
   ```
   Many of SPES's first pairs are ones it skips on purpose, so test SPES on at least 12 pairs.
   Every verifier should report some `EQ` or `UNKNOWN` verdicts, not only `ERROR`.

3. **Real runs: one per day, three days.** Each command does **one** run of every verifier, one pair at a time, with 60 s per pair. Run 1 covers the shared benchmarks and each verifier's own suites; runs 2 and 3 repeat only the shared benchmarks, for the timing. Use the **same machine type** every day, since the times depend on it.
   - Day 1 (before the first run only: `rm -rf results`):
     ```
     nohup java Evaluate.java all 60 1 --hours 3.5 > run1.log 2>&1 &
     ```
   - Day 2: `nohup java Evaluate.java all 60 2 --hours 3.5 > run2.log 2>&1 &`
   - Day 3: `nohup java Evaluate.java all 60 3 --hours 3.5 > run3.log 2>&1 &`

   `--hours 3.5` stops the run cleanly after 3.5 hours, before the codespace's longest idle timeout (4 hours, set at github.com/settings/codespaces). Every finished pair is saved at once, so if the run stops for any reason (the hour limit, the idle timeout, a closed codespace), **repeat the same command** and it continues where it stopped; finished benchmarks are skipped. To see progress, run `tail -c 300 run1.log`. A run is finished when its log ends with `Done.` Keep an eye on your monthly Codespaces quota (github.com/settings/billing).

4. **Compare:**
   ```
   java Evaluate.java compare
   ```
   You can run it after any day: it combines all the runs found in `results/` (verdicts from run 1, the time of a pair is its median over the runs, and it counts the verdicts that changed between runs).
   For each shared benchmark, this writes `results/summary_<benchmark>.csv`. It also writes `results/summary_native.csv` and:
   - `results/eval_<benchmark>_verdicts.tex`, `_features.tex` and `_time.tex`: one chart each, for the paper (pgfplots; needs `\usepackage{pgfplots}` and `\usepgfplotslibrary{statistics}`). Each is a third of the text width, so the paper shows the three benchmarks side by side; the legends are `results/eval_legend_verdicts.tex` and `results/eval_legend_verifiers.tex`. Copy them all into the paper's `figures/` folder.
     - **Verdicts:** for each verifier, how many pairs it proved, found no counterexample for (VeriEQL's bounded search, or testing), refuted, left unknown, timed out on, or did not support.
     - **Features:** for each SQL feature (SPJ, aggregation, outer join, subquery, set operation), the share of pairs each verifier proved or refuted.
     - **Time:** time per answered pair, one box per verifier with every pair as a dot, on a log scale. The box covers the middle half of the pairs, the line is the median, and the whiskers reach the fastest and the slowest pair.
   - Colors follow the paper's taxonomy: SQLSolver, QED and SPES (representation-based) in shades of teal, VeriEQL and testing (search-based) in shades of violet.
   - `results/conflicts_<benchmark>.csv`: pairs where one verifier proved equivalence and another reported non-equivalence. Check each one by hand: it is a soundness issue, a difference in assumed semantics or constraints, or a wrong benchmark label.
   - `results/eval_charts_<benchmark>_preview.svg`: the charts as an image; click it to look at it in the codespace

5. **Download** the `results` folder and the `run*.log` files, then stop the codespace at github.com/codespaces.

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
