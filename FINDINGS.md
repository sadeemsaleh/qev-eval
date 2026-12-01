# Findings to report in the paper (evaluation section)

These come from preparing and testing the evaluation, before the final runs.
Numbers marked *test* are from small test runs; replace them with the final numbers.

## Setup and usability of the artifacts
- **SPES** hard-codes the Calcite schema in its Java test sources, so it runs only on the Calcite suite. Its build file does not declare the Z3 library it needs, so it does not build without a manual fix.
- **SPES** skips, by design, every pair containing VALUE, EXISTS, ROW, ORDER, CAST, INTERSECT, EXCEPT or " IN ". That is 91 of the 232 Calcite pairs, and they show as unsupported. On the rest it parses the queries with Calcite, and some still fail to compile ("fail compile").
- **SQLSolver** builds only with Java 17 and Gradle 7.x (Java 25 fails). It bundles its own Z3, and runs on new pairs given only a schema file.
- **QED**'s parser targets Java 19 with preview features, which only that exact Java version compiles; we built it for Java 21. Its parser does not support foreign keys, so QED proves with fewer constraints than the other verifiers.
- **VeriEQL** works only with Z3 4.12.2, into which it copies its own patched Python files. On Python 3.12 it also needs an old setuptools (`pkg_resources`).
- **Polygon**: no public artifact found. **WeTune**: artifact outside GitHub, requires Docker.
- Lesson: "publicly available" is not the same as "usable on a new workload".

## Methodology
- Every verifier checks one pair per process, with the same wall-clock limit per pair (60 s). The time includes start-up and parsing (e.g., QED's parser, Java start-up).
- The shared benchmark is run 3 times. The pairs run in a different random order each time, to rule out order effects such as warm-up, caches or a busy neighbour on the cloud host. The time of a pair is its median over the runs, and the verdict comes from the first run; verdict changes between runs are counted.
- VeriEQL's own timeout applies to each bound separately; we apply one limit to the whole pair, like for the others.
- All runs on one machine (GitHub Codespaces, 4 cores); report its details from setup.log.

## What the verdicts mean (to explain in the text)
- "Equivalent" means different things: a proof (SQLSolver, QED, SPES), equivalent up to the bound (VeriEQL), or no difference found on random databases (testing). The charts keep "proved" and "no counterexample found" apart.
- **Testing** runs both queries on up to 500 random databases (at most 4 rows per table; the paper currently says 5, so fix it) within 10 s. NEQ = a confirmed counterexample on a real engine. "No difference found" is not a proof. "Unsupported" mostly means DuckDB rejects Calcite-generated SQL, e.g., CAST of TIME to TIMESTAMP, or identifiers such as EXPR$0 and $f0. This is a dialect limit, not a property of the pair.
- On the Calcite suite (almost all equivalent pairs), the refuters (VeriEQL, testing) have little to answer definitely. This is expected; they matter on suites with wrong queries (Literature, LeetCode).
- *Test*: SQLSolver answered NEQ on 5 of the first 40 Calcite pairs. Cross-check these against VeriEQL and testing (results/conflicts.csv). Each conflict is a soundness issue, a difference in assumed semantics or constraints, or a wrong benchmark label.

## Reporting choices
- Charts: (a) verdicts per verifier; (b) definite answers by SQL feature; (c) time per answered pair by SQL feature, as candlesticks: box = middle half of the pairs, line = median, whiskers = fastest and slowest. Times are on a log scale.
- Median rather than mean in the table, because a few slow pairs pull the mean far from the typical case.
