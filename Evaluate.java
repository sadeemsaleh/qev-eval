import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Unified evaluation of QEV verifiers, in one file.
 *
 * Every verifier checks one query pair per process, with the same time limit per pair, and the
 * wall-clock time of that process is recorded. The shared benchmark (calcite232) is run several
 * times for timing; each verifier's own benchmarks are run once.
 *
 * Usage (from the repository folder):
 *   java Evaluate.java <verifier> [seconds] [run] [first N pairs] [--hours H]   run one verifier
 *   java Evaluate.java all        [seconds] [run]                 [--hours H]   run every verifier
 *   java Evaluate.java compare                                                  tables and charts
 *   java Evaluate.java retry <verifier> [seconds] [run]                         rerun only the ERROR pairs of one run
 * Verifiers: sqlsolver, qed, spes, verieql, testing
 * One command does ONE run. Run 1 covers the shared benchmarks and each verifier's own suites; runs 2
 * and 3 (e.g. on later days) repeat only the shared benchmarks. "compare" combines all runs found in
 * results/: verdicts from run 1, the time of a pair is its median over the runs.
 * In every run the pairs go in a different random order (seed = run number), so that the order cannot
 * bias the times; each pair keeps its fixed ID, and results are written in ID order.
 * Resumable: every finished pair is saved at once, so if the codespace stops (or --hours is reached),
 * repeating the same command continues where it stopped. Finished benchmarks are skipped.
 * Defaults: 60 seconds per pair, run 1, all pairs, no hour limit.
 * Example quick test: java Evaluate.java spes 5 1 3
 *
 * Output: results/<verifier>_<benchmark>_rep<k>.tsv with columns id, verdict, seconds.
 * Verdicts: EQ, NEQ, UNKNOWN, TIMEOUT (the verifier's own), LIMIT (our time limit), ERROR (crashed,
 * rejected or skipped the pair).
 */
public class Evaluate {

    static final Path TOOLS = Paths.get("tools").toAbsolutePath();
    static final Path RESULTS = Paths.get("results");
    /** The shared benchmarks: every verifier runs them (SPES only calcite232), REPS times, for timing and comparison. */
    static final List<String> SHARED = List.of("calcite232", "spark127", "literature64");

    /** How to run one verifier on one pair. */
    interface Verifier {
        String name();
        /** Benchmark name -> list of pair inputs, in pair order. */
        Map<String, List<Path[]>> benchmarks() throws IOException;
        /** Runs one pair in a fresh temporary folder; returns the verdict, or null if the limit was hit. */
        String run(Path[] pair, Path tmp, int seconds) throws Exception;
    }

    // ---------------------------------------------------------------- SQLSolver
    /** SQLSolver: sql1.sql / sql2.sql / schema.sql, one query per line (benchmarks/<name>/). */
    static class SQLSolver implements Verifier {
        final Path home = TOOLS.resolve("SQLSolver");
        public String name() { return "sqlsolver"; }

        public Map<String, List<Path[]>> benchmarks() throws IOException {
            Map<String, List<Path[]>> out = new LinkedHashMap<>();
            List<Path> dirs = new ArrayList<>(sortedDirs(Paths.get("benchmarks")));
            dirs.sort(Comparator.comparing((Path d) -> SHARED.contains(d.getFileName().toString()) ? SHARED.indexOf(d.getFileName().toString()) : 99)
                    .thenComparing(Path::toString));
            for (Path dir : dirs) {
                List<String> q1 = Files.readAllLines(dir.resolve("sql1.sql"));
                List<String> q2 = Files.readAllLines(dir.resolve("sql2.sql"));
                List<Path[]> pairs = new ArrayList<>();
                for (int i = 0; i < Math.min(q1.size(), q2.size()); i++) {
                    // each "pair" here: the benchmark folder plus the line number (encoded in a Path)
                    pairs.add(new Path[]{dir, Paths.get(Integer.toString(i))});
                }
                out.put(dir.getFileName().toString(), pairs);
            }
            return out;
        }

        public String run(Path[] pair, Path tmp, int seconds) throws Exception {
            Path dir = pair[0];
            int line = Integer.parseInt(pair[1].toString());
            Files.writeString(tmp.resolve("a.sql"), Files.readAllLines(dir.resolve("sql1.sql")).get(line) + "\n");
            Files.writeString(tmp.resolve("b.sql"), Files.readAllLines(dir.resolve("sql2.sql")).get(line) + "\n");
            Path res = tmp.resolve("result.txt");
            ProcessBuilder pb = new ProcessBuilder("java",
                    "-Djava.library.path=" + home.resolve("lib"), "-jar", jar().toString(),
                    "-sql1=" + tmp.resolve("a.sql"), "-sql2=" + tmp.resolve("b.sql"),
                    "-schema=" + schemaOf(dir, line).toAbsolutePath(), "-output=" + res)
                    .directory(home.toFile());
            pb.environment().put("LD_LIBRARY_PATH", home.resolve("lib").toString());
            if (!runWithLimit(pb, tmp, seconds)) return null;
            return Files.exists(res) && Files.size(res) > 0 ? Files.readAllLines(res).get(0).trim() : "ERROR";
        }

        /** The schema of a pair: schemas/<benchmark>_NNN.sql if the benchmark has one schema per pair, else schema.sql. */
        static Path schemaOf(Path dir, int line) {
            Path own = dir.resolve(String.format("schemas/%s_%03d.sql", dir.getFileName(), line));
            return Files.exists(own) ? own : dir.resolve("schema.sql");
        }

        Path jar() throws IOException {
            Path libs = home.resolve("build/libs");
            if (!Files.isDirectory(libs)) throw new IllegalStateException("SQLSolver is not built: run  bash setup/sqlsolver.sh");
            try (var f = Files.list(libs)) {
                return f.filter(p -> p.toString().endsWith(".jar")).findFirst()
                        .orElseThrow(() -> new IllegalStateException("No SQLSolver jar: run  bash setup/sqlsolver.sh"));
            }
        }
    }

    // ---------------------------------------------------------------- SPES
    /**
     * SPES: its driver (SimpleQueryTests.SimpleAnalysis) reads testData/calcite_tests.json from the
     * current folder, so each pair runs from a folder holding only that pair
     * (benchmarks-spes/calcite232/calcite232_NNN.json). SPES hard-codes the Calcite schema, so it
     * runs on calcite232 only.
     */
    static class Spes implements Verifier {
        final Path home = TOOLS.resolve("spes");
        final Path z3 = TOOLS.resolve("z3-4.6.0/bin");
        public String name() { return "spes"; }

        public Map<String, List<Path[]>> benchmarks() throws IOException {
            Map<String, List<Path[]>> out = new LinkedHashMap<>();
            List<Path[]> pairs = new ArrayList<>();
            try (var f = Files.list(Paths.get("benchmarks-spes", "calcite232"))) {
                f.sorted().forEach(p -> pairs.add(new Path[]{p.toAbsolutePath()}));
            }
            out.put("calcite232", pairs);
            return out;
        }

        public String run(Path[] pair, Path tmp, int seconds) throws Exception {
            Path cpFile = home.resolve("classpath.txt");
            if (!Files.exists(cpFile)) throw new IllegalStateException("SPES is not built: run  bash setup/spes.sh");
            String cp = home.resolve("target/test-classes") + ":" + home.resolve("target/classes") + ":"
                    + Files.readString(cpFile).trim();
            Files.createDirectories(tmp.resolve("testData"));
            Files.copy(pair[0], tmp.resolve("testData/calcite_tests.json"));
            ProcessBuilder pb = new ProcessBuilder(java11(), "-Djava.library.path=" + z3, "-cp", cp,
                    "SimpleQueryTests.SimpleAnalysis").directory(tmp.toFile());
            pb.environment().put("LD_LIBRARY_PATH", z3.toString());
            if (!runWithLimit(pb, tmp, seconds)) return null;
            if (nonEmpty(tmp.resolve("calciteProve.txt"))) return "EQ";
            if (nonEmpty(tmp.resolve("cannotProve.txt"))) return "UNKNOWN";
            return "ERROR";   // compile failure, internal error, or a pair SPES skips (EXISTS, IN, CAST, ...)
        }

        /** SPES targets Java 8; Calcite 1.19 runs safest on Java 11, which the codespace installs next to 17. */
        static String java11() {
            Path sdk = Paths.get("/usr/local/sdkman/candidates/java");
            if (Files.isDirectory(sdk)) {
                try (var f = Files.list(sdk)) {
                    Optional<Path> j = f.filter(p -> p.getFileName().toString().startsWith("11")).findFirst();
                    if (j.isPresent()) return j.get().resolve("bin/java").toString();
                } catch (IOException ignored) { }
            }
            return "java";
        }
    }

