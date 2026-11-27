package github.alexozk.scheduler;

import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fixed rate ({@link Scheduler#scheduleAtFixedRate} and
 * {@link Task#setFixedRate(boolean)}):
 * <ul>
 * <li>runs stay on the grid {@code delay + k * interval} even when each run
 * takes a different time;</li>
 * <li>after a run that overruns several intervals, the missed slots are skipped
 * (no burst of catch-up runs) and the grid is kept;</li>
 * <li>the flag is visible in {@code isFixedRate()} and {@code toJson()}, and an
 * interval of 0 is rejected.</li>
 * </ul>
 */
public class FixedRateTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("FixedRate", 1);
        s.start();

        // 1) grid alignment with variable run times
        Random random = new Random(7);
        List<Long> starts = new CopyOnWriteArrayList<>();
        long t0 = TimeSource.now();
        Task grid = s.scheduleAtFixedRate("grid", () -> {
            starts.add(TimeSource.now() - t0);
            sleep(random.nextInt(60));
        }, 100, 100);
        Thread.sleep(2050);
        grid.cancel();
        long worst = 0;
        for (int k = 0; k < starts.size(); k++) {
            long slot = 100 + k * 100L;
            long offset = starts.get(k) - slot;
            worst = Math.max(worst, Math.abs(offset));
            check(offset >= 0 && offset < 50, "run " + k + " should start at ~" + slot + " ms, started at " + starts.get(k));
        }
        check(starts.size() >= 19 && starts.size() <= 20, "should run 20 times in ~2 s, ran " + starts.size());
        check(grid.isFixedRate() && grid.toJson().get("fixed_rate").getAsBoolean(), "isFixedRate() and toJson() should report fixed rate");
        System.out.println("OK   " + starts.size() + " runs stayed on the 100 ms grid (worst offset " + worst + " ms) despite 0-60 ms runs");

        // 2) an overrun skips missed slots instead of bursting
        List<Long> times = new CopyOnWriteArrayList<>();
        long t1 = TimeSource.now();
        Task overrun = s.scheduleAtFixedRate("overrun", () -> {
            times.add(TimeSource.now() - t1);
            if (times.size() == 3) {
                sleep(350); // run #3 (at ~300 ms) ends at ~650 ms: slots 400 and 500 are missed
            }
        }, 100, 100);
        Thread.sleep(1050);
        overrun.cancel();
        System.out.println("run times with one 350 ms overrun: " + times);
        for (int i = 1; i < times.size(); i++) {
            // a run late by less than one interval runs at once, so ~50 ms gaps are fine; a burst would be ~0 ms
            check(times.get(i) - times.get(i - 1) >= 20, "no burst: runs " + (i - 1) + " and " + i + " are only "
                    + (times.get(i) - times.get(i - 1)) + " ms apart: " + times);
        }
        check(times.size() >= 7 && times.size() <= 8, "slots 400 and 500 should be skipped: expected ~8 runs, got " + times.size());
        long last = times.get(times.size() - 1);
        check(last % 100 < 50, "runs after the overrun should be back on the grid, last run at " + last);
        System.out.println("OK   an overrun skips the missed slots and returns to the grid");

        // 3) validation
        try {
            s.scheduleAtFixedRate(() -> { }, 0, 0);
            throw new AssertionError("scheduleAtFixedRate with interval 0 should throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        Task plain = s.scheduleAtInterval(() -> { }, 60_000, 100);
        check(!plain.isFixedRate(), "scheduleAtInterval should use fixed delay");
        check(plain.setFixedRate(true) == plain && plain.isFixedRate(), "setFixedRate() should switch it and return the task");
        plain.cancel();
        System.out.println("OK   validation and flags");

        s.shutdown();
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
