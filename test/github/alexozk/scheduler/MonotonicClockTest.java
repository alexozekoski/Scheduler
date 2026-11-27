package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The scheduler clock ({@code TimeSource}) is monotonic and aligned with epoch
 * time when the program starts.
 * <p>
 * A change of the system clock cannot be simulated from a test, but because
 * the scheduler clock is derived from {@link System#nanoTime()}, such a change
 * does not affect it. This test checks the two properties that make that safe:
 * the clock never goes backwards, on any thread, and its values still read as
 * epoch milliseconds (so {@link Task#getStart()} keeps its meaning).
 */
public class MonotonicClockTest {

    public static void main(String[] args) throws Exception {
        long diff = TimeSource.now() - System.currentTimeMillis();
        System.out.println("scheduler clock - system clock = " + diff + " ms");
        check(Math.abs(diff) < 100, "the scheduler clock should be aligned with epoch time at startup, differs by " + diff + " ms");

        AtomicBoolean backwards = new AtomicBoolean();
        Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                long last = TimeSource.now();
                for (int k = 0; k < 2_000_000; k++) {
                    long now = TimeSource.now();
                    if (now < last) {
                        backwards.set(true);
                    }
                    last = now;
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        check(!backwards.get(), "the scheduler clock went backwards");
        System.out.println("OK   8 million reads on 4 threads, never backwards");

        long before = TimeSource.now();
        Thread.sleep(200);
        long elapsed = TimeSource.now() - before;
        check(elapsed >= 199 && elapsed < 400, "200 ms of sleep should measure ~200 ms, measured " + elapsed);

        Scheduler s = new Scheduler("Clock");
        Task t = s.schedule(() -> { }, 60_000);
        long startDiff = t.getStart() - System.currentTimeMillis();
        check(Math.abs(startDiff) < 100, "Task.getStart() should read as epoch milliseconds, differs by " + startDiff + " ms");
        s.shutdown();
        System.out.println("OK   elapsed time and Task.getStart() are consistent");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