    // ---------------------------------------------------------------- VeriEQL
    /**
     * VeriEQL (bounded verification): one line of benchmarks-verieql/<benchmark>.jsonlines per pair.
     * It checks bounds 1..MAX_BOUND and stops at the first counterexample. Its own timeout applies to
     * each bound; our per-pair limit applies to the whole run, as for the other verifiers.
     * EQ means "equivalent up to the bound", not a proof.
     */
    static class VeriEQL implements Verifier {
        static final int MAX_BOUND = 5;
        final Path home = TOOLS.resolve("VeriEQL");
        final Path python = TOOLS.resolve("verieql-venv/bin/python");
        public String name() { return "verieql"; }

        public Map<String, List<Path[]>> benchmarks() throws IOException {
            Map<String, List<Path[]>> out = new LinkedHashMap<>();
            try (var f = Files.list(Paths.get("benchmarks-verieql"))) {
                for (Path p : f.filter(x -> x.toString().endsWith(".jsonlines")).sorted().toList()) {
                    String name = p.getFileName().toString().replace(".jsonlines", "");
                    List<Path[]> pairs = new ArrayList<>();
                    int n = Files.readAllLines(p).size();
                    for (int i = 0; i < n; i++) pairs.add(new Path[]{p.toAbsolutePath(), Paths.get(Integer.toString(i))});
                    out.put(name, pairs);
                }
            }
            // the shared benchmark first, as for the other verifiers
            Map<String, List<Path[]>> ordered = new LinkedHashMap<>();
            for (String b : SHARED) if (out.containsKey(b)) ordered.put(b, out.remove(b));
            ordered.putAll(out);
            return ordered;
        }

        public String run(Path[] pair, Path tmp, int seconds) throws Exception {
            if (!Files.exists(python)) throw new IllegalStateException("VeriEQL is not set up: run  bash setup/verieql.sh");
            String line = Files.readAllLines(pair[0]).get(Integer.parseInt(pair[1].toString()));
            Files.writeString(tmp.resolve("pair.jsonlines"), line + "\n");
            Path res = tmp.resolve("result.out");
            ProcessBuilder pb = new ProcessBuilder(python.toString(), "-m", "parallel.cli_within_bound",
                    "-f", tmp.resolve("pair.jsonlines").toString(), "-s", "" + MAX_BOUND, "-t", "" + seconds,
                    "-c", "1", "-o", res.toString()).directory(home.toFile());
            if (!runWithLimit(pb, tmp, seconds)) return null;
            if (!nonEmpty(res)) return "ERROR";
            // the result line holds e.g. "states":["EQU","EQU","NEQ"]: one state per bound
            String json = Files.readString(res);
            int a = json.indexOf("\"states\":[");
            if (a < 0) return "ERROR";
            String arr = json.substring(a + 10, json.indexOf(']', a));
            List<String> states = new ArrayList<>();
            for (String x : arr.split(",")) if (!x.isBlank()) states.add(x.replace("\"", "").trim());
            if (states.isEmpty()) return "ERROR";
            if (states.contains("NEQ")) return "NEQ";                   // a counterexample was found
            String last = states.get(states.size() - 1);
            return switch (last) {
                case "EQU" -> "EQ";                                      // equivalent up to the bound
                case "TMO", "OOM" -> "TIMEOUT";
                case "UNK" -> "UNKNOWN";
                default -> {                                             // SYN, NIE, NSE, OTE: unsupported
                    Files.writeString(tmp.resolve("log.txt"), "\nVeriEQL state " + last + ": unsupported " + json, StandardOpenOption.APPEND);
                    yield "ERROR";
                }
            };
        }
    }

    // ---------------------------------------------------------------- testing
    /**
     * Testing baseline (testing/difftest.py): runs both queries on random databases (at most 4 rows per
     * table) that satisfy the integrity constraints, on DuckDB, within a budget of 10 seconds per pair.
     * Uses the same input files as VeriEQL. NEQ comes with a counterexample; EQ only means that no
     * difference was found.
     */
    static class Testing implements Verifier {
        static final int BUDGET = 10, MAX_ROWS = 4, TRIALS = 500;
        final Path python = TOOLS.resolve("testing-venv/bin/python");
        public String name() { return "testing"; }

        public Map<String, List<Path[]>> benchmarks() throws IOException { return new VeriEQL().benchmarks(); }

        /** The SQL dialect the pairs were written in, so that testing/normalize.py can rewrite them for DuckDB. */
        static String dialect(Path file) {
            String f = file.getFileName().toString();
            return f.contains("calcite") ? "calcite" : f.contains("spark") ? "spark" : "";
        }

        public String run(Path[] pair, Path tmp, int seconds) throws Exception {
            if (!Files.exists(python)) throw new IllegalStateException("Testing is not set up: run  bash setup/testing.sh");
            String line = Files.readAllLines(pair[0]).get(Integer.parseInt(pair[1].toString()));
            Files.writeString(tmp.resolve("pair.jsonlines"), line + "\n");
            Path res = tmp.resolve("result.out");
            int budget = Math.max(1, Math.min(BUDGET, seconds - 1));
            ProcessBuilder pb = new ProcessBuilder(python.toString(), "-I", Paths.get("testing/difftest.py").toAbsolutePath().toString(),
                    "-f", tmp.resolve("pair.jsonlines").toString(), "-o", res.toString(),
                    "--budget", "" + budget, "--trials", "" + TRIALS, "--max-rows", "" + MAX_ROWS,
                    "--dialect", dialect(pair[0]));
            if (!runWithLimit(pb, tmp, seconds)) return null;
            if (!nonEmpty(res)) return "ERROR";
            String json = Files.readString(res);
            if (json.contains("\"state\": \"NEQ\"")) return "NEQ";            // a confirmed counterexample
            if (json.contains("\"state\": \"NO_DIFF\"")) return "EQ";         // no difference found
            Files.writeString(tmp.resolve("log.txt"), "\n" + json, StandardOpenOption.APPEND);   // its reason, e.g. a DuckDB error
            return "ERROR";                                                   // DuckDB or the constraints not supported
        }
    }

    // ---------------------------------------------------------------- QED
    /**
     * QED: its parser turns a .sql file (schema + two queries) into JSON, and its prover checks the
     * JSON with Z3 and cvc5. On the shared benchmark the time of a pair includes parsing, and both
     * steps share one limit. QED's own suite (444 Calcite pairs) ships already parsed, as JSON.
     * QED's parser does not support foreign keys, so they are left out of its schema (fewer
     * constraints can only make it prove fewer pairs).
     */
    static class QED implements Verifier {
        final Path prover = TOOLS.resolve("qed-prover/target/release/qed-prover");
        final Path solvers = TOOLS.resolve("qed-solvers/bin");
        public String name() { return "qed"; }

        public Map<String, List<Path[]>> benchmarks() throws IOException {
            Map<String, List<Path[]>> out = new LinkedHashMap<>();
            for (String b : SHARED) {
                Path shared = Paths.get("benchmarks-qed", b);
                if (Files.isDirectory(shared)) out.put(b, files(shared, ".sql"));
            }
            Path own = TOOLS.resolve("qed-prover/tests/calcite");
            if (Files.isDirectory(own)) out.put("native_calcite444", files(own, ".json"));
            return out;
        }

        static List<Path[]> files(Path dir, String ext) throws IOException {
            try (var f = Files.list(dir)) {
                return f.filter(p -> p.toString().endsWith(ext)).sorted().map(p -> new Path[]{p.toAbsolutePath()}).toList();
            }
        }

