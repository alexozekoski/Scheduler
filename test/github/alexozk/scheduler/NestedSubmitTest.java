package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Tasks that ask for more tasks while they are running, with one executor,
 * two and four executors and in dynamic mode:
 * <ul>
 * <li>2,000 parents in two waves (the second arrives while the first is
 * running); each parent, from inside its body, asks for 5 tasks to run now, 3
 * delayed tasks, 1 interval task that cancels itself on its third run and 1
 * task that asks for another one: every child runs exactly once (the interval
 * child exactly 3 times), none early, none overlapping;</li>
 * <li>a binary fan-out where each task schedules two more, 32,767 tasks in
 * all: every one runs exactly once;</li>
 * <li>a parent that waits for a child from inside its body: in dynamic mode
 * the scheduler adds an executor so the child runs (300 parents at once); with
 * a single executor the wait is rejected instead of deadlocking.</li>
 * </ul>
 */
public class NestedSubmitTest {

    static final int PARENTS = 2000;
    static final int NOW_CHILDREN = 5;
    static final int DELAYED_CHILDREN = 3;
    static final int SLOTS = NOW_CHILDREN + DELAYED_CHILDREN + 1 + 2; // + interval child + chain child + grandchild
    static final int INTERVAL_RUNS = 3;

    public static void main(String[] args) throws Exception {
        for (String config : TestConfigs.ALL) {
            parentsWithChildren(config);
            fanOut(config, 14);
            waitForChild(config);
        }
        System.out.println("PASS");
    }

