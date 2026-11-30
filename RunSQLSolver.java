import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Runs SQLSolver on every benchmark in benchmarks/, one query pair at a time, so that every pair
 * gets its own time limit and its own wall-clock time.
 *
 * Each benchmark folder holds three files in SQLSolver's format:
 *   sql1.sql    one query per line
 *   sql2.sql    the query to compare with, on the same line number
 *   schema.sql  CREATE TABLE statements, with keys and constraints
 *
 * The shared benchmark (calcite232) is run REPS times, the other benchmarks once.
 * Results go to results/sqlsolver_<benchmark>_rep<k>.tsv with the columns: id, verdict, seconds.
 * Verdicts: EQ (proved equivalent), NEQ, UNKNOWN, TIMEOUT (SQLSolver's own),
 *           LIMIT (our time limit was reached), ERROR (crashed or rejected the pair).
 *
 * Run from the repository folder:
 *   java RunSQLSolver.java                      all pairs, 60 s per pair, 3 repetitions of calcite232
 *   java RunSQLSolver.java 5 1 3                quick test: 5 s per pair, 1 repetition, first 3 pairs only
 *   arguments: [seconds per pair] [repetitions of calcite232] [only the first N pairs, 0 = all]
 */
public class RunSQLSolver {

    static final Path SOLVER = Paths.get("tools/SQLSolver").toAbsolutePath();
    static final Path RESULTS = Paths.get("results");
    static final String SHARED = "calcite232";

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 60;
        int reps = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int limit = args.length > 2 ? Integer.parseInt(args[2]) : 0;

        Path jar = findJar();
        Files.createDirectories(RESULTS);
        System.out.printf("SQLSolver jar: %s%nLimit: %d s per pair, %d repetition(s) of %s%s%n%n",
                jar, seconds, reps, SHARED, limit > 0 ? ", first " + limit + " pairs only" : "");

        List<Path> benchmarks = new ArrayList<>();
        try (var dirs = Files.list(Paths.get("benchmarks"))) {
            dirs.filter(Files::isDirectory).sorted().forEach(benchmarks::add);
        }
        for (Path bench : benchmarks) {
            String name = bench.getFileName().toString();
            int times = name.equals(SHARED) ? reps : 1;
            for (int rep = 1; rep <= times; rep++) {
                runBenchmark(jar, bench, name, rep, seconds, limit);
            }
        }
        System.out.println("\nDone. Results are in the results/ folder.");
    }

    static void runBenchmark(Path jar, Path bench, String name, int rep, int seconds, int limit) throws Exception {
        List<String> q1 = Files.readAllLines(bench.resolve("sql1.sql"));
        List<String> q2 = Files.readAllLines(bench.resolve("sql2.sql"));
        Path schema = bench.resolve("schema.sql").toAbsolutePath();
        int n = Math.min(q1.size(), q2.size());
        if (limit > 0) n = Math.min(n, limit);

        Path tmp = Files.createTempDirectory("sqlsolver");
        Path out = RESULTS.resolve("sqlsolver_" + name + "_rep" + rep + ".tsv");
        StringBuilder tsv = new StringBuilder("id\tverdict\tseconds\n");
        Map<String, Integer> counts = new TreeMap<>();

        for (int i = 0; i < n; i++) {
            Path a = tmp.resolve("a.sql"), b = tmp.resolve("b.sql"), res = tmp.resolve("result.txt");
            Files.writeString(a, q1.get(i) + "\n");
            Files.writeString(b, q2.get(i) + "\n");
            Files.deleteIfExists(res);

            ProcessBuilder pb = new ProcessBuilder("java",
                    "-Djava.library.path=" + SOLVER.resolve("lib"),
                    "-jar", jar.toString(),
                    "-sql1=" + a, "-sql2=" + b, "-schema=" + schema, "-output=" + res)
                    .directory(SOLVER.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(tmp.resolve("log.txt").toFile());
            pb.environment().put("LD_LIBRARY_PATH", SOLVER.resolve("lib").toString());

            long start = System.nanoTime();
            Process p = pb.start();
            boolean finished = p.waitFor(seconds, TimeUnit.SECONDS);
            if (!finished) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor();
            }
            double elapsed = (System.nanoTime() - start) / 1e9;

            String verdict;
            if (!finished) verdict = "LIMIT";
            else if (Files.exists(res) && Files.size(res) > 0) verdict = Files.readAllLines(res).get(0).trim();
            else verdict = "ERROR";

            String id = String.format("%s_%03d", name, i);
            tsv.append(id).append('\t').append(verdict).append('\t').append(String.format("%.3f", elapsed)).append('\n');
            counts.merge(verdict, 1, Integer::sum);
            System.out.printf("\r%s rep %d: %d/%d %s", name, rep, i + 1, n, counts);
        }
        Files.writeString(out, tsv.toString());
        System.out.printf("%n  -> %s%n", out);
        deleteFolder(tmp);
    }

    static Path findJar() throws IOException {
        Path libs = SOLVER.resolve("build/libs");
        if (!Files.isDirectory(libs)) {
            throw new IllegalStateException("SQLSolver is not built yet: " + libs + " is missing (see README).");
        }
        try (var files = Files.list(libs)) {
            return files.filter(f -> f.toString().endsWith(".jar")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("No jar in " + libs + " (see README)."));
        }
    }

    static void deleteFolder(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        }
    }
}