        public String run(Path[] pair, Path tmp, int seconds) throws Exception {
            if (!Files.exists(prover)) throw new IllegalStateException("QED is not built: run  bash setup/qed.sh");
            long start = System.nanoTime();
            Path json = tmp.resolve("pair.json");
            if (pair[0].toString().endsWith(".sql")) {
                Files.copy(pair[0], tmp.resolve("pair.sql"));
                ProcessBuilder parse = new ProcessBuilder(java21(), "--enable-preview",
                        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED", "-jar", parserJar().toString(), "pair.sql")
                        .directory(tmp.toFile());
                if (!runWithLimit(parse, tmp, seconds)) return null;
                Files.move(tmp.resolve("log.txt"), tmp.resolve("parse-log.txt"));
                if (!Files.exists(json)) { Files.copy(tmp.resolve("parse-log.txt"), tmp.resolve("log.txt")); return "ERROR"; }  // parser rejected the pair
            } else {
                Files.copy(pair[0], json);
            }
            int left = (int) Math.max(1, Math.ceil(seconds - (System.nanoTime() - start) / 1e9));
            ProcessBuilder prove = new ProcessBuilder(prover.toString(), json.toString()).directory(tmp.toFile());
            prove.environment().put("QED_SMT_TIMEOUT", "10000");   // QED's default: 10 s per solver call
            prove.environment().put("PATH", solvers + ":" + System.getenv("PATH"));
            if (!runWithLimit(prove, tmp, left)) return null;
            String log = Files.readString(tmp.resolve("log.txt"));
            if (log.contains("Equivalence is provable")) return "EQ";
            if (log.contains("Equivalence is not provable")) return "UNKNOWN";
            return "ERROR";
        }

        Path parserJar() throws IOException {
            Path target = TOOLS.resolve("qed-parser/target");
            if (Files.isDirectory(target)) {
                try (var f = Files.list(target)) {
                    Optional<Path> j = f.filter(p -> p.toString().endsWith("jar-with-dependencies.jar")).findFirst();
                    if (j.isPresent()) return j.get();
                }
            }
            throw new IllegalStateException("QED's parser is not built: run  bash setup/qed.sh");
        }

        static String java21() {
            Path j = Paths.get("/usr/lib/jvm/java-21-openjdk-amd64/bin/java");
            return Files.exists(j) ? j.toString() : "java";
        }
    }

    static final List<Verifier> VERIFIERS = List.of(new SQLSolver(), new QED(), new Spes(), new VeriEQL(), new Testing());

    // ---------------------------------------------------------------- running
    public static void main(String[] args) throws Exception {
        List<String> a = new ArrayList<>(List.of(args));
        double hours = 0;                                     // 0 = no limit
        int h = a.indexOf("--hours");
        if (h >= 0) { hours = Double.parseDouble(a.get(h + 1)); a.remove(h + 1); a.remove(h); }
        if (a.isEmpty()) { System.out.println("Usage: java Evaluate.java <sqlsolver|qed|spes|verieql|testing|all|compare> [seconds] [run] [first N] [--hours H]"); return; }
        if (a.get(0).equals("compare")) { Compare.run(); return; }
        if (a.get(0).equals("retry")) {        // java Evaluate.java retry <verifier> [seconds] [run]
            int sec = a.size() > 2 ? Integer.parseInt(a.get(2)) : 60, r = a.size() > 3 ? Integer.parseInt(a.get(3)) : 1;
            for (Verifier v : VERIFIERS) if (v.name().equals(a.get(1))) retryErrors(v, r, sec);
            return;
        }
        int seconds = a.size() > 1 ? Integer.parseInt(a.get(1)) : 60;
        int run = a.size() > 2 ? Integer.parseInt(a.get(2)) : 1;
        int limit = a.size() > 3 ? Integer.parseInt(a.get(3)) : 0;
        deadline = hours > 0 ? System.nanoTime() + (long) (hours * 3600e9) : Long.MAX_VALUE;
        Files.createDirectories(RESULTS);
        System.out.printf("Run %d: limit %d s per pair, shared benchmarks %s%s%s%s%n", run, seconds, SHARED,
                run == 1 ? " and each verifier's own suites" : " only",
                limit > 0 ? ", first " + limit + " pairs only" : "",
                hours > 0 ? ", stopping after " + hours + " h" : "");
        for (Verifier v : VERIFIERS) {
            if (!a.get(0).equals("all") && !a.get(0).equals(v.name())) continue;
            for (var e : v.benchmarks().entrySet()) {
                if (run > 1 && !SHARED.contains(e.getKey())) continue;   // own suites: run 1 only
                if (!runBenchmark(v, e.getKey(), e.getValue(), run, seconds, limit)) {
                    System.out.printf("%nStopped after %s h. Repeat the same command to continue.%n", hours);
                    return;
                }
            }
        }
        System.out.println("\nDone. Results are in the results/ folder.");
    }

    static long deadline = Long.MAX_VALUE;

    /** Runs one benchmark; returns false if it stopped at the hour limit (the finished pairs are kept). */
    static boolean runBenchmark(Verifier v, String bench, List<Path[]> pairs, int rep, int seconds, int limit) throws Exception {
        int n = limit > 0 ? Math.min(limit, pairs.size()) : pairs.size();
        Path out = RESULTS.resolve(v.name() + "_" + bench + "_rep" + rep + ".tsv");
        Path partial = RESULTS.resolve(v.name() + "_" + bench + "_rep" + rep + ".partial");
        if (Files.exists(out)) { System.out.printf("%s %s run %d: already done (%s)%n", v.name(), bench, rep, out); return true; }
        String[] rows = new String[n];
        Map<String, Integer> counts = new TreeMap<>();
        Map<String, Integer> reasons = new HashMap<>();          // why pairs ended in ERROR, shown on screen at the end
        int done = 0;
        if (Files.exists(partial)) {                             // continue an interrupted run
            for (String line : Files.readAllLines(partial)) {
                String[] f = line.split("\t");
                if (f.length < 4) continue;                      // a line cut off when the codespace stopped
                int i = Integer.parseInt(f[0]);
                if (i >= n || rows[i] != null) continue;
                rows[i] = f[1] + "\t" + f[2] + "\t" + f[3] + "\n";
                counts.merge(f[2], 1, Integer::sum);
                done++;
            }
            System.out.printf("%s %s run %d: continuing, %d/%d pairs already done%n", v.name(), bench, rep, done, n);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) order.add(i);
        Collections.shuffle(order, new Random(rep));          // a different, reproducible order per run
        for (int i : order) {
            if (rows[i] != null) continue;
            if (System.nanoTime() > deadline) return false;
            Path tmp = Files.createTempDirectory("qev");
            long start = System.nanoTime();
            String verdict = v.run(pairs.get(i), tmp, seconds);
            double elapsed = (System.nanoTime() - start) / 1e9;
            if (verdict == null) verdict = "LIMIT";
            if (verdict.equals("ERROR") && Files.exists(tmp.resolve("log.txt"))) {   // keep the log, to see why
                Files.createDirectories(RESULTS.resolve("logs"));
                Files.copy(tmp.resolve("log.txt"), RESULTS.resolve(String.format("logs/%s_%s_%03d.txt", v.name(), bench, i)),
                        StandardCopyOption.REPLACE_EXISTING);
                reasons.merge(errorReason(tmp.resolve("log.txt")), 1, Integer::sum);
            }
            deleteFolder(tmp);
            rows[i] = String.format(Locale.ROOT, "%s_%03d\t%s\t%.3f%n", bench, i, verdict, elapsed);
            Files.writeString(partial, i + "\t" + rows[i], StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            counts.merge(verdict, 1, Integer::sum);
            System.out.printf("\r%s %s run %d: %d/%d %s   ", v.name(), bench, rep, ++done, n, counts);
        }
        StringBuilder tsv = new StringBuilder("id\tverdict\tseconds\n");
        for (String r : rows) tsv.append(r);            // written in ID order
        Files.writeString(out, tsv.toString());
        Files.deleteIfExists(partial);
        System.out.printf("%n  -> %s%n", out);
        if (!reasons.isEmpty()) {
            System.out.println("  Why pairs ended in ERROR (most common first; full logs in results/logs/):");
            reasons.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(3)
                    .forEach(e -> System.out.printf("    %3d x  %s%n", e.getValue(), e.getKey()));
        }
        return true;
    }

    /** The most telling line of an error log: the first line that names an error or exception. */
    /**
     * Reruns only the pairs that ended in ERROR in one run of one verifier, and updates that run's results
     * in place. Used after a fix that can only affect such pairs (for example, testing/normalize.py),
     * so that the pairs that already had a verdict keep it, and their time, without being run again.
     */
    static void retryErrors(Verifier v, int rep, int seconds) throws Exception {
        for (var e : v.benchmarks().entrySet()) {
            Path out = RESULTS.resolve(v.name() + "_" + e.getKey() + "_rep" + rep + ".tsv");
            if (!Files.exists(out)) continue;
            List<String> lines = new ArrayList<>(Files.readAllLines(out));
            Map<String, Integer> before = new TreeMap<>(), after = new TreeMap<>();
            int retried = 0;
            for (int row = 1; row < lines.size(); row++) {
                String[] f = lines.get(row).split("\t");
                before.merge(f[1], 1, Integer::sum);
                if (f[1].equals("ERROR")) {
                    int i = Integer.parseInt(f[0].substring(f[0].lastIndexOf('_') + 1));
                    Path tmp = Files.createTempDirectory("qev");
                    long start = System.nanoTime();
                    String verdict = v.run(e.getValue().get(i), tmp, seconds);
                    double elapsed = (System.nanoTime() - start) / 1e9;
                    if (verdict == null) verdict = "LIMIT";
                    if (verdict.equals("ERROR") && Files.exists(tmp.resolve("log.txt"))) {
                        Files.createDirectories(RESULTS.resolve("logs"));
                        Files.copy(tmp.resolve("log.txt"), RESULTS.resolve(String.format("logs/%s_%s_%03d.txt", v.name(), e.getKey(), i)),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                    deleteFolder(tmp);
                    lines.set(row, String.format(Locale.ROOT, "%s\t%s\t%.3f", f[0], verdict, elapsed));
                    f[1] = verdict;
                    System.out.printf("\r%s %s run %d: retried %d   ", v.name(), e.getKey(), rep, ++retried);
                }
                after.merge(f[1], 1, Integer::sum);
            }
            Files.write(out, lines);
            System.out.printf("%n%s %s run %d: before %s, after %s%n", v.name(), e.getKey(), rep, before, after);
        }
    }

    static String errorReason(Path log) throws IOException {
        String fallback = "(no message)";
        List<String> lines = Files.readAllLines(log);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i), l = line.strip();
            // QED's parser prints "In statement:", the statement (indented), then the actual error: report that
            if (l.endsWith("In statement:")) {
                int j = i + 1;
                while (j < lines.size() && (lines.get(j).startsWith("\t") || lines.get(j).isBlank())) j++;
                if (j < lines.size()) { String e = lines.get(j).strip(); return "QED parser: " + (e.length() > 150 ? e.substring(0, 150) + "..." : e); }
            }
            if (l.startsWith("Warning: Skipping problematic statement")) return "QED parser skipped a CREATE TABLE statement";
            if (l.isEmpty() || l.startsWith("at ") || l.startsWith("WARNING") || l.startsWith("SLF4J") || l.startsWith("...")) continue;
            if (l.matches("(?i).*(exception|error|fail|unsupported|not supported|cannot|unable|panicked).*"))
                return l.length() > 160 ? l.substring(0, 160) + "..." : l;
            fallback = l.length() > 160 ? l.substring(0, 160) + "..." : l;
        }
        return fallback;
    }

    /** Starts the process, waits up to the limit, kills it and its children if needed. False = limit hit. */
    static boolean runWithLimit(ProcessBuilder pb, Path tmp, int seconds) throws Exception {
        pb.redirectErrorStream(true).redirectOutput(tmp.resolve("log.txt").toFile());
        Process p = pb.start();
        if (p.waitFor(seconds, TimeUnit.SECONDS)) return true;
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        p.waitFor();
        return false;
    }

    static boolean nonEmpty(Path f) throws IOException { return Files.exists(f) && Files.size(f) > 0; }

    static List<Path> sortedDirs(Path root) throws IOException {
        try (var f = Files.list(root)) { return f.filter(Files::isDirectory).sorted().toList(); }
    }

    static void deleteFolder(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) { walk.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete()); }
    }

