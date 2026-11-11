package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An interval task must keep running on three executors while a flood of
 * high-priority jobs arrives every 500 ms (16 jobs x 80 ms, about 85% of the
 * three executors). The flood runs first, so the pulse runs in the gaps; it
 * must never wait much longer than one flood.
 */
public class IntervalPriorityFloodTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler scheduler = new Scheduler("PriorityFlood", 3);
        IntervalWatch watch = new IntervalWatch("pulse");
        AtomicInteger jobs = new AtomicInteger();
        AtomicInteger rounds = new AtomicInteger();
        scheduler.start();

        scheduler.scheduleAtInterval("pulse", () -> watch.mark(0), 0, 150);
        scheduler.scheduleAtInterval("flood", () -> {
            int round = rounds.incrementAndGet();
            for (int i = 0; i < 16; i++) {
                scheduler.schedule("flood-" + round + "-" + i, () -> {
                    jobs.incrementAndGet();
                    spin(80);
                }, 0, 100);
            }
        }, 500, 500);

        Thread.sleep(500);
        watch.resetGaps();
        Thread.sleep(10_000);
        System.out.println(watch.report() + " | rounds=" + rounds + " jobs=" + jobs);
        scheduler.shutdown();

        // each flood keeps the three executors busy for ~430 ms of every 500 ms
        // and runs first, so the pulse runs in the gaps: about 2 runs per second
        check(watch.maxGap(0) <= 1500, "the pulse went " + watch.maxGap(0) + " ms without running (expected < ~1 s)");
        check(watch.runs(0) >= 12, "the pulse should run ~2 times per second between floods, got " + watch.runs(0) + " in 10 s");
        check(jobs.get() >= (rounds.get() - 1) * 16, "the flood jobs should keep up: " + jobs + " of " + rounds.get() * 16);
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void spin(long millis) {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            Thread.onSpinWait();
        }
    }
}
