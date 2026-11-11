package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An interval task must survive a burst of higher-priority tasks on a single
 * executor (the original bug: the interval task disappeared).
 * <p>
 * By design the burst runs first, so the interval task waits while the burst
 * runs (40 tasks x 120 ms = 4.8 s). The test checks that the wait is not
 * longer than that, that every burst task runs and that the interval task
 * resumes at its normal rate afterwards.
 */
public class IntervalPriorityBurstTest {

    static final int BURST = 40;
    static final long WORK = 120;

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler scheduler = new Scheduler("PriorityBurst", 1);
        IntervalWatch watch = new IntervalWatch("victim");
        AtomicInteger priorityRuns = new AtomicInteger();
        scheduler.start();

        scheduler.scheduleAtInterval("victim", () -> watch.mark(0), 0, 200);
        scheduler.schedule("burst", () -> {
            for (int i = 0; i < BURST; i++) {
                scheduler.schedule("high-" + i, () -> {
                    priorityRuns.incrementAndGet();
                    sleep(WORK);
                }, 0, 10);
            }
        }, 1000);

        Thread.sleep(500);
        watch.resetGaps();
        Thread.sleep(6500);
        int runsBefore = watch.runs(0);
        Thread.sleep(2000);
        int runsAfterBurst = watch.runs(0) - runsBefore;
        System.out.println(watch.report() + " | priority runs=" + priorityRuns + " | victim runs in the last 2 s=" + runsAfterBurst);
        scheduler.shutdown();

        long burstTime = BURST * WORK;
        check(priorityRuns.get() == BURST, "every burst task should run: " + priorityRuns + "/" + BURST);
        check(watch.maxGap(0) <= burstTime + 1000,
                "the interval task waited " + watch.maxGap(0) + " ms; the burst only takes " + burstTime + " ms");
        check(runsAfterBurst >= 7, "the interval task should be back to ~10 runs per 2 s after the burst, got " + runsAfterBurst);
        System.out.println("PASS");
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