    // ---------------------------------------------------------------- comparison
    /**
     * Combines the repetitions of calcite232: verdicts from repetition 1, the time of a pair is its
     * median over the repetitions. Writes
     *   results/summary_shared.csv   per verifier: verdict counts, median time of answered pairs,
     *                                total time, verdict changes between repetitions, run-to-run spread
     *   results/summary_native.csv   each verifier's own benchmarks (one run)
     *   results/eval_<benchmark>_{verdicts,features,time}.tex  one chart each, for the paper (pgfplots):
     *                                the verdicts of each verifier; the share of pairs each verifier answers
     *                                definitely, by SQL feature; the time per answered pair (log scale)
     *   results/eval_legend_{verdicts,verifiers}.tex  the legends, shared by the three benchmarks
     *   results/eval_charts_<benchmark>_preview.svg  the charts as an image, to look at in the codespace
     */
    static class Compare {
        /**
         * One color per verifier, the same in every chart, following the paper's taxonomy: proof-based
         * verifiers in shades of teal, search-based ones in shades of violet.
         */
        static final Map<String, String> HEX = Map.of("sqlsolver", "005F5F", "qed", "2A9D9D", "spes", "8ACFCB",
                "verieql", "5B2A86", "testing", "B48FD3");
        /** Proof-based verifiers first, then search-based ones (the order of the taxonomy). */
        static final List<String> ORDER = List.of("sqlsolver", "qed", "spes", "verieql", "testing");
        /** Verifiers whose EQ is a proof; for the others EQ means "equivalent up to the bound" or "no difference found". */
        static final Set<String> PROVERS = Set.of("sqlsolver", "qed", "spes");
        static final String[] VERDICTS = {"Proved", "No counterexample found", "Refuted", "Unknown", "Timeout", "Unsupported"};
        /** Definite answers in color (proved dark blue, no counterexample light blue, refuted red), no answer in greys. */
        static final String[] VERDICT_HEX = {"1F4E79", "9DC3E6", "C0504D", "6E6E6E", "A6A6A6", "DCDCDC"};
        /** SQL features used to group the pairs; a pair belongs to every feature it contains, or to SPJ if none. */
        static final String[] FEATURES = {"SPJ", "Aggregation", "Outer join", "Subquery", "Set operation"};
        /** The same names, wrapped for the narrow axes of the paper's figure. */
        static final String[] FEATURES_TEX = {"SPJ", "Agg.", "Outer", "Subq.", "Set"};
        /** Names of the shared benchmarks in the paper. */
        static final Map<String, String> BENCH_TEX = Map.of("calcite232", "Calcite (232 pairs)", "spark127", "Spark SQL (127 pairs)", "literature64", "Literature (64 pairs)");
        static final java.util.regex.Pattern[] FEATURE_RE = {
                null,
                java.util.regex.Pattern.compile("\\bGROUP BY\\b|\\b(SUM|COUNT|AVG|MIN|MAX)\\s*\\("),
                java.util.regex.Pattern.compile("\\b(LEFT|RIGHT|FULL)\\s+(OUTER\\s+)?JOIN\\b"),
                java.util.regex.Pattern.compile("\\bEXISTS\\s*\\(|\\bIN\\s*\\(\\s*SELECT|[=<>]\\s*\\(\\s*SELECT"),
                java.util.regex.Pattern.compile("\\b(UNION|INTERSECT|EXCEPT)\\b")};
        static final Map<String, String> LABEL = Map.of(
                "sqlsolver", "SQLSolver", "spes", "SPES", "qed", "QED", "verieql", "VeriEQL", "testing", "Testing (DuckDB)");

        static void run() throws Exception {
            Map<String, TreeMap<String, TreeMap<Integer, List<String[]>>>> shared = new LinkedHashMap<>();   // benchmark -> tool -> rep -> rows
            for (String b : SHARED) shared.put(b, new TreeMap<>());
            Map<String, List<String[]>> nativeFirst = new HashMap<>();   // "tool/benchmark" -> rows of repetition 1
            List<String> nativeRows = new ArrayList<>();
            try (var f = Files.list(RESULTS)) {
                for (Path p : f.sorted().toList()) {
                    String n = p.getFileName().toString();
                    if (!n.endsWith(".tsv") || !n.contains("_rep")) continue;
                    String tool = n.substring(0, n.indexOf('_'));
                    String bench = n.substring(n.indexOf('_') + 1, n.lastIndexOf("_rep"));
                    int rep = Integer.parseInt(n.substring(n.lastIndexOf("_rep") + 4, n.length() - 4));
                    List<String[]> rows = Files.readAllLines(p).stream().skip(1).filter(x -> !x.isBlank())
                            .map(x -> x.split("\t")).toList();
                    if (SHARED.contains(bench)) shared.get(bench).computeIfAbsent(tool, k -> new TreeMap<>()).put(rep, rows);
                    else if (rep == 1) { nativeRows.add(tool + "," + bench + "," + counts(rows)); nativeFirst.put(tool + "/" + bench, rows); }
                }
            }
            boolean any = false;
            for (var e : shared.entrySet()) if (!e.getValue().isEmpty()) { any = true; analyze(e.getKey(), e.getValue()); }
            if (!any) System.out.println("No results for the shared benchmarks yet.");
            Files.writeString(RESULTS.resolve("summary_native.csv"),
                    "verifier,benchmark,EQ,NEQ,UNKNOWN,TIMEOUT,ERROR\n" + String.join("\n", nativeRows) + "\n");
            System.out.println("Each verifier's own benchmarks:\n" + Files.readString(RESULTS.resolve("summary_native.csv")));
            conversionCheck(shared.get("calcite232"), nativeFirst);
            System.out.println("Charts for the paper: results/eval_<benchmark>_{verdicts,features,time}.tex and results/eval_legend_*.tex  (needs \\usepackage{pgfplots} and \\usepgfplotslibrary{statistics})");
            System.out.println("Previews to look at now: results/eval_charts_<benchmark>_preview.svg  (click them in the file list)");
        }

