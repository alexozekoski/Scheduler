package github.alexozk.scheduler;

import java.util.concurrent.CountDownLatch;

/**
 * Exact task counts: {@link Scheduler#getTasksSize()},
 * {@link Scheduler#getIntervalTasksSize()},
 * {@link Scheduler#getNotIntervalTasksSize()}, {@link Scheduler#hasTasks()} and
 * {@link Scheduler#hasTasksOnInterval()}, for queued, held, running, canceled
 * and completed tasks.
 */
public class TaskCountersTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Counters", 2);
        check(!s.hasTasks() && !s.hasTasksOnInterval() && s.getTasksSize() == 0, "a new scheduler has no tasks");

        Task i1 = s.scheduleAtInterval(() -> { }, 60_000, 1000);
        Task i2 = s.scheduleAtInterval(() -> { }, 60_000, 1000);
        Task o1 = s.schedule(() -> { }, 200);
        Task o2 = s.schedule(() -> { }, 200);
        Task o3 = s.schedule(() -> { }, 60_000);
        expect(s, 5, 2, 3, "before start (all queued)");

        i1.cancel();
        expect(s, 4, 1, 3, "after canceling one interval task");
        i2.cancel();
        check(!s.hasTasksOnInterval(), "hasTasksOnInterval() should be false with no interval task");

        s.start();
        Thread.sleep(50);
        expect(s, 3, 0, 3, "after start (some held by executors)");
        o1.get(2000);
        o2.get(2000);
        Thread.sleep(50);
        expect(s, 1, 0, 1, "after two one-shot tasks completed");

        CountDownLatch release = new CountDownLatch(1);
        Task running = s.execute(() -> {
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        Thread.sleep(50);
        expect(s, 2, 0, 2, "with a task running");
        release.countDown();
        running.get(2000);
        o3.cancel();
        Thread.sleep(50);
        expect(s, 0, 0, 0, "after everything finished or was canceled");
        check(!s.hasTasks(), "hasTasks() should be false");
        s.shutdown();
        System.out.println("PASS");
    }

    private static void expect(Scheduler s, int total, int interval, int oneShot, String when) {
        String got = "total=" + s.getTasksSize() + " interval=" + s.getIntervalTasksSize() + " one-shot=" + s.getNotIntervalTasksSize();
        check(s.getTasksSize() == total && s.getIntervalTasksSize() == interval && s.getNotIntervalTasksSize() == oneShot,
                when + ": expected total=" + total + " interval=" + interval + " one-shot=" + oneShot + ", got " + got);
        check(s.hasTasks() == (total > 0) && s.hasTasksOnInterval() == (interval > 0), when + ": hasTasks/hasTasksOnInterval disagree with " + got);
        System.out.println("OK   " + when + ": " + got);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
