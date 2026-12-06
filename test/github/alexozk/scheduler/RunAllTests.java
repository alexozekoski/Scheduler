package github.alexozk.scheduler;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Enumeration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Runs every test of the project and prints a report.
 * <p>
 * A test is any class named {@code *Test} under the {@code github.alexozk}
 * packages that has a {@code public static void main(String[])}. Tests are
 * found on the classpath, so a new test is picked up automatically. Each test
 * runs in its own JVM, so a test that hangs, calls {@code System.exit} or
 * leaves threads behind cannot affect the others. A test passes when its
 * {@code main} returns (exit code 0) within the timeout; it fails when it
 * throws (for example an {@link AssertionError}) or exits with another code.
 * Tests with several checks print one {@code OK ...} or {@code FAIL ...} line
 * per check; on failure the report shows the exception or the {@code FAIL}
 * lines, plus the last lines of the test output.
 * <p>
 * Usage:
 * <pre>
 * java -cp build/classes:build/test/classes:lib/gson-2.8.6.jar github.alexozk.scheduler.RunAllTests [options] [filter ...]
 *
 *   filter       run only tests whose name contains one of these words (case-insensitive)
 *   -v           show the output of every test while it runs
 *   -t SECONDS   timeout per test (default 180)
 *   -r N         run the whole suite N times (default 1) and summarize, for every
 *                test, how many rounds passed and its min/average/max time, to find
 *                intermittent failures and timing variation
 * </pre>
 * The process exits with 0 when every test passes, 1 when any test fails and
 * 2 when no test is found.
 */
public class RunAllTests {

    private static final String TEST_ROOT = "github/alexozk/";
    private static final int TAIL_LINES = 15;
    private static final long MAIN_DIED_GRACE_MILLIS = 3000;

    private static boolean verbose = false;
    private static long timeoutSeconds = 180;
    private static int rounds = 1;

    /** Result of one test run. */
    private static final class Result {

        final String name;
        boolean passed;
        boolean timedOut;
        int exitCode;
        long millis;
        final Deque<String> tail = new ArrayDeque<>();
        final List<String> errorLines = new ArrayList<>();
        final List<String> failLines = new ArrayList<>();
        volatile long mainDiedAt = 0;

        Result(String name) {
            this.name = name;
        }

        String status() {
            return passed ? "PASS" : timedOut ? "TIMEOUT" : "FAIL";
        }

        String shortError() {
            String error = !errorLines.isEmpty() ? errorLines.get(0).replace("Exception in thread \"main\" ", "")
                    : !failLines.isEmpty() ? failLines.get(0)
                    : null;
            if (timedOut) {
                return "did not finish in " + timeoutSeconds + " s (hang or deadlock?)" + (error != null ? "; " + error : "");
            }
            return error != null ? error : "exited with code " + exitCode;
        }
    }