        /** Summary, conflicts and charts for one shared benchmark. */
        static void analyze(String bench, TreeMap<String, TreeMap<Integer, List<String[]>>> byTool) throws Exception {
            StringBuilder csv = new StringBuilder("verifier,reps,EQ,NEQ,UNKNOWN,TIMEOUT,ERROR,median_s_answered,total_s,verdict_changes,median_spread_pct,max_spread_pct\n");
            StringBuilder latex = new StringBuilder();
            Map<String, List<String>> firstVerdicts = new HashMap<>();
            Map<String, List<Double>> medianTimes = new HashMap<>();   // tool -> median time of each pair over the repetitions
            for (var e : byTool.entrySet()) {
                String tool = e.getKey();
                List<List<String[]>> reps = new ArrayList<>(e.getValue().values());
                List<String[]> first = reps.get(0);
                Map<String, Integer> c = new HashMap<>();
                List<Double> answered = new ArrayList<>(), spreads = new ArrayList<>();
                double total = 0; int changes = 0;
                List<Double> pairTimes = new ArrayList<>();
                for (int i = 0; i < first.size(); i++) {
                    String verdict = norm(first.get(i)[1]);
                    List<Double> times = new ArrayList<>();
                    Set<String> verdicts = new HashSet<>();
                    for (List<String[]> r : reps) {
                        if (i < r.size()) { times.add(Double.parseDouble(r.get(i)[2])); verdicts.add(norm(r.get(i)[1])); }
                    }
                    double med = median(times);
                    pairTimes.add(med);
                    total += med;
                    c.merge(verdict, 1, Integer::sum);
                    if (verdicts.size() > 1) changes++;
                    if (verdict.equals("EQ") || verdict.equals("NEQ")) {
                        answered.add(med);
                        if (times.size() > 1 && med > 0) spreads.add((Collections.max(times) - Collections.min(times)) / med * 100);
                    }
                }
                firstVerdicts.put(tool, first.stream().map(r -> norm(r[1])).toList());
                medianTimes.put(tool, pairTimes);
                String medA = answered.isEmpty() ? "" : String.format(Locale.ROOT, "%.2f", median(answered));
                csv.append(String.join(",", tool, "" + reps.size(), "" + c.getOrDefault("EQ", 0), "" + c.getOrDefault("NEQ", 0),
                        "" + c.getOrDefault("UNKNOWN", 0), "" + c.getOrDefault("TIMEOUT", 0), "" + c.getOrDefault("ERROR", 0),
                        medA, String.format(Locale.ROOT, "%.1f", total), "" + changes,
                        spreads.isEmpty() ? "" : String.format(Locale.ROOT, "%.1f", median(spreads)),
                        spreads.isEmpty() ? "" : String.format(Locale.ROOT, "%.1f", Collections.max(spreads)))).append('\n');
                latex.append(String.format("%s & %d & %d & %d & %d & %d & %s \\\\%n", LABEL.getOrDefault(tool, tool),
                        c.getOrDefault("EQ", 0), c.getOrDefault("NEQ", 0), c.getOrDefault("UNKNOWN", 0),
                        c.getOrDefault("TIMEOUT", 0), c.getOrDefault("ERROR", 0), medA.isEmpty() ? "--" : medA));
            }
            Files.writeString(RESULTS.resolve("summary_" + bench + ".csv"), csv);
            int conflicts = writeConflicts(bench, firstVerdicts);
            Chart chart = new Chart(bench, firstVerdicts, medianTimes);
            Files.writeString(RESULTS.resolve("eval_" + bench + "_verdicts.tex"), chart.latexVerdicts());
            Files.writeString(RESULTS.resolve("eval_" + bench + "_features.tex"), chart.latexFeatures());
            Files.writeString(RESULTS.resolve("eval_" + bench + "_time.tex"), chart.latexTime());
            Files.writeString(RESULTS.resolve("eval_legend_verdicts.tex"), Chart.legendVerdicts());
            Files.writeString(RESULTS.resolve("eval_legend_verifiers.tex"), Chart.legendVerifiers());
            Files.writeString(RESULTS.resolve("eval_charts_" + bench + "_preview.svg"), chart.svg());
            System.out.println("=== Shared benchmark " + bench + ":\n" + csv);
            System.out.println("% LaTeX rows: Verifier & EQ & NEQ & Unknown & Timeout & Error & median s\n" + latex);
            System.out.println(conflicts + " pair(s) where one verifier proved equivalence and another reported non-equivalence:"
                    + " results/conflicts_" + bench + ".csv (check each one by hand)\n");
        }

        /**
         * Fairness check of our format conversions: where a pair of the shared Calcite benchmark is also in a
         * verifier's own suite, compare the verifier's verdicts on the two versions. A pair it proves in its own
         * version but not in ours may be our conversion's fault, not the verifier's; such pairs are listed in
         * results/conversion_check.csv to be inspected before reporting. SQLSolver's own Calcite suite holds the
         * same 232 pairs in the same order (rewritten by its authors); QED's own suite is matched by Calcite test name.
         */
        static void conversionCheck(Map<String, TreeMap<Integer, List<String[]>>> calcite, Map<String, List<String[]>> nativeFirst) throws IOException {
            if (calcite == null) return;
            List<String> names = Files.readAllLines(Paths.get("benchmarks", "calcite232", "names.txt"));
            StringBuilder csv = new StringBuilder("verifier,shared_id,calcite_test,verdict_on_ours,verdict_on_own\n");
            StringBuilder screen = new StringBuilder();
            // SQLSolver: same order
            if (calcite.containsKey("sqlsolver") && nativeFirst.containsKey("sqlsolver/native_calcite")) {
                List<String[]> ours = calcite.get("sqlsolver").firstEntry().getValue(), own = nativeFirst.get("sqlsolver/native_calcite");
                screen.append(compareVersions("sqlsolver", ours, i -> i < own.size() ? norm(own.get(i)[1]) : null, names, csv));
            }
            // QED: by Calcite test name
            Path qedOwn = TOOLS.resolve("qed-prover/tests/calcite");
            if (calcite.containsKey("qed") && nativeFirst.containsKey("qed/native_calcite444") && Files.isDirectory(qedOwn)) {
                List<String> files;
                try (var f = Files.list(qedOwn)) { files = f.map(p -> p.getFileName().toString()).filter(x -> x.endsWith(".json")).sorted().toList(); }
                List<String[]> own = nativeFirst.get("qed/native_calcite444");
                Map<String, String> byName = new HashMap<>();
                for (int i = 0; i < Math.min(files.size(), own.size()); i++) byName.put(files.get(i).replace(".json", ""), norm(own.get(i)[1]));
                List<String[]> ours = calcite.get("qed").firstEntry().getValue();
                screen.append(compareVersions("qed", ours, i -> i < names.size() ? byName.get(names.get(i)) : null, names, csv));
            }
            Files.writeString(RESULTS.resolve("conversion_check.csv"), csv);
            if (screen.length() > 0) System.out.println("Conversion check (calcite232 vs the verifier's own version of the same pairs):\n" + screen
                    + "  Pairs proved only in the own version: results/conversion_check.csv (inspect them before reporting)\n");
        }

        static String compareVersions(String tool, List<String[]> ours, java.util.function.IntFunction<String> ownVerdict,
                                      List<String> names, StringBuilder csv) {
            int both = 0, same = 0, onlyOwn = 0;
            for (int i = 0; i < ours.size(); i++) {
                String own = ownVerdict.apply(i);
                if (own == null) continue;
                both++;
                String o = norm(ours.get(i)[1]);
                if (o.equals(own)) same++;
                if (own.equals("EQ") && !o.equals("EQ")) {
                    onlyOwn++;
                    csv.append(String.join(",", tool, String.format("calcite232_%03d", i), i < names.size() ? names.get(i) : "", o, own)).append('\n');
                }
            }
            return String.format("  %-10s %d pairs in both versions: same verdict on %d; proved in its own version but not in ours: %d%n",
                    LABEL.getOrDefault(tool, tool), both, same, onlyOwn);
        }

        static String norm(String v) {
            return switch (v) { case "EQ", "NEQ", "UNKNOWN" -> v; case "TIMEOUT", "LIMIT" -> "TIMEOUT"; default -> "ERROR"; };
        }

        static String counts(List<String[]> rows) {
            Map<String, Integer> c = new HashMap<>();
            for (String[] r : rows) c.merge(norm(r[1]), 1, Integer::sum);
            return String.join(",", "" + c.getOrDefault("EQ", 0), "" + c.getOrDefault("NEQ", 0), "" + c.getOrDefault("UNKNOWN", 0),
                    "" + c.getOrDefault("TIMEOUT", 0), "" + c.getOrDefault("ERROR", 0));
        }

