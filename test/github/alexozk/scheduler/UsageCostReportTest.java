package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Report of costs that are not bugs but are easy to miss when using the
 * scheduler. It prints the numbers and only fails on values that are clearly
 * broken:
 * <ul>
 * <li>the completed-task log ({@code setLogSize}): every run builds a JSON
 * snapshot of the task while holding the scheduler lock, so any size above 0
 * slows every task down, whatever the size;</li>
 * <li>task listeners: 20 listeners that do nothing;</li>
 * <li>{@link Scheduler#getSchedulerByThread(Thread)} with many schedulers alive:
 * it walks every scheduler and copies its executor threads on each call;</li>
 * <li>the {@code Callable} overloads: {@code execute(counter::incrementAndGet)}
 * (a method that returns a value) picks the blocking {@code Callable} overload,
 * so the caller waits for every task instead of queuing it.</li>
 * </ul>
 */
public class UsageCostReportTest {

    public static void main(String[] args) throws Exception {
        logCost();
        listenerCost();
        lookupCost();
        callableTrap();
        System.out.println("PASS");
    }

    static double burst(Scheduler s, int n) throws Exception {
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            s.execute(() -> {
                done.incrementAndGet();
            });
        }
        while (done.get() < n && System.nanoTime() - t0 < 60_000_000_000L) {
            Thread.sleep(1);
        }
        check(done.get() == n, "only " + done.get() + " of " + n + " tasks ran");
        return (System.nanoTime() - t0) / 1e6;
    }

    static void logCost() throws Exception {
        double off = 0;
        for (int log : new int[]{0, 10, 10_000}) {
            Scheduler s = new Scheduler("Log", 1, log);
            s.start();
            burst(s, 20_000);
            double ms = burst(s, 100_000);
            if (log == 0) {
                off = ms;
            }
            System.out.printf("completed-task log %6d: 100,000 tasks in %4.0f ms (%.1f times the cost without the log)%n",
                    log, ms, ms / off);
            check(ms < off * 10 + 500, "the completed-task log makes tasks more than 10 times slower");
            s.shutdown();
        }
    }

    static void listenerCost() throws Exception {
        double none = 0;
        for (int listeners : new int[]{0, 20}) {
            Scheduler s = new Scheduler("Listeners", 1);
            for (int i = 0; i < listeners; i++) {
                s.addTaskListener(new TaskListenerAdapter() {
                });
            }
            s.start();
            burst(s, 20_000);
            double ms = burst(s, 100_000);
            if (listeners == 0) {
                none = ms;
            }
            System.out.printf("%2d task listeners: 100,000 tasks in %4.0f ms%n", listeners, ms);
            check(ms < none * 10 + 500, "20 empty listeners make tasks more than 10 times slower");
            s.shutdown();
        }
    }

    static void lookupCost() throws Exception {
        List<Scheduler> alive = new ArrayList<>();
        for (int target : new int[]{1, 100, 500}) {
            while (alive.size() < target) {
                Scheduler s = new Scheduler("Lookup-" + alive.size(), 2);
                s.start();
                alive.add(s);
            }
            Thread last = alive.get(alive.size() - 1).getExecutors()[1];
            int calls = 2000;
            long t0 = System.nanoTime();
            for (int i = 0; i < calls; i++) {
                check(Scheduler.getSchedulerByThread(last) == alive.get(alive.size() - 1), "lookup returned the wrong scheduler");
            }
            double us = (System.nanoTime() - t0) / 1e3 / calls;
            System.out.printf("getSchedulerByThread with %3d schedulers alive: %6.1f us per call%n", target, us);
            check(us < 1000, "a lookup takes more than 1 ms");
        }
        for (Scheduler s : alive) {
            s.shutdown();
        }
    }

    static void callableTrap() throws Exception {
        Scheduler s = new Scheduler("Trap", 2);
        s.start();
        AtomicInteger counter = new AtomicInteger();
        int n = 2000;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            s.execute(() -> {
                counter.incrementAndGet(); // block body: Runnable, queued
            });
        }
        double queuedMs = (System.nanoTime() - t0) / 1e6;
        long t1 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            Integer value = s.execute(counter::incrementAndGet); // returns a value: Callable, the caller waits
            check(value != null, "the Callable overload should return the value");
        }
        double blockingMs = (System.nanoTime() - t1) / 1e6;
        System.out.printf("%d x execute(() -> { counter.incrementAndGet(); }) returns at once: %.0f ms; "
                + "%d x execute(counter::incrementAndGet) waits for each task: %.0f ms%n", n, queuedMs, n, blockingMs, blockingMs);
        s.shutdown();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
