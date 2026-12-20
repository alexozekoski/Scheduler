package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Bursts of interval tasks, with one executor, two and four executors and in
 * dynamic mode:
 * <ul>
 * <li>2,000 interval tasks (fixed delay, then fixed rate) scheduled at once:
 * each one runs, goes back to the queue and runs again, close to its
 * rhythm;</li>
 * <li>no run overlaps another run of the same task, no run starts before its
 * interval and no task runs more often than its interval allows (no
 * duplicate runs);</li>
 * <li>after cancel nothing runs again, the queue is empty, no executor is left
 * holding a task and a dynamic pool shrinks back to its minimum;</li>
 * <li>dynamic: 500 interval tasks that each block 20 ms every 100 ms, so about
 * 100 must run at the same time. Without a limit the pool grows and every
 * task keeps its rhythm; with a limit of 8 the tasks run late but stay
 * correct.</li>
 * </ul>
 */
public class IntervalBurstTest {

    public static void main(String[] args) throws Exception {
        for (String config : TestConfigs.ALL) {
            burst(config, 2000, 100, 0, false, 2000);
            burst(config, 2000, 100, 0, true, 2000);
        }
        burst(TestConfigs.DYNAMIC, 500, 100, 20, false, 2000);
        burst(TestConfigs.DYNAMIC, 500, 100, 20, true, 2000);
        // 8 executors run 400 blocking runs per second: one round of the 500 tasks takes ~1.25 s
        burst(TestConfigs.DYNAMIC_LIMITED, 500, 100, 20, false, 4000);
        System.out.println("PASS");
    }

    /**
     * State of one interval task.
     */
    static final class Track {

        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger running = new AtomicInteger();
        volatile long anchor;
        volatile long lastRun;
    }

    static void burst(String config, int n, long interval, long work, boolean fixedRate, long durationMs) throws Exception {
        Scheduler s = TestConfigs.create(config, "IntervalBurst");
        AtomicInteger overlaps = new AtomicInteger();
        AtomicInteger early = new AtomicInteger();
        AtomicIntegerArray lateness = new AtomicIntegerArray(1001);
        Track[] tracks = new Track[n];
        List<Task> tasks = new ArrayList<>(n);
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            Track tr = new Track();
            tracks[i] = tr;
            Task task = s.createUnscheduledTask(self -> {
                long now = TimeSource.now();
                if (tr.running.incrementAndGet() > 1) {
                    overlaps.incrementAndGet();
                }
                tr.lastRun = now;
                int run = tr.runs.incrementAndGet();
                if (run == 1) {
                    tr.anchor = self.getStart(); // scheduling time: where the fixed rate grid starts
                } else {
                    if (run == 2 && !fixedRate) {
                        tr.anchor = self.getStart(); // fixed delay: the scheduler's start of the first run
                    }
                    // getStart() is the start of the previous run: the next one is due an interval later
                    long since = now - self.getStart();
                    if (since < interval) {
                        early.incrementAndGet();
                    }
                    TestConfigs.record(lateness, since - interval);
                }
                if (work > 0) {
                    sleep(work);
                }
                tr.running.decrementAndGet();
            });
            task.setInterval(interval);
            task.setFixedRate(fixedRate);
            task.schedule();
            tasks.add(task);
        }
        double submitMs = (System.nanoTime() - t0) / 1e6;
        Thread.sleep(durationMs);
        for (Task t : tasks) {
            t.cancel();
        }
        Thread.sleep(300); // a run that had already started may finish
        int[] snapshot = new int[n];
        long total = 0;
        int min = Integer.MAX_VALUE;
        int tooMany = 0;
        for (int i = 0; i < n; i++) {
            snapshot[i] = tracks[i].runs.get();
            total += snapshot[i];
            min = Math.min(min, snapshot[i]);
            // run k (from 1) starts at least k - 1 intervals after the anchor: the scheduler's
            // start of the first run (fixed delay) or the scheduling time (fixed rate, whose grid
            // starts there). The last run's body time is never earlier than its start
            if (snapshot[i] > 1 && snapshot[i] > 1 + (tracks[i].lastRun - tracks[i].anchor) / interval) {
                tooMany++;
            }
        }
        Thread.sleep(300);
        int ranAfterCancel = 0;
        for (int i = 0; i < n; i++) {
            if (tracks[i].runs.get() != snapshot[i]) {
                ranAfterCancel++;
            }
        }
        String quiet = TestConfigs.awaitQuiet(s, config, 3000);
        double ideal = (double) durationMs / interval;
        double avg = (double) total / n;
        System.out.printf("%-21s %d x every %d ms%s%s: submit %.0f ms, runs avg %.1f (ideal ~%.0f) min %d, late p50 %d ms p99 %d ms,"
                + " overlaps %d, early %d, too many %d, after cancel %d, peak %d executors%n",
                config, n, interval, work > 0 ? " blocking " + work + " ms" : "", fixedRate ? " (fixed rate)" : "",
                submitMs, avg, ideal, min, TestConfigs.percentile(lateness, 0.5), TestConfigs.percentile(lateness, 0.99),
                overlaps.get(), early.get(), tooMany, ranAfterCancel, s.getPeakExecutors());
        String what = config + ", " + n + " interval tasks" + (fixedRate ? " (fixed rate)" : "") + (work > 0 ? " blocking" : "");
        check(overlaps.get() == 0, what + ": two runs of the same task overlapped " + overlaps.get() + " times");
        check(early.get() == 0, what + ": " + early.get() + " runs started before their interval");
        check(tooMany == 0, what + ": " + tooMany + " tasks ran more often than the interval allows");
        check(min >= 2, what + ": every task should run, go back to the queue and run again; one ran only " + min + " times");
        check(ranAfterCancel == 0, what + ": " + ranAfterCancel + " tasks ran after being canceled");
        check(quiet == null, what + ": the scheduler did not settle after the burst: " + quiet);
        boolean keepsRhythm = !(work > 0 && config.equals(TestConfigs.DYNAMIC_LIMITED));
        if (keepsRhythm) {
            check(avg >= ideal * 0.7, what + ": tasks fell behind, " + String.format("%.1f", avg) + " runs on average of ~" + (int) ideal);
        }
        s.shutdown();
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