        static double median(List<Double> xs) { return quantile(xs, 0.5); }

        static double quantile(List<Double> xs, double q) {
            if (xs.isEmpty()) return 0;
            List<Double> s = new ArrayList<>(xs); Collections.sort(s);
            double pos = q * (s.size() - 1); int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
            return s.get(lo) + (s.get(hi) - s.get(lo)) * (pos - lo);
        }

        /**
         * Pairs of the shared benchmark on which verifiers contradict each other: one proved them
         * equivalent and another reported them non-equivalent. Each is a soundness issue, a difference
         * in assumed semantics or constraints, or a wrong benchmark label, and should be checked by hand.
         */
        static int writeConflicts(String bench, Map<String, List<String>> verdicts) throws IOException {
            Path dir = Paths.get("benchmarks", bench);
            List<String> q1 = Files.readAllLines(dir.resolve("sql1.sql")), q2 = Files.readAllLines(dir.resolve("sql2.sql"));
            List<String> tools = new ArrayList<>();
            for (String t : ORDER) if (verdicts.containsKey(t)) tools.add(t);
            StringBuilder csv = new StringBuilder("id," + String.join(",", tools) + ",query1,query2\n");
            int n = 0;
            for (int i = 0; i < q1.size(); i++) {
                boolean proved = false, refuted = false;
                for (String t : tools) {
                    List<String> v = verdicts.get(t);
                    if (i >= v.size()) continue;
                    if (PROVERS.contains(t) && v.get(i).equals("EQ")) proved = true;
                    if (v.get(i).equals("NEQ")) refuted = true;
                }
                if (!(proved && refuted)) continue;
                n++;
                csv.append(String.format("%s_%03d", bench, i));
                for (String t : tools) csv.append(',').append(i < verdicts.get(t).size() ? verdicts.get(t).get(i) : "");
                csv.append(",\"").append(q1.get(i).replace("\"", "\"\"")).append("\",\"").append(q2.get(i).replace("\"", "\"\"")).append("\"\n");
            }
            Files.writeString(RESULTS.resolve("conflicts_" + bench + ".csv"), csv);
            return n;
        }

