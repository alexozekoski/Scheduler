package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resizing the executor pool at runtime with {@link Scheduler#setExecutors(int)}.
 * <p>
 * A slow interval task keeps a single executor busy most of the time, so a
 * fast interval task runs late. After growing to two executors the fast task
 * must run at its full rate; after shrinking back to one, both tasks must keep
 * running (no task is lost when an executor retires).
 */
public class ExecutorResizeTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        Scheduler s = new Scheduler("Resize", 1);
        AtomicInteger fast = new AtomicInteger();
        AtomicInteger slow = new AtomicInteger();
        s.scheduleAtInterval("slow", () -> {
            slow.incrementAndGet();
            sleep(400);
        }, 0, 500);
        s.scheduleAtInterval("fast", () -> {
            fast.incrementAndGet();
        }, 0, 100);
        s.start();

        sleep(500);
        int before = rate(fast);
        check(s.getExecutors().length == 1, "should start with 1 executor");

        s.setExecutors(2);
        check(s.getExecutors().length == 2, "should have 2 executors after setExecutors(2), got " + s.getExecutors().length);
        sleep(300);
        int after = rate(fast);
        System.out.println("fast task runs per second: 1 executor=" + before + ", 2 executors=" + after);
        check(after >= 8, "with 2 executors the fast task should run ~10 times/s, got " + after);
        check(after > before, "growing the pool should speed up the fast task (" + before + " -> " + after + ")");

        s.setExecutors(1);
        sleep(600);
        check(s.getExecutors().length == 1, "should have 1 executor after setExecutors(1), got " + s.getExecutors().length);
        int fast0 = fast.get(), slow0 = slow.get();
        sleep(1200);
        check(fast.get() > fast0 && slow.get() > slow0,
                "both tasks must keep running after shrinking (fast +" + (fast.get() - fast0) + ", slow +" + (slow.get() - slow0) + ")");
        check(s.getIntervalTasksSize() == 2, "expected 2 interval tasks, got " + s.getIntervalTasksSize());

        s.shutdown();
        System.out.println("PASS");
    }

    private static int rate(AtomicInteger counter) {
        int start = counter.get();
        sleep(1000);
        return counter.get() - start;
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
