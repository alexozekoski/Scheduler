package github.alexozk.scheduler;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link Task#get()} and its variants: waiting for completion, timing out
 * silently, returning after the next run of an interval task, returning at
 * once for a finished task, and the protection against waiting from the only
 * executor thread.
 */
public class TaskGetTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler s = new Scheduler("Get");
        s.start();

        Task slow = s.schedule(() -> sleep(200), 100);
        long t0 = System.currentTimeMillis();
        slow.get();
        long waited = System.currentTimeMillis() - t0;
        check(slow.isCompleted(), "get() should return only after the task completed");
        check(waited >= 250, "get() returned too early: " + waited + " ms");
        System.out.println("OK   get() waits for completion (" + waited + " ms)");

        Task later = s.schedule(() -> { }, 2000);
        t0 = System.currentTimeMillis();
        later.get(300);
        waited = System.currentTimeMillis() - t0;
        check(!later.isCompleted(), "the task should not be completed after a 300 ms get()");
        check(waited >= 290 && waited < 1000, "get(300) should return after ~300 ms, took " + waited + " ms");
        t0 = System.currentTimeMillis();
        later.get(1, TimeUnit.SECONDS);
        check(!later.isCompleted() && System.currentTimeMillis() - t0 >= 990, "get(1, SECONDS) should wait ~1 s");
        later.cancel();
        System.out.println("OK   get(timeout) returns silently on timeout");

        t0 = System.currentTimeMillis();
        slow.get(5000);
        check(System.currentTimeMillis() - t0 < 50, "get() on a completed task should return at once");
        later.get(5000);
        System.out.println("OK   get() returns at once for completed or canceled tasks");

        Task interval = s.scheduleAtInterval(() -> { }, 0, 300);
        Thread.sleep(50);
        long before = interval.getExecutions();
        interval.get(3000);
        check(interval.getExecutions() == before + 1, "get() on an interval task should return after its next run: "
                + before + " -> " + interval.getExecutions());
        interval.cancel();
        System.out.println("OK   get() on an interval task returns after the next run");

        AtomicReference<Throwable> rejected = new AtomicReference<>();
        Task other = s.schedule(() -> { }, 5000);
        s.execute(() -> {
            try {
                other.get();
            } catch (Throwable ex) {
                rejected.set(ex);
            }
        }).get(3000);
        check(rejected.get() instanceof RejectedExecutionException,
                "waiting from the only executor should throw RejectedExecutionException, got " + rejected.get());
        System.out.println("OK   get() from the single executor thread is rejected");
        s.shutdown();

        Scheduler multi = new Scheduler("GetMulti", 2);
        multi.start();
        Task target = multi.schedule(() -> { }, 100);
        AtomicReference<Boolean> released = new AtomicReference<>(false);
        multi.execute(() -> {
            try {
                target.get();
                released.set(target.isCompleted());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }).get(3000);
        multi.shutdown();
        check(released.get(), "with 2 executors, an executor may wait for a task on the other one");
        System.out.println("OK   get() from an executor works with 2 executors");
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
