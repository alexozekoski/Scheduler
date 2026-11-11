package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An interval task must keep running on a single executor while rounds of
 * higher-priority jobs keep arriving (8 jobs x 80 ms every second, about 64%
 * of the executor). The jobs run first, so the heartbeat runs in the time left
 * between rounds; it must never wait much longer than one round.
 */
public class IntervalContinuousPressureTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler scheduler = new Scheduler("ContinuousPressure", 1);
        IntervalWatch watch = new IntervalWatch("heartbeat");
        AtomicInteger jobs = new AtomicInteger();
        AtomicInteger rounds = new AtomicInteger();
        scheduler.start();

        scheduler.scheduleAtInterval("heartbeat", () -> watch.mark(0), 0, 250);
        scheduler.scheduleAtInterval("generator", () -> {
            int round = rounds.incrementAndGet();
            for (int i = 0; i < 8; i++) {
                scheduler.schedule("P-" + round + "-" + i, () -> {
                    jobs.incrementAndGet();
                    busyWait(80);
                }, 0, 50);
            }
        }, 1000, 1000);

        Thread.sleep(500);
        watch.resetGaps();
        Thread.sleep(10_000);
        System.out.println(watch.report() + " | rounds=" + rounds + " jobs=" + jobs);
        scheduler.shutdown();

        // the priority jobs take ~640 ms of every second and run first, so the
        // heartbeat runs in the remaining time: about 2 runs per second
        check(watch.maxGap(0) <= 1500, "the heartbeat went " + watch.maxGap(0) + " ms without running (expected < ~1 s)");
        check(watch.runs(0) >= 12, "the heartbeat should run ~2 times per second between the rounds, got " + watch.runs(0) + " in 10 s");
        check(jobs.get() >= (rounds.get() - 1) * 8, "the priority jobs should keep up: " + jobs + " of " + rounds.get() * 8);
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void busyWait(long millis) {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            Thread.onSpinWait();
        }
    }
}
