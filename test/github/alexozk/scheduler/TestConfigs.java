package github.alexozk.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;

/**
 * Scheduler configurations shared by the burst tests, so every scenario runs
 * with one executor, with several fixed executors and in dynamic mode, plus
 * the check used after a burst: the queue is empty, no executor is left
 * holding a task and a dynamic pool is back to its minimum.
 */
final class TestConfigs {

    /**
     * One permanent executor.
     */
    static final String ONE = "1 executor";

    /**
     * Two permanent executors.
     */
    static final String TWO = "2 executors";

    /**
     * Four permanent executors.
     */
    static final String FOUR = "4 executors";

    /**
     * Dynamic mode, one permanent executor and no limit.
     */
    static final String DYNAMIC = "dynamic 1..unlimited";

    /**
     * Dynamic mode, two permanent executors and at most eight.
     */
    static final String DYNAMIC_LIMITED = "dynamic 2..8";

    /**
     * Every configuration, in the order the tests run them.
     */
    static final String[] ALL = {ONE, TWO, FOUR, DYNAMIC, DYNAMIC_LIMITED};

    private TestConfigs() {
    }

    /**
     * Creates and starts a scheduler for a configuration. Dynamic schedulers
     * use a 300 ms idle timeout, so the tests can see the pool shrink.
     *
     * @param config one of the configuration names
     * @param name the scheduler name
     * @return the started scheduler
     */
    static Scheduler create(String config, String name) {
        Scheduler s;
        switch (config) {
            case ONE:
                s = new Scheduler(name, 1);
                break;
            case TWO:
                s = new Scheduler(name, 2);
                break;
            case FOUR:
                s = new Scheduler(name, 4);
                break;
            case DYNAMIC:
                s = new Scheduler(name, 1);
                s.setDynamic(true);
                s.setMaxExecutor(-1);
                break;
            case DYNAMIC_LIMITED:
                s = new Scheduler(name, 2);
                s.setDynamic(true);
                s.setMaxExecutor(8);
                break;
            default:
                throw new IllegalArgumentException(config);
        }
        if (s.isDynamic()) {
            s.setDynamicIdleTimeout(300);
        }
        s.start();
        return s;
    }

    /**
     * {@return the number of executors the configuration keeps when idle}
     *
     * @param config one of the configuration names
     */
    static int minExecutors(String config) {
        switch (config) {
            case ONE:
            case DYNAMIC:
                return 1;
            case TWO:
            case DYNAMIC_LIMITED:
                return 2;
            case FOUR:
                return 4;
            default:
                throw new IllegalArgumentException(config);
        }
    }

    /**
     * {@return {@code true} for the dynamic configurations}
     *
     * @param config one of the configuration names
     */
    static boolean isDynamic(String config) {
        return config.startsWith("dynamic");
    }

    /**
     * Waits until the scheduler is quiet: empty queue, no executor holding a
     * task and the number of executors back to the configuration minimum.
     *
     * @param s the scheduler
     * @param config its configuration name
     * @param timeoutMillis how long to wait
     * @return {@code null} when quiet, otherwise what is still wrong
     * @throws InterruptedException if interrupted while waiting
     */
    static String awaitQuiet(Scheduler s, String config, long timeoutMillis) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMillis;
        String problem;
        do {
            problem = problem(s, config);
            if (problem == null) {
                return null;
            }
            Thread.sleep(20);
        } while (System.currentTimeMillis() < end);
        return problem;
    }

    private static String problem(Scheduler s, String config) {
        if (s.getTasksSize() != 0) {
            return s.getTasksSize() + " tasks still queued";
        }
        int holding = 0;
        JsonArray executors = s.toJson().getAsJsonArray("executors");
        for (JsonElement e : executors) {
            if (e.getAsJsonObject().get("task").isJsonObject()) {
                holding++;
            }
        }
        if (holding > 0) {
            return holding + " executors still hold a task";
        }
        int count = s.getExecutors().length;
        if (count != minExecutors(config)) {
            return count + " executors, expected " + minExecutors(config);
        }
        return null;
    }

    /**
     * Percentile of a histogram of milliseconds (index = milliseconds, the
     * last slot collects everything above it).
     *
     * @param hist the histogram
     * @param p the percentile, between 0 and 1
     * @return the value in milliseconds
     */
    static int percentile(java.util.concurrent.atomic.AtomicIntegerArray hist, double p) {
        long total = 0;
        for (int i = 0; i < hist.length(); i++) {
            total += hist.get(i);
        }
        if (total == 0) {
            return 0;
        }
        long target = (long) Math.ceil(total * p);
        long seen = 0;
        for (int i = 0; i < hist.length(); i++) {
            seen += hist.get(i);
            if (seen >= target) {
                return i;
            }
        }
        return hist.length() - 1;
    }

    /**
     * Adds a value in milliseconds to a histogram, clamped to its range.
     *
     * @param hist the histogram
     * @param millis the value
     */
    static void record(java.util.concurrent.atomic.AtomicIntegerArray hist, long millis) {
        int i = (int) Math.max(0, Math.min(hist.length() - 1, millis));
        hist.incrementAndGet(i);
    }
}
