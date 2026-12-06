package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Very large bursts, with one executor, two and four executors and in dynamic
 * mode:
 * <ul>
 * <li>1,000,000 tasks sent with {@code execute()} from two threads as fast as
 * possible: every task runs exactly once, the throughput is measured, and the
 * dynamic mode does not start one thread per queued task (the pool stays
 * small because the tasks are short);</li>
 * <li>20,000 interval tasks every 500 ms for about 2 seconds: each runs again
 * and again, never early, never overlapping, and nothing runs after
 * cancel;</li>
 * <li>afterwards the queue is empty, no executor holds a task and a dynamic
 * pool is back to its minimum.</li>
 * </ul>
 * The burst size can be changed: {@code java ... BigBurstTest 5000000}.
 */
public class BigBurstTest {

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 1_000_000;
        for (String config : TestConfigs.ALL) {
            oneShots(config, n);
            intervals(config, 20_000, 500);
        }
        System.out.println("PASS");
    }

    static void oneShots(String config, int n) throws Exception {
        Scheduler s = TestConfigs.create(config, "BigBurst");
        AtomicIntegerArray runs = new AtomicIntegerArray(n);
        AtomicLong done = new AtomicLong();
        int producers = 2;
        long t0 = System.nanoTime();
        Thread[] threads = new Thread[producers];
        for (int p = 0; p < producers; p++) {
            final int first = p;
            threads[p] = new Thread(() -> {
                for (int i = first; i < n; i += producers) {
                    final int id = i;
                    s.execute(self -> {
                        runs.incrementAndGet(id);
                        done.incrementAndGet();
                    });
                }
            });
            threads[p].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        double sendMs = (System.nanoTime() - t0) / 1e6;
        long deadline = System.currentTimeMillis() + 120_000;
        while (done.get() < n && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(200); // a repeated run would show up
        int lost = 0;
        int repeated = 0;
        for (int i = 0; i < n; i++) {
            int c = runs.get(i);
            lost += c == 0 ? 1 : 0;
            repeated += c > 1 ? 1 : 0;
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 5000);
        System.out.printf("%-21s %,d tasks from 2 threads: sent in %.0f ms, all done in %.0f ms (%.0fk tasks/s); lost %d, repeated %d;"
                + " peak %d executors, %d started%n",
                config, n, sendMs, ms, n / ms, lost, repeated, s.getPeakExecutors(), s.getTemporaryExecutorsStarted());
        check(lost == 0, config + ": " + lost + " tasks never ran");
        check(repeated == 0, config + ": " + repeated + " tasks ran more than once");
        check(quiet == null, config + ": the scheduler did not settle after the burst: " + quiet);
        if (TestConfigs.isDynamic(config)) {
            // short tasks: extra threads cannot make the queue drain faster, so the pool must stay small
            check(s.getPeakExecutors() <= 64, config + ": a burst of short tasks started " + s.getPeakExecutors() + " executors");
        }
        s.shutdown();
    }

    static void intervals(String config, int n, long interval) throws Exception {
        Scheduler s = TestConfigs.create(config, "BigIntervals");
        AtomicIntegerArray runs = new AtomicIntegerArray(n);
        AtomicIntegerArray running = new AtomicIntegerArray(n);
        AtomicInteger early = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicIntegerArray late = new AtomicIntegerArray(1001);
        List<Task> tasks = new ArrayList<>(n);
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            final int id = i;
            Task t = s.createUnscheduledTask(self -> {
                if (running.incrementAndGet(id) > 1) {
                    overlaps.incrementAndGet();
                }
                if (runs.incrementAndGet(id) > 1) {
                    long since = TimeSource.now() - self.getStart();
                    if (since < interval) {
                        early.incrementAndGet();
                    }
                    TestConfigs.record(late, since - interval);
                }
                running.decrementAndGet(id);
            }, 0, interval);
            t.schedule();
            tasks.add(t);
        }
        double sendMs = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(2200);
        for (Task t : tasks) {
            t.cancel();
        }
        Thread.sleep(300);
        int[] snapshot = new int[n];
        int min = Integer.MAX_VALUE;
        long total = 0;
        for (int i = 0; i < n; i++) {
            snapshot[i] = runs.get(i);
            min = Math.min(min, snapshot[i]);
            total += snapshot[i];
        }
        Thread.sleep(300);
        int after = 0;
        for (int i = 0; i < n; i++) {
            after += runs.get(i) != snapshot[i] ? 1 : 0;
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 5000);
        System.out.printf("%-21s %,d interval tasks every %d ms: scheduled in %.0f ms, %,d runs (min %d per task), late p99 %d ms;"
                + " early %d, overlaps %d, after cancel %d; peak %d executors%n",
                config, n, interval, sendMs, total, min, TestConfigs.percentile(late, 0.99), early.get(), overlaps.get(), after,
                s.getPeakExecutors());
        check(min >= 3, config + ": every interval task should run at least 3 times in 2.2 s, one ran " + min);
        check(early.get() == 0, config + ": " + early.get() + " runs started before their interval");
        check(overlaps.get() == 0, config + ": runs of the same task overlapped " + overlaps.get() + " times");
        check(after == 0, config + ": " + after + " tasks ran after being canceled");
        check(quiet == null, config + ": the scheduler did not settle: " + quiet);
        s.shutdown();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
