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
 *   java Evaluate.java <verifier> [seconds] [repetitions] [first N pairs]   run one verifier
 *   java Evaluate.java all        [seconds] [repetitions]                   run every verifier
 *   java Evaluate.java compare                                              tables and charts
 * Verifiers: sqlsolver, spes, verieql
 * In every repetition the pairs run in a different random order (seed = repetition number), so that
 * the order cannot bias the times; each pair keeps its fixed ID, and results are written in ID order.
 * Defaults: 60 seconds per pair, 3 repetitions of calcite232, all pairs.
 * Example quick test: java Evaluate.java spes 5 1 3
 *
 * Output: results/<verifier>_<benchmark>_rep<k>.tsv with columns id, verdict, seconds.
 * Verdicts: EQ, NEQ, UNKNOWN, TIMEOUT (the verifier's own), LIMIT (our time limit), ERROR (crashed,
 * rejected or skipped the pair).
 */
public class Evaluate {

    static final Path TOOLS = Paths.get("tools").toAbsolutePath();
    static final Path RESULTS = Paths.get("results");
    static final String SHARED = "calcite232";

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
            for (Path dir : sortedDirs(Paths.get("benchmarks"))) {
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
                    "-schema=" + dir.resolve("schema.sql").toAbsolutePath(), "-output=" + res)
                    .directory(home.toFile());
            pb.environment().put("LD_LIBRARY_PATH", home.resolve("lib").toString());
            if (!runWithLimit(pb, tmp, seconds)) return null;
            return Files.exists(res) && Files.size(res) > 0 ? Files.readAllLines(res).get(0).trim() : "ERROR";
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
            try (var f = Files.list(Paths.get("benchmarks-spes", SHARED))) {
                f.sorted().forEach(p -> pairs.add(new Path[]{p.toAbsolutePath()}));
            }
            out.put(SHARED, pairs);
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
            if (out.containsKey(SHARED)) ordered.put(SHARED, out.remove(SHARED));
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
                default -> "ERROR";                                      // SYN, NIE, NSE, OTE: unsupported
            };
        }
    }

    static final List<Verifier> VERIFIERS = List.of(new SQLSolver(), new Spes(), new VeriEQL());

    // ---------------------------------------------------------------- running
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { System.out.println("Usage: java Evaluate.java <sqlsolver|spes|verieql|all|compare> [seconds] [reps] [first N]"); return; }
        if (args[0].equals("compare")) { Compare.run(); return; }
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 60;
        int reps = args.length > 2 ? Integer.parseInt(args[2]) : 3;
        int limit = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        Files.createDirectories(RESULTS);
        System.out.printf("Limit %d s per pair, %d repetition(s) of %s%s%n", seconds, reps, SHARED,
                limit > 0 ? ", first " + limit + " pairs only" : "");
        for (Verifier v : VERIFIERS) {
            if (!args[0].equals("all") && !args[0].equals(v.name())) continue;
            for (var e : v.benchmarks().entrySet()) {
                int times = e.getKey().equals(SHARED) ? reps : 1;
                for (int rep = 1; rep <= times; rep++) runBenchmark(v, e.getKey(), e.getValue(), rep, seconds, limit);
            }
        }
        System.out.println("\nDone. Results are in the results/ folder.");
    }

    static void runBenchmark(Verifier v, String bench, List<Path[]> pairs, int rep, int seconds, int limit) throws Exception {
        int n = limit > 0 ? Math.min(limit, pairs.size()) : pairs.size();
        String[] rows = new String[n];
        Map<String, Integer> counts = new TreeMap<>();
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) order.add(i);
        Collections.shuffle(order, new Random(rep));          // a different, reproducible order per repetition
        int done = 0;
        for (int i : order) {
            Path tmp = Files.createTempDirectory("qev");
            long start = System.nanoTime();
            String verdict = v.run(pairs.get(i), tmp, seconds);
            double elapsed = (System.nanoTime() - start) / 1e9;
            if (verdict == null) verdict = "LIMIT";
            if (verdict.equals("ERROR") && Files.exists(tmp.resolve("log.txt"))) {   // keep the log, to see why
                Files.createDirectories(RESULTS.resolve("logs"));
                Files.copy(tmp.resolve("log.txt"), RESULTS.resolve(String.format("logs/%s_%s_%03d.txt", v.name(), bench, i)),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            deleteFolder(tmp);
            rows[i] = String.format(Locale.ROOT, "%s_%03d\t%s\t%.3f%n", bench, i, verdict, elapsed);
            counts.merge(verdict, 1, Integer::sum);
            System.out.printf("\r%s %s rep %d: %d/%d %s   ", v.name(), bench, rep, ++done, n, counts);
        }
        StringBuilder tsv = new StringBuilder("id\tverdict\tseconds\n");
        for (String r : rows) tsv.append(r);            // written in ID order
        Path out = RESULTS.resolve(v.name() + "_" + bench + "_rep" + rep + ".tsv");
        Files.writeString(out, tsv.toString());
        System.out.printf("%n  -> %s%n", out);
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
     *   results/eval_charts.tex      a pgfplots figure with a cactus plot and a box plot, for the paper
     */
    static class Compare {
        /** Line color per verifier (the paper's taxonomy colors: qevB = representation-based, qevD = search-based). */
        static final Map<String, String> COLOR = Map.of(
                "sqlsolver", "qevB!90!black", "spes", "qevB!45", "qed", "qevB!70",
                "verieql", "qevD!90!black", "testing", "qevD!50");
        static final Map<String, String> LABEL = Map.of(
                "sqlsolver", "SQLSolver", "spes", "SPES", "qed", "QED", "verieql", "VeriEQL", "testing", "Testing");

        static void run() throws Exception {
            TreeMap<String, TreeMap<Integer, List<String[]>>> byTool = new TreeMap<>();   // tool -> rep -> rows
            List<String> nativeRows = new ArrayList<>();
            try (var f = Files.list(RESULTS)) {
                for (Path p : f.sorted().toList()) {
                    String n = p.getFileName().toString();
                    if (!n.endsWith(".tsv") || !n.contains("_rep")) continue;
                    String tool = n.substring(0, n.indexOf('_'));
                    String bench = n.substring(n.indexOf('_') + 1, n.lastIndexOf("_rep"));
                    int rep = Integer.parseInt(n.substring(n.lastIndexOf("_rep") + 4, n.length() - 4));
                    List<String[]> rows = Files.readAllLines(p).stream().skip(1).filter(s -> !s.isBlank())
                            .map(s -> s.split("\t")).toList();
                    if (bench.equals(SHARED)) byTool.computeIfAbsent(tool, k -> new TreeMap<>()).put(rep, rows);
                    else if (rep == 1) nativeRows.add(tool + "," + bench + "," + counts(rows));
                }
            }
            if (byTool.isEmpty()) { System.out.println("No results for " + SHARED + " yet."); return; }

            StringBuilder csv = new StringBuilder("verifier,reps,EQ,NEQ,UNKNOWN,TIMEOUT,ERROR,median_s_answered,total_s,verdict_changes,median_spread_pct,max_spread_pct\n");
            StringBuilder latex = new StringBuilder();
            Map<String, List<Double>> answeredTimes = new LinkedHashMap<>();
            for (var e : byTool.entrySet()) {
                String tool = e.getKey();
                List<List<String[]>> reps = new ArrayList<>(e.getValue().values());
                List<String[]> first = reps.get(0);
                Map<String, Integer> c = new HashMap<>();
                List<Double> answered = new ArrayList<>(), spreads = new ArrayList<>();
                double total = 0; int changes = 0;
                for (int i = 0; i < first.size(); i++) {
                    String verdict = norm(first.get(i)[1]);
                    List<Double> times = new ArrayList<>();
                    Set<String> verdicts = new HashSet<>();
                    for (List<String[]> r : reps) {
                        if (i < r.size()) { times.add(Double.parseDouble(r.get(i)[2])); verdicts.add(norm(r.get(i)[1])); }
                    }
                    double med = median(times);
                    total += med;
                    c.merge(verdict, 1, Integer::sum);
                    if (verdicts.size() > 1) changes++;
                    if (verdict.equals("EQ") || verdict.equals("NEQ")) {
                        answered.add(med);
                        if (times.size() > 1 && med > 0) spreads.add((Collections.max(times) - Collections.min(times)) / med * 100);
                    }
                }
                answeredTimes.put(tool, answered);
                String medA = answered.isEmpty() ? "" : String.format("%.2f", median(answered));
                csv.append(String.join(",", tool, "" + reps.size(), "" + c.getOrDefault("EQ", 0), "" + c.getOrDefault("NEQ", 0),
                        "" + c.getOrDefault("UNKNOWN", 0), "" + c.getOrDefault("TIMEOUT", 0), "" + c.getOrDefault("ERROR", 0),
                        medA, String.format("%.1f", total), "" + changes,
                        spreads.isEmpty() ? "" : String.format("%.1f", median(spreads)),
                        spreads.isEmpty() ? "" : String.format("%.1f", Collections.max(spreads)))).append('\n');
                latex.append(String.format("%s & %d & %d & %d & %d & %d & %s \\\\%n", LABEL.getOrDefault(tool, tool),
                        c.getOrDefault("EQ", 0), c.getOrDefault("NEQ", 0), c.getOrDefault("UNKNOWN", 0),
                        c.getOrDefault("TIMEOUT", 0), c.getOrDefault("ERROR", 0), medA.isEmpty() ? "--" : medA));
            }
            Files.writeString(RESULTS.resolve("summary_shared.csv"), csv);
            Files.writeString(RESULTS.resolve("summary_native.csv"),
                    "verifier,benchmark,EQ,NEQ,UNKNOWN,TIMEOUT,ERROR\n" + String.join("\n", nativeRows) + "\n");
            int nPairs = 0;
            for (var reps : byTool.values()) nPairs = Math.max(nPairs, reps.firstEntry().getValue().size());
            Files.writeString(RESULTS.resolve("eval_charts.tex"), charts(answeredTimes, nPairs));
            Files.writeString(RESULTS.resolve("eval_charts_preview.svg"), Svg.charts(answeredTimes, nPairs));

            System.out.println("Shared benchmark (" + SHARED + "):\n" + csv);
            System.out.println("Each verifier's own benchmarks:\n" + Files.readString(RESULTS.resolve("summary_native.csv")));
            System.out.println("% LaTeX rows: Verifier & EQ & NEQ & Unknown & Timeout & Error & median s\n" + latex);
            System.out.println("Charts for the paper: results/eval_charts.tex  (needs \\usepgfplotslibrary{statistics})");
            System.out.println("Preview to look at now: results/eval_charts_preview.svg  (click it in the file list)");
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

        /** Cactus plot (pairs answered vs. time per pair) and box plot (time per answered pair), side by side. */
        static String charts(Map<String, List<Double>> times, int nPairs) {
            StringBuilder t = new StringBuilder();
            t.append("% Generated by Evaluate.java compare. Needs \\usepackage{pgfplots} and \\usepgfplotslibrary{statistics}.\n");
            t.append("\\begin{tikzpicture}\n\\begin{axis}[name=cactus, width=0.48\\linewidth, height=4.2cm, ymode=log,\n");
            t.append("  xlabel={Pairs answered (of " + nPairs + ")}, ylabel={Time per pair (s)}, xmin=0,\n");
            t.append("  log ticks with fixed point, tick label style={font=\\scriptsize}, label style={font=\\footnotesize},\n");
            t.append("  legend style={font=\\scriptsize, draw=none, fill=none, at={(0.02,0.98)}, anchor=north west}, legend cell align=left]\n");
            for (var e : times.entrySet()) {
                List<Double> s = new ArrayList<>(e.getValue()); Collections.sort(s);
                if (s.isEmpty()) continue;
                t.append("\\addplot[thick, mark=*, mark size=0.7pt, color=" + COLOR.getOrDefault(e.getKey(), "black") + "] coordinates {");
                for (int i = 0; i < s.size(); i++) t.append(String.format(Locale.ROOT, "(%d,%.3f)", i + 1, Math.max(s.get(i), 0.001)));
                t.append("};\n\\addlegendentry{" + LABEL.getOrDefault(e.getKey(), e.getKey()) + "}\n");
            }
            t.append("\\end{axis}\n");
            List<String> names = new ArrayList<>();
            for (var e : times.entrySet()) if (!e.getValue().isEmpty()) names.add(e.getKey());
            t.append("\\begin{axis}[at={(cactus.east)}, anchor=west, xshift=1.3cm, width=0.44\\linewidth, height=4.2cm, ymode=log,\n");
            t.append("  ylabel={Time per answered pair (s)}, boxplot/draw direction=y, xmin=0.4, xmax=" + (names.size() + 0.6) + ", xtick={");
            for (int i = 0; i < names.size(); i++) t.append(i == 0 ? "" : ",").append(i + 1);
            t.append("}, xticklabels={");
            for (int i = 0; i < names.size(); i++) t.append(i == 0 ? "" : ",").append(LABEL.getOrDefault(names.get(i), names.get(i)));
            t.append("},\n  log ticks with fixed point, tick label style={font=\\scriptsize}, label style={font=\\footnotesize}]\n");
            for (String nme : names) {
                List<Double> s = times.get(nme);
                t.append(String.format(Locale.ROOT,
                        "\\addplot[fill=%s, draw=black, boxplot prepared={draw position=%d, lower whisker=%.3f, lower quartile=%.3f, median=%.3f, upper quartile=%.3f, upper whisker=%.3f}] coordinates {};%n",
                        COLOR.getOrDefault(nme, "gray"), names.indexOf(nme) + 1, Math.max(Collections.min(s), 0.001), quantile(s, 0.25), quantile(s, 0.5),
                        quantile(s, 0.75), Collections.max(s)));
            }
            t.append("\\end{axis}\n\\end{tikzpicture}\n");
            return t.toString();
        }
    }

    // ---------------------------------------------------------------- preview image
    /** The same two charts as a plain SVG image, to look at in the codespace (the paper uses the .tex version). */
    static class Svg {
        static final Map<String, String> HEX = Map.of("sqlsolver", "#006d6d", "spes", "#5fb3b3", "qed", "#2a9d9d",
                "verieql", "#6a1b6a", "testing", "#b067b0");
        static final int W = 420, H = 300, L = 60, R = 15, T = 20, B = 50;   // one panel; margins

        static String charts(Map<String, List<Double>> times, int nPairs) {
            List<String> names = new ArrayList<>();
            double lo = Double.MAX_VALUE, hi = 0; int most = 1;
            for (var e : times.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                names.add(e.getKey());
                for (double x : e.getValue()) { lo = Math.min(lo, Math.max(x, 0.001)); hi = Math.max(hi, x); }
                most = Math.max(most, e.getValue().size());
            }
            if (names.isEmpty()) return "<svg xmlns='http://www.w3.org/2000/svg'><text x='10' y='20'>No answered pairs yet</text></svg>";
            double y0 = Math.floor(Math.log10(lo)), y1 = Math.max(Math.ceil(Math.log10(hi)), y0 + 1);
            StringBuilder s = new StringBuilder(String.format(Locale.ROOT,
                    "<svg xmlns='http://www.w3.org/2000/svg' width='%d' height='%d' font-family='serif' font-size='12'>%n" +
                    "<rect width='100%%' height='100%%' fill='white'/>%n", 2 * W, H));
            // left panel: cactus plot
            axes(s, 0, y0, y1, "Pairs answered (of " + nPairs + ")", "Time per pair (s)");
            int xmax = most;
            for (int k = 0; k <= 4; k++) {
                int v = (int) Math.round(xmax * k / 4.0);
                double x = L + (W - L - R) * v / (double) xmax;
                s.append(String.format(Locale.ROOT, "<text x='%.1f' y='%d' text-anchor='middle'>%d</text>%n", x, H - B + 16, v));
            }
            int li = 0;
            for (String n : names) {
                List<Double> v = new ArrayList<>(times.get(n)); Collections.sort(v);
                StringBuilder pts = new StringBuilder();
                for (int i = 0; i < v.size(); i++) {
                    double x = L + (W - L - R) * (i + 1) / (double) xmax, y = ypos(v.get(i), y0, y1);
                    pts.append(String.format(Locale.ROOT, "%.1f,%.1f ", x, y));
                    s.append(String.format(Locale.ROOT, "<circle cx='%.1f' cy='%.1f' r='2' fill='%s'/>%n", x, y, HEX.getOrDefault(n, "black")));
                }
                s.append(String.format("<polyline points='%s' fill='none' stroke='%s' stroke-width='2'/>%n", pts, HEX.getOrDefault(n, "black")));
                s.append(String.format(Locale.ROOT, "<rect x='%d' y='%d' width='14' height='4' fill='%s'/><text x='%d' y='%d'>%s</text>%n",
                        L + 10, T + 12 + 16 * li, HEX.getOrDefault(n, "black"), L + 30, T + 17 + 16 * li, Compare.LABEL.getOrDefault(n, n)));
                li++;
            }
            // right panel: box plot
            s.append(String.format("<g transform='translate(%d,0)'>%n", W));
            axes(s, 0, y0, y1, "", "Time per answered pair (s)");
            double slot = (W - L - R) / (double) names.size();
            for (int i = 0; i < names.size(); i++) {
                List<Double> v = times.get(names.get(i));
                double cx = L + slot * (i + 0.5), w = Math.min(50, slot * 0.5);
                double q1 = ypos(Compare.quantile(v, 0.25), y0, y1), q3 = ypos(Compare.quantile(v, 0.75), y0, y1);
                double md = ypos(Compare.quantile(v, 0.5), y0, y1);
                double mn = ypos(Collections.min(v), y0, y1), mx = ypos(Collections.max(v), y0, y1);
                String c = HEX.getOrDefault(names.get(i), "gray");
                s.append(String.format(Locale.ROOT,
                        "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='black'/>%n" +
                        "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='black'/><line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='black'/>%n" +
                        "<rect x='%.1f' y='%.1f' width='%.1f' height='%.1f' fill='%s' fill-opacity='0.8' stroke='black'/>%n" +
                        "<line x1='%.1f' y1='%.1f' x2='%.1f' y2='%.1f' stroke='black' stroke-width='2'/>%n" +
                        "<text x='%.1f' y='%d' text-anchor='middle'>%s</text>%n",
                        cx, mn, cx, mx, cx - w / 4, mn, cx + w / 4, mn, cx - w / 4, mx, cx + w / 4, mx,
                        cx - w / 2, q3, w, Math.max(q1 - q3, 1), c, cx - w / 2, md, cx + w / 2, md,
                        cx, H - B + 16, Compare.LABEL.getOrDefault(names.get(i), names.get(i))));
            }
            s.append("</g>\n</svg>\n");
            return s.toString();
        }

        static double ypos(double v, double y0, double y1) {
            double lv = Math.log10(Math.max(v, 0.001));
            return H - B - (H - B - T) * (lv - y0) / (y1 - y0);
        }

        /** Frame, log-scale y ticks (with plain numbers) and axis titles of one panel. */
        static void axes(StringBuilder s, int dx, double y0, double y1, String xlabel, String ylabel) {
            s.append(String.format("<rect x='%d' y='%d' width='%d' height='%d' fill='none' stroke='black'/>%n", L, T, W - L - R, H - B - T));
            for (int e = (int) y0; e <= (int) y1; e++) {
                double v = Math.pow(10, e), y = ypos(v, y0, y1);
                String lbl = e >= 0 ? String.format("%d", (long) v) : String.format(Locale.ROOT, "%." + (-e) + "f", v);
                s.append(String.format(Locale.ROOT, "<line x1='%d' y1='%.1f' x2='%d' y2='%.1f' stroke='#ddd'/>" +
                        "<text x='%d' y='%.1f' text-anchor='end'>%s</text>%n", L, y, W - R, y, L - 5, y + 4, lbl));
            }
            s.append(String.format("<text x='%d' y='%d' text-anchor='middle'>%s</text>%n", (L + W - R) / 2, H - 12, xlabel));
            s.append(String.format("<text x='15' y='%d' text-anchor='middle' transform='rotate(-90 15 %d)'>%s</text>%n",
                    (T + H - B) / 2, (T + H - B) / 2, ylabel));
        }
    }
}
