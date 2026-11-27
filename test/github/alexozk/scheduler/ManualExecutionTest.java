package github.alexozk.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manual runs with {@link Task#execute()}:
 * <ul>
 * <li>a canceled task does not run;</li>
 * <li>a task never scheduled runs once on the calling thread and is not
 * queued;</li>
 * <li>a queued one-shot task run manually does not run again;</li>
 * <li>an interval task with fixed delay counts its next run from the manual
 * run; with fixed rate it keeps its schedule;</li>
 * <li>concurrent manual runs never overlap.</li>
 * </ul>
 */
public class ManualExecutionTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Manual", 2);
        s.start();

        AtomicInteger canceledRuns = new AtomicInteger();
        Task canceled = s.schedule(() -> {
            canceledRuns.incrementAndGet(); // block body: a value-returning lambda would pick the blocking Callable overload
        }, 60_000);
        canceled.cancel();
        canceled.execute();
        check(canceledRuns.get() == 0, "a canceled task must not run manually");
        System.out.println("OK   execute() on a canceled task does nothing");

        Thread[] ranOn = new Thread[1];
        Task fresh = s.createUnscheduledTask(() -> ranOn[0] = Thread.currentThread());
        fresh.execute();
        check(ranOn[0] == Thread.currentThread(), "a manual run should happen on the calling thread");
        check(fresh.getExecutions() == 1 && fresh.isCompleted(), "the never-scheduled task should run once and complete");
        check(!fresh.isScheduled() && s.getTasksSize() == 0, "a manual run must not put the task in the queue");
        System.out.println("OK   execute() on a never-scheduled task runs it once, without queuing it");

        Task queued = s.schedule("queued", () -> { }, 300);
        queued.execute();
        Thread.sleep(500);
        check(queued.getExecutions() == 1 && queued.isCompleted(), "a queued one-shot task run manually must not run again, ran " + queued.getExecutions());
        System.out.println("OK   a queued one-shot task run manually does not run again");

        List<Long> delayRuns = runWithManualAt1500(s, false);
        List<Long> rateRuns = runWithManualAt1500(s, true);
        System.out.println("scheduled runs (ms) with a manual run at ~1500: fixed delay=" + delayRuns + ", fixed rate=" + rateRuns);
        check(delayRuns.size() >= 2 && delayRuns.get(1) >= 2400, "fixed delay: the next run should be counted from the manual run (~2500 ms), got " + delayRuns);
        check(rateRuns.size() >= 2 && rateRuns.get(1) >= 1950 && rateRuns.get(1) < 2200, "fixed rate: the next run should stay at ~2000 ms, got " + rateRuns);
        System.out.println("OK   manual run: fixed delay restarts the interval, fixed rate keeps the grid");

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        Task shared = s.createUnscheduledTask(() -> {
            if (inFlight.incrementAndGet() > 1) {
                overlaps.incrementAndGet();
            }
            sleep(20);
            inFlight.decrementAndGet();
        });
        Thread[] callers = new Thread[8];
        for (int i = 0; i < callers.length; i++) {
            callers[i] = new Thread(shared::execute);
            callers[i].start();
        }
        for (Thread t : callers) {
            t.join(5000);
        }
        check(overlaps.get() == 0, "concurrent manual runs must not overlap, overlaps=" + overlaps);
        check(shared.getExecutions() == 8, "every manual run should happen, ran " + shared.getExecutions());
        System.out.println("OK   8 concurrent manual runs ran one at a time");

        s.shutdown();
        System.out.println("PASS");
    }

    /**
     * Interval 1000 ms, first run at 1000 ms, a manual run at ~1500 ms; returns
     * the times of the scheduled runs.
     */
    private static List<Long> runWithManualAt1500(Scheduler s, boolean fixedRate) throws InterruptedException {
        List<Long> scheduledRuns = new CopyOnWriteArrayList<>();
        long t0 = TimeSource.now();
        Task t = s.createUnscheduledTask(() -> {
            if (s.isCurrentThreadExecutor()) { // scheduled runs only; the manual run happens on this thread
                scheduledRuns.add(TimeSource.now() - t0);
            }
        }, 1000, 1000).setFixedRate(fixedRate);
        t.schedule();
        Thread.sleep(1500);
        t.execute(); // manual run, on this (non-executor) thread: not recorded
        Thread.sleep(1200);
        t.cancel();
        return scheduledRuns;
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
