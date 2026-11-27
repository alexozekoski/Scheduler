package github.alexozk.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/**
 * Shrinking the pool with {@link Scheduler#setExecutors(int)}: tasks waiting on
 * retired executors go back to the queue and still run on time, a task running
 * on a retired executor finishes normally, and the retired threads end.
 */
public class ExecutorRetireTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Retire", 3);
        s.start();
        Map<String, Long> ranAt = new ConcurrentHashMap<>();
        long t0 = TimeSource.now();
        for (String name : new String[]{"a", "b", "c"}) {
            s.schedule(name, () -> {
                ranAt.put(name, TimeSource.now() - t0);
            }, 800);
        }
        Thread.sleep(100);
        int held = 0;
        for (int i = 0; i < 3; i++) {
            if (s.toJson().getAsJsonArray("executors").get(i).getAsJsonObject().get("task").isJsonObject()) {
                held++;
            }
        }
        check(held == 3, "each of the 3 executors should hold one waiting task, held=" + held);

        Thread[] before = s.getExecutors();
        s.setExecutors(1);
        Thread.sleep(1000);
        System.out.println("after shrinking to 1 executor, the tasks ran at " + ranAt);
        check(ranAt.size() == 3, "all 3 waiting tasks should run after the shrink: " + ranAt.keySet());
        for (Map.Entry<String, Long> e : ranAt.entrySet()) {
            check(e.getValue() >= 800 && e.getValue() < 1000, "task " + e.getKey() + " should still run at ~800 ms, ran at " + e.getValue());
        }
        check(s.getExecutors().length == 1, "one executor should remain, found " + s.getExecutors().length);
        int alive = 0;
        for (Thread t : before) {
            if (t.isAlive()) {
                alive++;
            }
        }
        check(alive == 1, "the 2 retired executor threads should have ended, alive=" + alive);
        System.out.println("OK   waiting tasks of retired executors run on time");

        s.setExecutors(2);
        CountDownLatch running = new CountDownLatch(2);
        Task long1 = s.execute("long-1", () -> {
            running.countDown();
            sleep(400);
        });
        Task long2 = s.execute("long-2", () -> {
            running.countDown();
            sleep(400);
        });
        running.await();
        s.setExecutors(1);
        long1.get(2000);
        long2.get(2000);
        check(long1.isCompleted() && long2.isCompleted() && long1.getError() == null && long2.getError() == null,
                "tasks running on a retired executor should finish normally");
        Thread.sleep(100);
        check(s.getExecutors().length == 1, "after the running task finished, one executor should remain");
        System.out.println("OK   a running task finishes before its executor retires");
        s.shutdown();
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
