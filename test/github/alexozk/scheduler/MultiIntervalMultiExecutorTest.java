package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Five interval tasks that together need more than three executors, plus a
 * burst of priority work, on a three-executor scheduler. The scheduler is
 * overloaded on purpose: every interval task must still keep running (no task
 * starves for long or disappears).
 */
public class MultiIntervalMultiExecutorTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler scheduler = new Scheduler("MultiIntervalMulti", 3);
        IntervalWatch watch = new IntervalWatch("A", "B", "C", "D", "E");
        long[] intervals = {250, 400, 550, 700, 900};
        long[] work = {250, 400, 550, 700, 900};
        AtomicInteger priorityRuns = new AtomicInteger();
        scheduler.start();

        for (int i = 0; i < watch.size(); i++) {
            final int index = i;
            scheduler.scheduleAtInterval("Interval " + watch.name(i), () -> {
                watch.mark(index);
                spin(work[index]);
            }, 0, intervals[i]);
        }
        scheduler.schedule("burst", () -> {
            for (int i = 0; i < 30; i++) {
                scheduler.schedule("priority-" + i, () -> {
                    priorityRuns.incrementAndGet();
                    spin(90);
                }, 0, 50);
            }
        }, 1500);

        Thread.sleep(500);
        watch.resetGaps();
        Thread.sleep(11_500);
        System.out.println(watch.report() + " | priority runs=" + priorityRuns);
        scheduler.shutdown();

        check(priorityRuns.get() == 30, "every priority task should run: " + priorityRuns + "/30");
        for (int i = 0; i < watch.size(); i++) {
            check(watch.maxGap(i) <= 5000, "interval " + watch.name(i) + " went " + watch.maxGap(i) + " ms without running");
            check(watch.runs(i) >= 4, "interval " + watch.name(i) + " ran only " + watch.runs(i) + " times");
        }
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
