package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scale-down of a dynamic scheduler when tasks due later are pending (for
 * example timeouts):
 * <ul>
 * <li>after a burst, pending timeouts do not keep temporary executors alive:
 * they wait on the permanent executor and the temporary ones retire;</li>
 * <li>a task due later that a temporary executor was holding is taken back by
 * the permanent executor when it becomes free, and still runs on time;</li>
 * <li>a task that becomes due while the permanent executor is busy still
 * starts on time.</li>
 * </ul>
 */
public class DynamicScaleDownTest {

    public static void main(String[] args) throws Exception {
        pendingTimeoutsDoNotKeepExecutors();
        heldFutureTaskIsReclaimedAndOnTime();
        System.out.println("PASS");
    }

    static void pendingTimeoutsDoNotKeepExecutors() throws Exception {
        Scheduler s = new Scheduler("Timeouts");
        s.setDynamic(true);
        s.setDynamicIdleTimeout(300);
        s.start();
        burst(s, 20);
        int afterBurst = s.getExecutors().length;
        List<Task> timeouts = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            timeouts.add(s.schedule(() -> { }, 3_600_000 + i));
        }
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        System.out.println("after a burst of 20: " + afterBurst + " executors; with 1000 timeouts pending: "
                + s.getExecutors().length + " after " + (System.currentTimeMillis() - t0) + " ms");
        check(afterBurst >= 20, "the burst should have grown the pool");
        check(s.getExecutors().length == 1, "pending timeouts must not keep temporary executors alive, found " + s.getExecutors().length);
        check(s.getTasksSize() == 1000, "all 1000 timeouts should still be pending");
        for (Task t : timeouts) {
            t.cancel();
        }
        s.shutdown();
        System.out.println("OK   pending timeouts wait on the permanent executor; temporaries retire");
    }

    static void heldFutureTaskIsReclaimedAndOnTime() throws Exception {
        Scheduler s = new Scheduler("Reclaim");
        s.setDynamic(true);
        s.setDynamicIdleTimeout(200);
        s.start();
        CountDownLatch busy = new CountDownLatch(1);
        Task longTask = s.execute(() -> {
            busy.countDown();
            sleep(600);
        });
        busy.await();
        long t0 = TimeSource.now();
        AtomicLong dueRanAt = new AtomicLong();
        AtomicLong laterRanAt = new AtomicLong();
        Task due = s.schedule(() -> dueRanAt.set(TimeSource.now() - t0), 300);     // due while the permanent is busy
        Task later = s.schedule(() -> laterRanAt.set(TimeSource.now() - t0), 1500); // due after it is free again
        longTask.get(3000);
        due.get(3000);
        Thread.sleep(100);
        boolean laterOnTemporary = false;
        for (int i = 0; i < s.toJson().getAsJsonArray("executors").size(); i++) {
            com.google.gson.JsonObject ex = s.toJson().getAsJsonArray("executors").get(i).getAsJsonObject();
            if (ex.get("is_temporary").getAsBoolean() && ex.get("task").isJsonObject()) {
                laterOnTemporary = true;
            }
        }
        check(!laterOnTemporary, "once the permanent executor is free, no temporary executor should hold a task due later");
        later.get(3000);
        long t1 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t1 < 2000) {
            Thread.sleep(20);
        }
        System.out.println("due at 300 ms ran at " + dueRanAt + " ms (permanent busy); due at 1500 ms ran at " + laterRanAt
                + " ms; executors at the end: " + s.getExecutors().length);
        check(dueRanAt.get() >= 300 && dueRanAt.get() < 600, "the task due while the permanent executor was busy should start on time, ran at " + dueRanAt);
        check(laterRanAt.get() >= 1500 && laterRanAt.get() < 1800, "the reclaimed task should still run on time (~1500 ms), ran at " + laterRanAt);
        check(s.getExecutors().length == 1, "the temporary executors should retire, found " + s.getExecutors().length);
        s.shutdown();
        System.out.println("OK   a held future task moves back to the permanent executor and still runs on time");
    }

    static void burst(Scheduler s, int n) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(n);
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            tasks.add(s.execute(() -> {
                running.countDown();
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        running.await();
        release.countDown();
        for (Task t : tasks) {
            t.get(3000);
        }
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
