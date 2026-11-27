package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * With N platform executors, exactly N tasks run at the same time (never
 * more), the work finishes in about total/N time, and a task never runs in
 * parallel with itself even when its runs take longer than its interval.
 */
public class ParallelismTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Parallel", 3);
        s.start();
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        List<Task> tasks = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < 30; i++) {
            tasks.add(s.execute("work-" + i, () -> {
                maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
                sleep(100);
                running.decrementAndGet();
            }));
        }
        for (Task t : tasks) {
            t.get(10_000);
        }
        long elapsed = System.currentTimeMillis() - t0;
        System.out.println("30 tasks x 100 ms on 3 executors: max at once=" + maxRunning + ", took " + elapsed + " ms");
        check(maxRunning.get() == 3, "3 executors should run exactly 3 tasks at once, max was " + maxRunning);
        check(elapsed >= 950 && elapsed < 2500, "30 x 100 ms on 3 executors should take ~1 s, took " + elapsed + " ms");
        System.out.println("OK   exactly 3 tasks at once on 3 executors");

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger overlap = new AtomicInteger();
        Task slow = s.scheduleAtInterval("slow", () -> {
            if (inFlight.incrementAndGet() > 1) {
                overlap.incrementAndGet();
            }
            sleep(150);
            inFlight.decrementAndGet();
        }, 0, 50);
        Thread.sleep(1600);
        slow.cancel();
        Thread.sleep(200);
        s.shutdown();
        System.out.println("interval 50 ms with 150 ms runs: runs=" + slow.getExecutions() + ", overlapping runs=" + overlap);
        check(overlap.get() == 0, "an interval task must never run in parallel with itself, overlaps=" + overlap);
        check(slow.getExecutions() >= 7, "the slow task should run back to back (~10 times in 1.6 s), ran " + slow.getExecutions());
        System.out.println("OK   a task never overlaps with itself");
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
