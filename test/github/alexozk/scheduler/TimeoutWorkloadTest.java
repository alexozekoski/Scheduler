package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A realistic "global timeouts" workload: 50,000 long timeouts pending, four
 * threads constantly adding a timeout and canceling it shortly after (the
 * operation finished in time), and 20 interval tasks (fixed delay and fixed
 * rate) that must keep running on time meanwhile.
 * <p>
 * Checks that the interval tasks are re-inserted correctly after every run
 * (they keep their rate and their next run is never more than one interval
 * away), that the timeout churn does not starve them, and that the queue is
 * left with exactly the interval tasks at the end (nothing leaks).
 */
public class TimeoutWorkloadTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Timeouts", 2);
        s.start();

        List<Task> background = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) {
            background.add(s.schedule(() -> { }, 600_000 + i));
        }

        String[] names = new String[20];
        for (int i = 0; i < names.length; i++) {
            names[i] = "iv" + i;
        }
        IntervalWatch watch = new IntervalWatch(names);
        List<Task> intervals = new ArrayList<>();
        long[] periods = new long[names.length];
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            periods[i] = 20 + i * 5;
            Task t = s.createUnscheduledTask(names[i], () -> watch.mark(index), 0, periods[i]).setFixedRate(i % 2 == 1);
            t.schedule();
            intervals.add(t);
        }
        Thread.sleep(300);
        watch.resetGaps();

        AtomicLong ops = new AtomicLong();
        long end = System.currentTimeMillis() + 5000;
        List<Thread> producers = new ArrayList<>();
        for (int p = 0; p < 4; p++) {
            Thread t = new Thread(() -> {
                List<Task> inFlight = new ArrayList<>();
                while (System.currentTimeMillis() < end) {
                    inFlight.add(s.schedule(() -> { }, 30_000)); // the timeout of an operation
                    if (inFlight.size() >= 50) {                 // operations finish: cancel their timeouts
                        for (Task timeout : inFlight) {
                            timeout.cancel();
                        }
                        inFlight.clear();
                    }
                    ops.incrementAndGet();
                }
                for (Task timeout : inFlight) {
                    timeout.cancel();
                }
            }, "producer-" + p);
            producers.add(t);
            t.start();
        }

        long reinsertionErrors = 0;
        while (System.currentTimeMillis() < end) {
            for (int i = 0; i < intervals.size(); i++) {
                // after each run an interval task is re-inserted at its next run: never further than one interval away
                if (intervals.get(i).getDelaySystemTime() > periods[i]) {
                    reinsertionErrors++;
                }
            }
            Thread.sleep(10);
        }
        for (Thread t : producers) {
            t.join();
        }

        System.out.printf("%,d timeouts added and canceled in 5 s (%,d per second) with 50,000 pending%n", ops.get(), ops.get() / 5);
        System.out.println(watch.report());
        for (int i = 0; i < names.length; i++) {
            long expected = 5000 / periods[i];
            check(watch.runs(i) >= expected * 0.8, names[i] + " (every " + periods[i] + " ms) ran " + watch.runs(i) + " times, expected ~" + expected);
            check(watch.maxGap(i) <= periods[i] + 250, names[i] + " (every " + periods[i] + " ms) went " + watch.maxGap(i) + " ms without running");
        }
        check(reinsertionErrors == 0, reinsertionErrors + " sample(s) found an interval task due further than one interval away");
        check(ops.get() > 20_000, "the timeout churn is far too slow: " + ops.get() + " operations in 5 s");

        for (Task t : background) {
            t.cancel();
        }
        check(s.getTasksSize() == 20 && s.getIntervalTasksSize() == 20,
                "only the 20 interval tasks should remain after canceling every timeout, found " + s.getTasksSize());
        s.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