    public static void main(String[] args) throws Exception {
        List<String> filters = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-v":
                    verbose = true;
                    break;
                case "-t":
                    timeoutSeconds = Long.parseLong(args[++i]);
                    break;
                case "-r":
                    rounds = Math.max(1, Integer.parseInt(args[++i]));
                    break;
                default:
                    filters.add(args[i].toLowerCase(Locale.ROOT));
            }
        }

        List<String> tests = new ArrayList<>();
        for (String name : findTests()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (filters.isEmpty() || filters.stream().anyMatch(lower::contains)) {
                tests.add(name);
            }
        }
        if (tests.isEmpty()) {
            System.out.println("No tests found. Compile the tests and put their classes on the classpath.");
            System.exit(2);
        }

        int total = tests.size();
        int width = String.valueOf(total).length();
        int nameWidth = tests.stream().mapToInt(String::length).max().orElse(0);
        System.out.println("Running " + total + " test" + (total == 1 ? "" : "s")
                + (rounds > 1 ? ", " + rounds + " rounds" : "")
                + " (each in its own JVM, timeout " + timeoutSeconds + " s per test)");

        // all results of every round, per test, in suite order
        Map<String, List<Result>> history = new LinkedHashMap<>();
        for (String name : tests) {
            history.put(name, new ArrayList<>());
        }
        long start = System.currentTimeMillis();
        boolean allPassed = true;
        for (int round = 1; round <= rounds; round++) {
            System.out.println();
            if (rounds > 1) {
                System.out.println("Round " + round + "/" + rounds);
            }
            List<Result> results = new ArrayList<>();
            long roundStart = System.currentTimeMillis();
            for (int i = 0; i < total; i++) {
                String position = String.format("[%" + width + "d/%d]", i + 1, total);
                String name = tests.get(i);
                // one line per test: position and name while it runs, then the result on the same line
                String label = position + " " + name + " " + dots(nameWidth - name.length() + 3) + " ";
                if (verbose) {
                    System.out.println(position + " " + name);
                } else {
                    System.out.print(label);
                    System.out.flush();
                }
                Result r = run(name);
                results.add(r);
                history.get(name).add(r);
                String outcome = pad(r.status(), 7) + " " + (r.passed ? duration(r.millis) : pad(duration(r.millis), 8) + "  " + r.shortError());
                System.out.println(verbose ? label + outcome : outcome);
                if (!r.passed) {
                    printFailure(r);
                }
            }
            long elapsed = System.currentTimeMillis() - roundStart;
            long passed = results.stream().filter(r -> r.passed).count();
            long timedOut = results.stream().filter(r -> r.timedOut).count();
            long failed = total - passed - timedOut;
            allPassed &= passed == total;
            System.out.println();
            System.out.println((rounds > 1 ? "Round " + round + " summary: " : "Summary: ") + passed + " passed, " + failed + " failed, "
                    + timedOut + " timed out, " + total + " total in " + duration(elapsed));
            if (passed < total) {
                System.out.println("Not passing:");
                for (Result r : results) {
                    if (!r.passed) {
                        System.out.println("  " + pad(r.status(), 7) + " " + r.name + ": " + r.shortError());
                    }
                }
            }
        }
        if (rounds > 1) {
            printRoundsSummary(history, nameWidth, System.currentTimeMillis() - start);
        }
        System.exit(allPassed ? 0 : 1);
    }

    /**
     * Finds the test classes on the classpath.
     *
     * @return fully qualified class names, sorted
     */
    private static TreeSet<String> findTests() throws IOException {
        TreeSet<String> names = new TreeSet<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.isEmpty()) {
                continue;
            }
            Path path = Paths.get(entry);
            if (Files.isDirectory(path)) {
                Path root = path.resolve(TEST_ROOT);
                if (Files.isDirectory(root)) {
                    try (Stream<Path> files = Files.walk(root)) {
                        files.map(p -> path.relativize(p).toString().replace(File.separatorChar, '/'))
                                .forEach(p -> addIfTest(names, p));
                    }
                }
            } else if (entry.endsWith(".jar") && Files.isRegularFile(path)) {
                try (JarFile jar = new JarFile(path.toFile())) {
                    Enumeration<JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        addIfTest(names, entries.nextElement().getName());
                    }
                }
            }
        }
        names.removeIf(name -> !hasMain(name));
        return names;
    }

    private static void addIfTest(TreeSet<String> names, String file) {
        if (file.startsWith(TEST_ROOT) && file.endsWith("Test.class") && !file.contains("$")) {
            names.add(file.substring(0, file.length() - ".class".length()).replace('/', '.'));
        }
    }

    private static boolean hasMain(String className) {
        try {
            Class<?> type = Class.forName(className, false, RunAllTests.class.getClassLoader());
            Method main = type.getMethod("main", String[].class);
            if (!Modifier.isStatic(main.getModifiers())) {
                System.out.println("Skipping " + className + ": main(String[]) is not static");
                return false;
            }
            return true;
        } catch (ReflectiveOperationException ex) {
            System.out.println("Skipping " + className + ": no public static main(String[])");
            return false;
        } catch (LinkageError ex) {
            // a dependency is missing from the classpath: run it anyway so the report shows the real error
            return true;
        }
    }

    /**
     * Runs one test class in a new JVM with the same classpath.
     */
    private static Result run(String className) throws InterruptedException, IOException {
        Result r = new Result(className);
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), className);
        pb.redirectErrorStream(true);
        long start = System.currentTimeMillis();
        Process process = pb.start();

        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                boolean inStack = false;
                while ((line = in.readLine()) != null) {
                    if (verbose) {
                        System.out.println("        | " + line);
                    }
                    synchronized (r) {
                        r.tail.addLast(line);
                        if (r.tail.size() > TAIL_LINES) {
                            r.tail.removeFirst();
                        }
                        if (line.startsWith("Exception in thread \"main\"")) {
                            r.mainDiedAt = System.currentTimeMillis();
                            r.errorLines.clear();
                            r.errorLines.add(line);
                            inStack = true;
                        } else if (inStack && (line.startsWith("\tat ") || line.startsWith("Caused by") || line.startsWith("\t..."))) {
                            if (r.errorLines.size() < 8) {
                                r.errorLines.add(line);
                            }
                        } else {
                            inStack = false;
                            if (line.startsWith("FAIL") && r.failLines.size() < 10) {
                                r.failLines.add(line);
                            }
                        }
                    }
                }
            } catch (IOException ignore) {
                // the process was killed
            }
        }, "output-" + className);
        reader.setDaemon(true);
        reader.start();

        long deadline = start + timeoutSeconds * 1000;
        boolean finished = false;
        boolean mainDied = false;
        while (!finished) {
            finished = process.waitFor(100, TimeUnit.MILLISECONDS);
            long now = System.currentTimeMillis();
            // main() threw but leftover threads keep the JVM alive: the test has already
            // failed, so stop it after a short grace period instead of waiting for the timeout
            mainDied = !finished && r.mainDiedAt > 0 && now - r.mainDiedAt > MAIN_DIED_GRACE_MILLIS;
            if (mainDied || (!finished && now > deadline)) {
                break;
            }
        }
        if (!finished) {
            r.timedOut = !mainDied;
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
        reader.join(2000);
        r.millis = System.currentTimeMillis() - start;
        r.exitCode = finished ? process.exitValue() : -1;
        r.passed = finished && r.exitCode == 0;
        return r;
    }

    /**
     * Prints, below the failed test's line, the rest of its stack trace or
     * FAIL lines and the last lines of its output.
     */
    private static void printFailure(Result r) {
        String indent = "        ";
        List<String> details = new ArrayList<>();
        synchronized (r) {
            for (int i = 1; i < r.errorLines.size(); i++) {
                details.add(indent + r.errorLines.get(i).trim());
            }
            // FAIL lines carry the test's own diagnostics; the first one is already on the
            // test's line when there is no exception
            for (int i = r.errorLines.isEmpty() ? 1 : 0; i < r.failLines.size(); i++) {
                details.add(indent + r.failLines.get(i));
            }
            if (!verbose) {
                for (String line : r.tail) {
                    if (!r.errorLines.contains(line) && !r.failLines.contains(line)) {
                        details.add(indent + "| " + line);
                    }
                }
            }
        }
        if (!details.isEmpty()) {
            details.forEach(System.out::println);
            System.out.println();
        }
    }

    /**
     * Prints, for every test, how many rounds passed and its min/average/max
     * time, with the tests that failed at least once listed first.
     */
    private static void printRoundsSummary(Map<String, List<Result>> history, int nameWidth, long elapsed) {
        System.out.println();
        System.out.println("All " + rounds + " rounds in " + duration(elapsed) + " (passed/rounds, min / average / max time):");
        List<String> flaky = new ArrayList<>();
        for (Map.Entry<String, List<Result>> e : history.entrySet()) {
            List<Result> list = e.getValue();
            long passed = list.stream().filter(r -> r.passed).count();
            long min = list.stream().mapToLong(r -> r.millis).min().orElse(0);
            long max = list.stream().mapToLong(r -> r.millis).max().orElse(0);
            double avg = list.stream().mapToLong(r -> r.millis).average().orElse(0);
            String line = String.format(Locale.ROOT, "  %s %s %d/%d   %6.1f / %6.1f / %6.1f s",
                    e.getKey(), dots(nameWidth - e.getKey().length() + 3), passed, list.size(), min / 1000.0, avg / 1000.0, max / 1000.0);
            if (passed < list.size()) {
                flaky.add(line + "   <-- failed " + (list.size() - passed) + "x");
            } else {
                System.out.println(line);
            }
        }
        if (!flaky.isEmpty()) {
            System.out.println("Failed in at least one round:");
            flaky.forEach(System.out::println);
        } else {
            System.out.println("Every test passed in every round.");
        }
    }

    private static String dots(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append('.');
        }
        return sb.toString();
    }

    private static String pad(String text, int width) {
        StringBuilder sb = new StringBuilder(text);
        while (sb.length() < width) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String duration(long millis) {
        if (millis < 60_000) {
            return String.format(Locale.ROOT, "%.1f s", millis / 1000.0);
        }
        return (millis / 60_000) + " min " + (millis % 60_000) / 1000 + " s";
    }
}