        /** Which features a pair of the shared benchmark contains (from the text of both queries). */
        static List<Set<Integer>> features(String bench) throws IOException {
            Path dir = Paths.get("benchmarks", bench);
            List<String> q1 = Files.readAllLines(dir.resolve("sql1.sql")), q2 = Files.readAllLines(dir.resolve("sql2.sql"));
            List<Set<Integer>> out = new ArrayList<>();
            for (int i = 0; i < Math.min(q1.size(), q2.size()); i++) {
                String q = (q1.get(i) + " " + q2.get(i)).toUpperCase();
                Set<Integer> f = new TreeSet<>();
                for (int k = 1; k < FEATURES.length; k++) if (FEATURE_RE[k].matcher(q).find()) f.add(k);
                if (f.isEmpty()) f.add(0);
                out.add(f);
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- charts
    /** The data behind the two charts, drawn both as pgfplots (for the paper) and as SVG (to look at now). */
    static class Chart {
        final List<String> tools = new ArrayList<>();
        final Map<String, int[]> verdictCounts = new LinkedHashMap<>();   // tool -> count per VERDICTS entry
        final Map<String, double[]> featurePct = new LinkedHashMap<>();   // tool -> % definite answers per feature
        final int[] featureSize = new int[Compare.FEATURES.length];
        final Map<String, List<Double>> answeredTimes = new LinkedHashMap<>();   // tool -> times of all its answered pairs
        final Map<String, List<List<Double>>> featureTimes = new LinkedHashMap<>();  // tool -> per feature: times of the answered pairs
        int nPairs;

        final String bench;

        Chart(String bench, Map<String, List<String>> verdicts, Map<String, List<Double>> times) throws IOException {
            this.bench = bench;
            List<Set<Integer>> feats = Compare.features(bench);
            for (String t : Compare.ORDER) if (verdicts.containsKey(t)) tools.add(t);
            for (String t : verdicts.keySet()) if (!tools.contains(t)) tools.add(t);
            for (String t : tools) {
                List<String> v = verdicts.get(t);
                nPairs = Math.max(nPairs, v.size());
                int[] c = new int[Compare.VERDICTS.length];
                int[] answered = new int[Compare.FEATURES.length], seen = new int[Compare.FEATURES.length];
                for (int i = 0; i < v.size(); i++) {
                    String x = v.get(i);
                    boolean prover = Compare.PROVERS.contains(t);
                    int k = switch (x) {
                        case "EQ" -> prover ? 0 : 1;
                        case "NEQ" -> 2; case "UNKNOWN" -> 3; case "TIMEOUT" -> 4; default -> 5; };
                    c[k]++;
                    boolean definite = k == 0 || k == 2;
                    if (i < feats.size()) for (int f : feats.get(i)) { seen[f]++; if (definite) answered[f]++; }
                }
                verdictCounts.put(t, c);
                double[] pct = new double[Compare.FEATURES.length];
                for (int f = 0; f < pct.length; f++) pct[f] = seen[f] == 0 ? 0 : 100.0 * answered[f] / seen[f];
                featurePct.put(t, pct);
                // times of the pairs this verifier answered (EQ or NEQ), per feature
                List<List<Double>> ft = new ArrayList<>();
                for (int f = 0; f < Compare.FEATURES.length; f++) {
                    List<Double> xs = new ArrayList<>();
                    for (int i = 0; i < v.size() && i < feats.size(); i++)
                        if (feats.get(i).contains(f) && (v.get(i).equals("EQ") || v.get(i).equals("NEQ"))) xs.add(times.get(t).get(i));
                    ft.add(xs);
                }
                featureTimes.put(t, ft);
                List<Double> all = new ArrayList<>();
                for (int i = 0; i < v.size(); i++) if (v.get(i).equals("EQ") || v.get(i).equals("NEQ")) all.add(times.get(t).get(i));
                answeredTimes.put(t, all);
            }
            for (int i = 0; i < Math.min(nPairs, feats.size()); i++) for (int f : feats.get(i)) featureSize[f]++;
        }

        String label(String t) { return Compare.LABEL.getOrDefault(t, t); }

        /**
         * The time axis, fitted to the data: {log10 of the lower end, log10 of the upper end}, from a bit
         * below the fastest to a bit above the slowest answered pair; null if there are none.
         */
        double[] timeRange() {
            double lo = Double.MAX_VALUE, hi = 0;
            for (var xs : answeredTimes.values()) for (double x : xs) { lo = Math.min(lo, x); hi = Math.max(hi, x); }
            if (hi <= 0) return null;
            double a = Math.log10(Math.max(lo, 0.001) / 1.3), b = Math.log10(hi * 1.3);
            if (b - a < 0.6) { double m = (a + b) / 2; a = m - 0.3; b = m + 0.3; }   // at least a factor of 4
            return new double[]{a, b};
        }

        /** Tick values at 1, 2 and 5 times a power of ten that fall inside the range (log10 bounds). */
        static List<Double> timeTicks(double a, double b) {
            List<Double> ticks = new ArrayList<>();
            for (int e = (int) Math.floor(a) - 1; e <= (int) Math.ceil(b); e++)
                for (int m : b - a > 2 ? new int[]{1} : new int[]{1, 2, 5}) {   // over two decades: powers of ten only
                    double v = m * Math.pow(10, e);
                    if (Math.log10(v) >= a - 1e-9 && Math.log10(v) <= b + 1e-9) ticks.add(v);
                }
            return ticks;
        }

        static String tickLabel(double v) {
            if (v >= 1) return "" + (long) Math.round(v);
            String t = String.format(Locale.ROOT, "%.3f", v);
            return t.replaceAll("0+$", "").replaceAll("\\.$", "");
        }

        // ---------- pgfplots, for the paper: one file per chart, each sized to a third of the text width,
        // so that the paper can show the three shared benchmarks side by side. The legends are separate files.
        static final String STYLE = "  tick label style={font=\\scriptsize}, label style={font=\\scriptsize}, title style={font=\\footnotesize},\n";

        static String colors() {
            StringBuilder t = new StringBuilder("% Generated by: java Evaluate.java compare. Needs \\usepackage{pgfplots} and \\usepgfplotslibrary{statistics}.\n");
            for (String tool : Compare.ORDER) t.append("\\definecolor{qev-").append(tool).append("}{HTML}{").append(Compare.HEX.get(tool)).append("}\n");
            for (int k = 0; k < Compare.VERDICTS.length; k++) t.append("\\definecolor{qev-v").append(k).append("}{HTML}{").append(Compare.VERDICT_HEX[k]).append("}\n");
            return t.toString();
        }

        String title() { return Compare.BENCH_TEX.getOrDefault(bench, bench); }

        /** The verdicts: one horizontal stacked bar per verifier, first verifier on top. */
        String latexVerdicts() {
            StringBuilder t = new StringBuilder(colors()).append("\\begin{tikzpicture}\n");
            t.append("\\begin{axis}[xbar stacked, bar width=7pt, width=\\linewidth, height=3.6cm,\n");
            t.append("  xmin=0, xmax=" + nPairs + ", xlabel={Pairs}, ytick={");
            for (int i = 0; i < tools.size(); i++) t.append(i == 0 ? "" : ",").append(i + 1);
            t.append("}, yticklabels={");
            for (int i = tools.size() - 1; i >= 0; i--) t.append(i == tools.size() - 1 ? "" : ",").append(label(tools.get(i)).replace(" (DuckDB)", ""));
            t.append("}, ymin=0.4, ymax=" + (tools.size() + 0.6) + ", y axis line style={draw=none}, ytick style={draw=none},\n");
            t.append(STYLE).append("  title={" + title() + "}]\n");
            for (int k = 0; k < Compare.VERDICTS.length; k++) {
                t.append("\\addplot[fill=qev-v" + k + ", draw=white, line width=0.3pt] coordinates {");
                for (int i = 0; i < tools.size(); i++) t.append("(" + verdictCounts.get(tools.get(i))[k] + "," + (tools.size() - i) + ")");
                t.append("};\n");
            }
            // the count inside each segment wide enough to hold it: positions saved here, drawn after the axis
            StringBuilder labels = new StringBuilder();
            String id = bench.replaceAll("[^a-z]", "");
            int nLabel = 0;
            for (int i = 0; i < tools.size(); i++) {
                int[] c = verdictCounts.get(tools.get(i));
                double x = 0;
                for (int k = 0; k < c.length; k++) {
                    if (c[k] >= Math.max(1, nPairs / 9)) {
                        nLabel++;
                        t.append(String.format(Locale.ROOT, "\\coordinate (qev%s%d) at (axis cs:%.1f,%d);%n", id, nLabel, x + c[k] / 2.0, tools.size() - i));
                        labels.append(String.format("\\node[font=\\tiny, text=%s] at (qev%s%d) {%d};%n", k == 0 || k == 2 || k == 3 ? "white" : "black", id, nLabel, c[k]));
                    }
                    x += c[k];
                }
            }
            return t.append("\\end{axis}\n").append(labels).append("\\end{tikzpicture}\n").toString();
        }

        /** The share of pairs each verifier answers definitely (proved or refuted), by SQL feature. */
        String latexFeatures() {
            StringBuilder t = new StringBuilder(colors()).append("\\begin{tikzpicture}\n");
            t.append("\\begin{axis}[ybar, bar width=2.2pt, width=\\linewidth, height=3.6cm, ymin=0, ymax=100, ytick={0,25,50,75,100},\n");
            t.append("  ylabel={Answered (\\%)}, enlarge x limits=0.14, xtick={1,...," + Compare.FEATURES.length + "}, xticklabels={");
            for (int f = 0; f < Compare.FEATURES.length; f++) t.append(f == 0 ? "" : ",").append("{" + Compare.FEATURES_TEX[f] + "\\\\(" + featureSize[f] + ")}");
            t.append("}, xtick style={draw=none},\n").append(STYLE).append("  xticklabel style={align=center, font=\\tiny},\n");
            t.append("  title={" + title() + "}, ymajorgrids, grid style={black!10}]\n");
            for (String tool : tools) {
                t.append("\\addplot[fill=qev-" + tool + ", draw=none] coordinates {");
                double[] p = featurePct.get(tool);
                for (int f = 0; f < p.length; f++) t.append(String.format(Locale.ROOT, "(%d,%.1f)", f + 1, p[f]));
                t.append("};\n");
            }
            return t.append("\\end{axis}\n\\end{tikzpicture}\n").toString();
        }

        /**
         * The time per answered pair: one box per verifier, every pair as a dot, on a log scale (a linear
         * axis of log10 seconds with 1-2-5 tick labels). Box = middle half of the pairs, thick line = median,
         * whiskers = fastest and slowest pair.
         */
        String latexTime() {
            StringBuilder t = new StringBuilder(colors()).append("\\begin{tikzpicture}\n");
            double[] range = timeRange();
            List<String> shown = new ArrayList<>();
            for (String tool : tools) if (!answeredTimes.get(tool).isEmpty()) shown.add(tool);
            if (range == null || shown.isEmpty()) return t.append("\\node[font=\\scriptsize] {no answered pairs};\n\\end{tikzpicture}\n").toString();
            double a = range[0], b = range[1];
            List<Double> ticks = timeTicks(a, b);
            t.append(String.format(Locale.ROOT, "\\begin{axis}[boxplot/draw direction=y, width=\\linewidth, height=3.6cm, ymin=0, ymax=%.3f, ytick={", b - a));
            for (int i = 0; i < ticks.size(); i++) t.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT, "%.4f", Math.log10(ticks.get(i)) - a));
            t.append("}, yticklabels={");
            for (int i = 0; i < ticks.size(); i++) t.append(i == 0 ? "" : ",").append(tickLabel(ticks.get(i)));
            t.append("},\n  ylabel={Seconds (log)}, xtick={1,...," + shown.size() + "}, xmin=0.4, xmax=" + (shown.size() + 0.6) + ", xticklabels={");
            for (int i = 0; i < shown.size(); i++) t.append(i == 0 ? "" : ",").append("{" + label(shown.get(i)).replace(" (DuckDB)", "") + "}");
            t.append("}, xticklabel style={rotate=30, anchor=north east, inner sep=1pt}, xtick style={draw=none},\n").append(STYLE);
            t.append("  title={" + title() + "}, ymajorgrids, grid style={black!10}]\n");
            Random jitter = new Random(1);
            for (int i = 0; i < shown.size(); i++) {
                String tool = shown.get(i);
                List<Double> lg = new ArrayList<>();
                for (double x : answeredTimes.get(tool)) lg.add(Math.max(Math.log10(Math.max(x, 1e-3)) - a, 0));
                t.append(String.format(Locale.ROOT,
                        "\\addplot[fill=qev-%s!30, draw=qev-%s, line width=0.5pt, boxplot prepared={draw position=%d, box extend=0.55,"
                        + " lower whisker=%.3f, lower quartile=%.3f, median=%.3f, upper quartile=%.3f, upper whisker=%.3f},"
                        + " boxplot/every median/.style={line width=1.2pt}] coordinates {};%n",
                        tool, tool, i + 1, Collections.min(lg), Compare.quantile(lg, 0.25), Compare.quantile(lg, 0.5),
                        Compare.quantile(lg, 0.75), Collections.max(lg)));
                t.append("\\addplot[only marks, mark=*, mark size=0.45pt, color=qev-" + tool + ", opacity=0.55] coordinates {");
                for (double y : lg) t.append(String.format(Locale.ROOT, "(%.3f,%.3f)", i + 1 + (jitter.nextDouble() - 0.5) * 0.32, y));
                t.append("};\n");
            }
            return t.append("\\end{axis}\n\\end{tikzpicture}\n").toString();
        }

        static String legend(List<String> colors, List<String> names) {
            StringBuilder t = new StringBuilder(colors()).append("\\begin{tikzpicture}[font=\\scriptsize]\n\\matrix[column sep=7pt, nodes={anchor=west, inner sep=1pt}] {\n");
            for (int i = 0; i < names.size(); i++)
                t.append("\\node{\\tikz\\fill[" + colors.get(i) + "] (0,0) rectangle (0.25cm,0.16cm);~" + names.get(i) + "}; " + (i + 1 < names.size() ? "& " : ""));
            return t.append("\\\\\n};\n\\end{tikzpicture}\n").toString();
        }

        static String legendVerdicts() {
            List<String> c = new ArrayList<>();
            for (int k = 0; k < Compare.VERDICTS.length; k++) c.add("qev-v" + k);
            return legend(c, List.of(Compare.VERDICTS));
        }

        static String legendVerifiers() {
            List<String> c = new ArrayList<>(), n = new ArrayList<>();
            for (String t : Compare.ORDER) { c.add("qev-" + t); n.add(Compare.LABEL.get(t)); }
            return legend(c, n);
        }

        // ---------- SVG, to look at in the codespace
        String svg() {
            int W = 900, H = 640;
            StringBuilder s = new StringBuilder(String.format(
                    "<svg xmlns='http://www.w3.org/2000/svg' width='%d' height='%d' font-family='serif' font-size='12'>%n" +
                    "<rect width='100%%' height='100%%' fill='white'/>%n", W, H));
            // (a) verdicts
            int ax = 120, ay = 40, aw = 240, rowH = 28;
            s.append(text(ax + aw / 2, 20, "(a) Verdicts on " + bench, "middle", 13));
            for (int i = 0; i < tools.size(); i++) {
                int y = ay + i * (rowH + 8);
                s.append(text(ax - 6, y + rowH / 2 + 4, label(tools.get(i)), "end", 12));
                double x = ax;
                int[] c = verdictCounts.get(tools.get(i));
                for (int k = 0; k < c.length; k++) {
                    double w = aw * c[k] / (double) Math.max(nPairs, 1);
                    if (w <= 0) continue;
                    s.append(String.format(Locale.ROOT, "<rect x='%.1f' y='%d' width='%.1f' height='%d' fill='#%s' stroke='white'/>%n", x, y, w, rowH, Compare.VERDICT_HEX[k]));
                    if (w > 18) s.append(text((int) (x + w / 2), y + rowH / 2 + 4, "" + c[k], "middle", 10));
                    x += w;
                }
            }
            int axisY = ay + tools.size() * (rowH + 8);
            s.append(String.format("<line x1='%d' y1='%d' x2='%d' y2='%d' stroke='black'/>%n", ax, axisY, ax + aw, axisY));
            for (int k = 0; k <= 4; k++) {
                int v = (int) Math.round(nPairs * k / 4.0), x = ax + aw * k / 4;
                s.append(text(x, axisY + 14, "" + v, "middle", 10));
            }
            s.append(text(ax + aw / 2, axisY + 30, "Pairs (of " + nPairs + ")", "middle", 12));
            int ly = axisY + 50;
            for (int k = 0; k < Compare.VERDICTS.length; k++) {
                int lx = 20 + (k % 2) * 180, yy = ly + (k / 2) * 16;
                s.append(String.format("<rect x='%d' y='%d' width='12' height='10' fill='#%s'/>%n", lx, yy - 9, Compare.VERDICT_HEX[k]));
                s.append(text(lx + 16, yy, Compare.VERDICTS[k], "start", 11));
            }
            // (b) definite answers by feature
            int bx = 470, by = 40, bw = 400, bh = 200;
            s.append(text(bx + bw / 2, 20, "(b) Definite answers by SQL feature", "middle", 13));
            s.append(String.format("<rect x='%d' y='%d' width='%d' height='%d' fill='none' stroke='black'/>%n", bx, by, bw, bh));
            for (int g = 0; g <= 100; g += 20) {
                double y = by + bh - bh * g / 100.0;
                s.append(String.format(Locale.ROOT, "<line x1='%d' y1='%.1f' x2='%d' y2='%.1f' stroke='#eee'/>%n", bx, y, bx + bw, y));
                s.append(text(bx - 5, (int) y + 4, "" + g, "end", 10));
            }
            s.append(String.format("<text x='%d' y='%d' text-anchor='middle' transform='rotate(-90 %d %d)'>Pairs answered (%%)</text>%n",
                    bx - 32, by + bh / 2, bx - 32, by + bh / 2));
            double slot = bw / (double) Compare.FEATURES.length, barW = Math.min(16, slot * 0.8 / Math.max(tools.size(), 1));
            for (int f = 0; f < Compare.FEATURES.length; f++) {
                double cx = bx + slot * (f + 0.5);
                for (int i = 0; i < tools.size(); i++) {
                    double pct = featurePct.get(tools.get(i))[f], h = bh * pct / 100.0;
                    double x = cx + (i - tools.size() / 2.0) * barW;
                    s.append(String.format(Locale.ROOT, "<rect x='%.1f' y='%.1f' width='%.1f' height='%.1f' fill='#%s'/>%n",
                            x, by + bh - h, barW - 1, h, Compare.HEX.getOrDefault(tools.get(i), "555555")));
                }
                s.append(text((int) cx, by + bh + 15, Compare.FEATURES[f], "middle", 11));
                s.append(text((int) cx, by + bh + 28, "(" + featureSize[f] + ")", "middle", 10));
            }
            int lx = bx - 20;
            for (int i = 0; i < tools.size(); i++) {
                int yy = by + bh + 52;
                s.append(String.format("<rect x='%d' y='%d' width='12' height='10' fill='#%s'/>%n", lx, yy - 9, Compare.HEX.getOrDefault(tools.get(i), "555555")));
                s.append(text(lx + 16, yy, label(tools.get(i)), "start", 11));
                lx += 30 + (int) (label(tools.get(i)).length() * 6.2);
            }
            // (c) time per answered pair: one candlestick per verifier, every pair as a dot (log scale)
            int cy = 345, ch = 230, cbx = 120, cbw = 750;
            s.append(text(cbx + cbw / 2, cy - 10, "(c) Time per answered pair", "middle", 13));
            s.append(String.format("<rect x='%d' y='%d' width='%d' height='%d' fill='none' stroke='black'/>%n", cbx, cy, cbw, ch));
            double[] range = timeRange();
            List<String> shown = new ArrayList<>();
            for (String tool : tools) if (!answeredTimes.get(tool).isEmpty()) shown.add(tool);
            if (range != null && !shown.isEmpty()) {
                double e0 = range[0], e1 = range[1];
                for (double v : timeTicks(e0, e1)) {
                    double y = cy + ch - ch * (Math.log10(v) - e0) / (e1 - e0);
                    s.append(String.format(Locale.ROOT, "<line x1='%d' y1='%.1f' x2='%d' y2='%.1f' stroke='#eee'/>%n", cbx, y, cbx + cbw, y));
                    s.append(text(cbx - 5, (int) y + 4, tickLabel(v), "end", 10));
                }
                java.util.function.DoubleUnaryOperator ypos = v -> cy + ch - ch * (Math.log10(Math.max(v, Math.pow(10, e0))) - e0) / (e1 - e0);
                double cslot = cbw / (double) shown.size(), boxW = Math.min(80, cslot * 0.45);
                Random jitter = new Random(1);
                for (int i = 0; i < shown.size(); i++) {
                    String tool = shown.get(i), c = Compare.HEX.getOrDefault(tool, "555555");
                    List<Double> xs = answeredTimes.get(tool);
                    double cx = cbx + cslot * (i + 0.5);
                    double mn = ypos.applyAsDouble(Collections.min(xs)), mx = ypos.applyAsDouble(Collections.max(xs));
                    double q1 = ypos.applyAsDouble(Compare.quantile(xs, 0.25)), q3 = ypos.applyAsDouble(Compare.quantile(xs, 0.75));
                    double md = ypos.applyAsDouble(Compare.quantile(xs, 0.5));
                    s.append(String.format(Locale.ROOT,
                            "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='#%s'/>%n"
                            + "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='#%s'/><line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='#%s'/>%n"
                            + "<rect x='%.1f' y='%.1f' width='%.1f' height='%.1f' fill='#%s' fill-opacity='0.3' stroke='#%s'/>%n"
                            + "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='#%s' stroke-width='2.5'/>%n",
                            cx, mn, cx, mx, c, cx - boxW / 4, mn, cx + boxW / 4, mn, c, cx - boxW / 4, mx, cx + boxW / 4, mx, c,
                            cx - boxW / 2, q3, boxW, Math.max(q1 - q3, 1), c, c, cx - boxW / 2, md, cx + boxW / 2, md, c));
                    for (double x : xs)
                        s.append(String.format(Locale.ROOT, "<circle cx='%.1f' cy='%.1f' r='2' fill='#%s' fill-opacity='0.6'/>%n",
                                cx + (jitter.nextDouble() - 0.5) * boxW * 0.6, ypos.applyAsDouble(x), c));
                    s.append(text((int) cx, cy + ch + 16, label(tool), "middle", 11));
                    s.append(text((int) cx, cy + ch + 30, "median " + String.format(Locale.ROOT, Compare.median(xs) < 10 ? "%.2f" : "%.0f", Compare.median(xs)) + " s", "middle", 10));
                }
            }
            s.append(String.format("<text x='%d' y='%d' text-anchor='middle' transform='rotate(-90 %d %d)'>Time (s, log scale)</text>%n",
                    cbx - 40, cy + ch / 2, cbx - 40, cy + ch / 2));
            return s.append("</svg>\n").toString();
        }

        static String text(int x, int y, String t, String anchor, int size) {
            return String.format("<text x='%d' y='%d' text-anchor='%s' font-size='%d'>%s</text>%n", x, y, anchor, size, t);
        }
    }
}
