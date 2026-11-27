package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drift of interval tasks over many runs.
 * <ul>
 * <li>Fixed delay (the default) counts each interval from the actual start of
 * the previous run, so every small start delay adds up: the average period is
 * never shorter than the interval and is usually a bit longer. How much longer
 * depends on the operating system's timer (about 1% on Linux; on Windows the
 * timer granularity of ~15 ms can stretch a 20 ms interval a lot).</li>
 * <li>Fixed rate keeps runs on a grid, so the number of runs matches the
 * elapsed time and the delays do not add up.</li>
 * </ul>
 * The test prints the measured numbers for both modes.
 */
public class IntervalDriftTest {

    static final long INTERVAL = 20;
    static final long DURATION = 5000;

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Drift", 1);
        s.start();

        long[] delay = measure(s, false);
        long[] rate = measure(s, true);
        s.shutdown();

        long ideal = DURATION / INTERVAL;
        double delayPeriod = (delay[2] - delay[1]) / (double) (delay[0] - 1);
        double ratePeriod = (rate[2] - rate[1]) / (double) (rate[0] - 1);
        System.out.printf("interval %d ms for %d ms (ideal %d runs)%n", INTERVAL, DURATION, ideal);
        System.out.printf("  fixed delay: %d runs, average period %.2f ms, drift %+.1f%%%n", delay[0], delayPeriod, (delayPeriod / INTERVAL - 1) * 100);
        System.out.printf("  fixed rate : %d runs, average period %.2f ms, drift %+.1f%%%n", rate[0], ratePeriod, (ratePeriod / INTERVAL - 1) * 100);

        check(delayPeriod >= INTERVAL - 0.05, "fixed delay must never run faster than the interval, average " + delayPeriod + " ms");
        check(delayPeriod < INTERVAL * 2.5, "fixed delay period is far too long: " + delayPeriod + " ms");
        check(Math.abs(ratePeriod - INTERVAL) <= INTERVAL * 0.03, "fixed rate should average the interval (+-3%), got " + ratePeriod + " ms");
        check(rate[0] >= ideal * 0.97 && rate[0] <= ideal + 1, "fixed rate should run ~" + ideal + " times, ran " + rate[0]);
        System.out.println("PASS");
    }

    /**
     * @return {runs, first run time, last run time}
     */
    private static long[] measure(Scheduler s, boolean fixedRate) throws InterruptedException {
        AtomicInteger runs = new AtomicInteger();
        long[] times = {0, 0};
        Task t = s.createUnscheduledTask(() -> {
            long now = TimeSource.now();
            if (runs.getAndIncrement() == 0) {
                times[0] = now;
            }
            times[1] = now;
        }, 0, INTERVAL).setFixedRate(fixedRate);
        t.schedule();
        Thread.sleep(DURATION);
        t.cancel();
        Thread.sleep(50);
        return new long[]{runs.get(), times[0], times[1]};
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
