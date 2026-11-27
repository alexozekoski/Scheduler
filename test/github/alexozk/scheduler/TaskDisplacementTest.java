package github.alexozk.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Displacement: while an executor waits for a task that is due later, a more
 * urgent task takes its place. The displaced task must go back to the queue and
 * still run on time (this swap was where the original "lost task" bug lived).
 */
public class TaskDisplacementTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Displace", 1);
        s.start();
        Map<String, Long> ranAt = new ConcurrentHashMap<>();
        long t0 = TimeSource.now();

        Task far = s.schedule("far", () -> {
            ranAt.put("far", TimeSource.now() - t0);
        }, 1500);
        Thread.sleep(50);
        check(heldBy(s, far), "the idle executor should hold the only task (far) while waiting for it");

        Task mid = s.schedule("mid", () -> {
            ranAt.put("mid", TimeSource.now() - t0);
        }, 700);
        Thread.sleep(50);
        check(heldBy(s, mid), "a task due sooner (mid) should displace far from the executor");
        check(s.getTasksSize() == 2, "far should be back in the queue, not lost: tasks=" + s.getTasksSize());

        Task near = s.schedule("near", () -> {
            ranAt.put("near", TimeSource.now() - t0);
        }, 0);
        near.get(2000);
        far.get(3000);
        mid.get(1000);
        s.shutdown();

        System.out.println("ran at: near=" + ranAt.get("near") + " ms, mid=" + ranAt.get("mid") + " ms, far=" + ranAt.get("far") + " ms");
        check(ranAt.size() == 3, "every task should run once: " + ranAt.keySet());
        // never early; late only by scheduling latency (generous: a loaded machine can add hundreds of ms)
        check(ranAt.get("near") < 600, "near should run at once (~100 ms), ran at " + ranAt.get("near"));
        check(ranAt.get("mid") >= 700 && ranAt.get("mid") < 1200, "the displaced mid task should still run at ~700 ms, ran at " + ranAt.get("mid"));
        check(ranAt.get("far") >= 1500 && ranAt.get("far") < 2000, "the displaced far task should still run at ~1500 ms, ran at " + ranAt.get("far"));
        check(far.getExecutions() == 1 && mid.getExecutions() == 1 && near.getExecutions() == 1, "no task should run twice");
        System.out.println("PASS");
    }

    private static boolean heldBy(Scheduler s, Task task) {
        return s.toJson().getAsJsonArray("executors").get(0).getAsJsonObject().get("task").isJsonObject()
                && s.toJson().getAsJsonArray("executors").get(0).getAsJsonObject()
                        .getAsJsonObject("task").get("id").getAsLong() == task.getId();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