    static void parentsWithChildren(String config) throws Exception {
        Scheduler s = TestConfigs.create(config, "Nested");
        AtomicIntegerArray parentRuns = new AtomicIntegerArray(PARENTS);
        AtomicIntegerArray childRuns = new AtomicIntegerArray(PARENTS * SLOTS);
        AtomicIntegerArray running = new AtomicIntegerArray(PARENTS);
        AtomicInteger early = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger(); // child runs that complete a child (interval: its last run)
        long t0 = System.nanoTime();
        for (int wave = 0; wave < 2; wave++) {
            for (int i = wave * PARENTS / 2; i < (wave + 1) * PARENTS / 2; i++) {
                final int p = i;
                s.execute(self -> {
                    parentRuns.incrementAndGet(p);
                    int base = p * SLOTS;
                    for (int k = 0; k < NOW_CHILDREN; k++) {
                        final int c = base + k;
                        s.execute(child -> {
                            childRuns.incrementAndGet(c);
                            finished.incrementAndGet();
                        });
                    }
                    for (int k = 0; k < DELAYED_CHILDREN; k++) {
                        final int c = base + NOW_CHILDREN + k;
                        final long delay = 20 + 40 * k;
                        s.schedule(child -> {
                            if (TimeSource.now() - child.getStart() < delay) {
                                early.incrementAndGet();
                            }
                            childRuns.incrementAndGet(c);
                            finished.incrementAndGet();
                        }, delay);
                    }
                    final int ci = base + NOW_CHILDREN + DELAYED_CHILDREN;
                    Task interval = s.createUnscheduledTask(child -> {
                        if (running.incrementAndGet(p) > 1) {
                            overlaps.incrementAndGet();
                        }
                        int n = childRuns.incrementAndGet(ci);
                        if (n > 1 && TimeSource.now() - child.getStart() < 30) {
                            early.incrementAndGet();
                        }
                        if (n == INTERVAL_RUNS) {
                            child.cancel(); // from inside its own body: this run finishes, no more runs
                            finished.incrementAndGet();
                        }
                        running.decrementAndGet(p);
                    }, 0, 30);
                    interval.schedule();
                    final int chain = ci + 1;
                    s.execute(child -> {
                        childRuns.incrementAndGet(chain);
                        finished.incrementAndGet();
                        s.execute(grandchild -> {
                            childRuns.incrementAndGet(chain + 1);
                            finished.incrementAndGet();
                        });
                    });
                });
            }
            Thread.sleep(20); // the second wave arrives while the first is running
        }
        int expected = PARENTS * (NOW_CHILDREN + DELAYED_CHILDREN + 1 + 2);
        long deadline = System.currentTimeMillis() + 60_000;
        while (finished.get() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(300); // a repeated run, or an interval run after its cancel, would show up
        int lost = 0;
        int repeated = 0;
        for (int p = 0; p < PARENTS; p++) {
            if (parentRuns.get(p) != 1) {
                lost += parentRuns.get(p) == 0 ? 1 : 0;
                repeated += parentRuns.get(p) > 1 ? 1 : 0;
            }
            for (int k = 0; k < SLOTS; k++) {
                int n = childRuns.get(p * SLOTS + k);
                int want = k == NOW_CHILDREN + DELAYED_CHILDREN ? INTERVAL_RUNS : 1;
                lost += n < want ? 1 : 0;
                repeated += n > want ? 1 : 0;
            }
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 3000);
        System.out.printf("%-21s %d parents asking for %d children each while running: done in %.0f ms; lost %d, repeated %d,"
                + " early %d, overlaps %d; peak %d executors%n",
                config, PARENTS, SLOTS, ms, lost, repeated, early.get(), overlaps.get(), s.getPeakExecutors());
        check(lost == 0, config + ": " + lost + " parents or children did not run (or the interval child ran fewer than 3 times)");
        check(repeated == 0, config + ": " + repeated + " parents or children ran too many times");
        check(early.get() == 0, config + ": " + early.get() + " children ran before their delay or interval");
        check(overlaps.get() == 0, config + ": interval children overlapped " + overlaps.get() + " times");
        check(quiet == null, config + ": the scheduler did not settle: " + quiet);
        s.shutdown();
    }

    static void fanOut(String config, int depth) throws Exception {
        Scheduler s = TestConfigs.create(config, "FanOut");
        int total = (1 << (depth + 1)) - 1;
        AtomicIntegerArray seen = new AtomicIntegerArray(total);
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        spawn(s, 0, depth, seen, done);
        long deadline = System.currentTimeMillis() + 60_000;
        while (done.get() < total && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(200);
        int lost = 0;
        int repeated = 0;
        for (int i = 0; i < total; i++) {
            lost += seen.get(i) == 0 ? 1 : 0;
            repeated += seen.get(i) > 1 ? 1 : 0;
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 3000);
        System.out.printf("%-21s fan-out of %d tasks (each schedules two): %.0f ms (%.0fk tasks/s); lost %d, repeated %d; peak %d executors%n",
                config, total, ms, total / ms, lost, repeated, s.getPeakExecutors());
        check(lost == 0, config + ": " + lost + " fan-out tasks did not run");
        check(repeated == 0, config + ": " + repeated + " fan-out tasks ran more than once");
        check(quiet == null, config + ": the scheduler did not settle: " + quiet);
        s.shutdown();
    }

    static void spawn(Scheduler s, int node, int depth, AtomicIntegerArray seen, AtomicInteger done) {
        s.execute(self -> {
            seen.incrementAndGet(node);
            if (depth > 0) {
                spawn(s, node * 2 + 1, depth - 1, seen, done);
                spawn(s, node * 2 + 2, depth - 1, seen, done);
            }
            done.incrementAndGet();
        });
    }

    static void waitForChild(String config) throws Exception {
        boolean warnings = Scheduler.SHOW_WARNINGS;
        Scheduler.SHOW_WARNINGS = false;
        try {
            Scheduler s = TestConfigs.create(config, "WaitChild");
            if (config.equals(TestConfigs.ONE)) {
                AtomicInteger rejected = new AtomicInteger();
                Task parent = s.execute(self -> {
                    Task child = s.execute(c -> {
                    });
                    try {
                        child.get(2000);
                    } catch (RejectedExecutionException ex) {
                        rejected.incrementAndGet();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
                parent.get(5000);
                System.out.printf("%-21s waiting for a child from inside a task: rejected (%d), no deadlock%n", config, rejected.get());
                check(parent.isCompleted(), config + ": the parent should finish instead of deadlocking");
                check(rejected.get() == 1, config + ": waiting on the only executor should be rejected");
            } else if (TestConfigs.isDynamic(config)) {
                int n = config.equals(TestConfigs.DYNAMIC) ? 300 : 6; // the limit of 8 allows 7 waiting parents at most
                AtomicInteger ok = new AtomicInteger();
                List<Task> parents = new ArrayList<>();
                long t0 = System.nanoTime();
                for (int i = 0; i < n; i++) {
                    parents.add(s.execute(self -> {
                        Task child = s.execute(c -> sleep(2));
                        try {
                            child.get(10_000);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                        if (child.isCompleted()) {
                            ok.incrementAndGet();
                        }
                    }));
                }
                for (Task p : parents) {
                    p.get(20_000);
                }
                double ms = (System.nanoTime() - t0) / 1e6;
                String quiet = TestConfigs.awaitQuiet(s, config, 3000);
                System.out.printf("%-21s %d parents waiting for a child from inside their body: %.0f ms, %d children done; peak %d executors%n",
                        config, n, ms, ok.get(), s.getPeakExecutors());
                check(ok.get() == n, config + ": only " + ok.get() + " of " + n + " children ran while their parents waited");
                check(quiet == null, config + ": the scheduler did not settle: " + quiet);
            }
            // with 2 or 4 fixed executors, parents that wait can occupy every executor: a known deadlock risk (warned at run time)
            s.shutdown();
        } finally {
            Scheduler.SHOW_WARNINGS = warnings;
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
