package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dynamic executors ({@link Scheduler#setDynamic(boolean)},
 * {@link Scheduler#setMaxExecutor(int)},
 * {@link Scheduler#setDynamicIdleTimeout(long)}):
 * <ul>
 * <li>off by default, with maxExecutor -1;</li>
 * <li>with no limit, a burst of due tasks gets one executor each and runs in
 * parallel;</li>
 * <li>with a limit, the number of executors never exceeds it;</li>
 * <li>temporary executors retire after the idle timeout, the permanent ones
 * are always kept (the same threads);</li>
 * <li>tasks due later never add executors;</li>
 * <li>turning dynamic off stops adding executors; validation of the
 * arguments;</li>
 * <li>under churn (executors constantly added and retired) no task is lost or
 * run twice and interval tasks keep running.</li>
 * </ul>
 */
public class DynamicExecutorsTest {

    public static void main(String[] args) throws Exception {
        defaults();
        unlimitedBurst();
        limitedBurst();
        scaleDownKeepsPermanent();
        futureTasksDoNotGrow();
        turnOffAndValidation();
        churnLosesNothing();
        System.out.println("PASS");
    }

    static void defaults() throws Exception {
        Scheduler s = new Scheduler("Defaults");
        check(!s.isDynamic() && s.getMaxExecutor() == -1 && s.getDynamicIdleTimeout() == 30_000, "defaults: dynamic off, maxExecutor -1, idle 30 s");
        s.start();
        int[] max = runBurst(s, 6, 150);
        check(max[0] == 1 && s.getExecutors().length == 1, "a non-dynamic scheduler must not add executors (max at once " + max[0] + ")");
        s.shutdown();
        System.out.println("OK   off by default (maxExecutor -1); a normal scheduler never grows");
    }

    static void unlimitedBurst() throws Exception {
        Scheduler s = new Scheduler("Unlimited");
        s.setDynamic(true);
        s.start();
        long t0 = System.currentTimeMillis();
        int[] max = runBurst(s, 8, 300);
        long elapsed = System.currentTimeMillis() - t0;
        System.out.println("     unlimited: 8 tasks x 300 ms -> " + max[0] + " at once, " + s.getExecutors().length + " executors, " + elapsed + " ms");
        check(max[0] == 8, "with no limit, 8 due tasks should run at once, max was " + max[0]);
        check(elapsed < 900, "8 x 300 ms in parallel should take ~300 ms, took " + elapsed + " ms");
        // 8 busy plus the one kept free for the next due task
        check(temporaryCount(s) >= 7 && s.getExecutors().length <= 9, "1 permanent + 7 temporary (+1 free) expected, executors=" + s.getExecutors().length);
        s.shutdown();
        System.out.println("OK   no limit: one executor per due task, all in parallel");
    }

    static void limitedBurst() throws Exception {
        Scheduler s = new Scheduler("Limited");
        s.setDynamic(true);
        s.setMaxExecutor(3);
        s.start();
        int[] maxExecutors = {0};
        Thread watcher = new Thread(() -> {
            for (int i = 0; i < 200; i++) {
                maxExecutors[0] = Math.max(maxExecutors[0], s.getExecutors().length);
                sleep(5);
            }
        });
        watcher.start();
        long t0 = System.currentTimeMillis();
        int[] max = runBurst(s, 9, 200);
        long elapsed = System.currentTimeMillis() - t0;
        watcher.join();
        System.out.println("     limit 3: 9 tasks x 200 ms -> " + max[0] + " at once, at most " + maxExecutors[0] + " executors, " + elapsed + " ms");
        check(max[0] == 3, "with maxExecutor 3, exactly 3 tasks should run at once, max was " + max[0]);
        check(maxExecutors[0] <= 3, "never more than 3 executors, saw " + maxExecutors[0]);
        check(elapsed >= 590 && elapsed < 1500, "9 x 200 ms on 3 executors should take ~600 ms, took " + elapsed + " ms");
        s.shutdown();
        System.out.println("OK   maxExecutor 3: never more than 3 executors");
    }

    static void scaleDownKeepsPermanent() throws Exception {
        Scheduler s = new Scheduler("ScaleDown", 2);
        s.setDynamic(true);
        s.setDynamicIdleTimeout(300);
        s.start();
        Thread[] permanent = s.getExecutors();
        runBurst(s, 6, 150);
        Thread[] grown = s.getExecutors();
        check(grown.length >= 6 && grown.length <= 7, "6 executors (+1 free) expected during the burst, got " + grown.length);
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 2 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        long shrinkMs = System.currentTimeMillis() - t0;
        Thread[] after = s.getExecutors();
        check(after.length == 2, "after the idle timeout only the 2 permanent executors should remain, found " + after.length);
        check((after[0] == permanent[0] && after[1] == permanent[1]) || (after[0] == permanent[1] && after[1] == permanent[0]),
                "the permanent executors must be the same threads as before the burst");
        check(shrinkMs < 1500, "temporary executors should retire ~300 ms after becoming idle, took " + shrinkMs + " ms");
        int alive = 0;
        for (Thread t : grown) {
            if (t.isAlive()) {
                alive++;
            }
        }
        check(alive == 2, "the retired temporary threads should have ended, alive=" + alive);
        int[] max = runBurst(s, 4, 100);
        check(max[0] == 4, "a new burst should grow again, max at once " + max[0]);
        s.shutdown();
        System.out.println("OK   idle temporary executors retire (~" + shrinkMs + " ms); the 2 permanent threads stay; it grows again on the next burst");
    }

    static void futureTasksDoNotGrow() throws Exception {
        Scheduler s = new Scheduler("Future");
        s.setDynamic(true);
        s.start();
        List<Task> later = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            later.add(s.schedule(() -> sleep(100), 800));
        }
        Thread.sleep(400);
        check(s.getExecutors().length == 1, "tasks due later must not add executors, found " + s.getExecutors().length);
        for (Task t : later) {
            t.get(5000);
        }
        int grown = s.getExecutors().length;
        check(grown > 1, "when the 50 tasks became due, executors should have been added");
        s.shutdown();
        System.out.println("OK   50 tasks due later: 1 executor until they are due, then " + grown);
    }

    static void turnOffAndValidation() throws Exception {
        Scheduler s = new Scheduler("Off");
        try {
            s.setMaxExecutor(0);
            throw new AssertionError("setMaxExecutor(0) should throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            s.setMaxExecutor(-2);
            throw new AssertionError("setMaxExecutor(-2) should throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            s.setDynamicIdleTimeout(-1);
            throw new AssertionError("setDynamicIdleTimeout(-1) should throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        s.setMaxExecutor(-1);
        s.setDynamic(true);
        s.setDynamicIdleTimeout(200);
        s.start();
        runBurst(s, 4, 100);
        s.setDynamic(false);
        int[] max = runBurst(s, 6, 100);
        check(max[0] <= 5, "after setDynamic(false) no executor should be added (max at once " + max[0] + ")");
        Thread.sleep(800);
        check(s.getExecutors().length == 1, "temporary executors should still retire after dynamic was turned off, found " + s.getExecutors().length);
        check(s.toJson().has("is_dynamic") && s.toJson().get("max_executor").getAsInt() == -1, "toJson() should report the dynamic settings");
        s.shutdown();
        System.out.println("OK   validation; setDynamic(false) stops growth and temporaries still retire");
    }

    static void churnLosesNothing() throws Exception {
        Scheduler s = new Scheduler("Churn");
        s.setDynamic(true);
        s.setMaxExecutor(16);
        s.setDynamicIdleTimeout(20); // executors are constantly added and retired
        s.start();
        Map<Task, Integer> runs = new ConcurrentHashMap<>();
        AtomicInteger intervalRuns = new AtomicInteger();
        Task interval = s.scheduleAtInterval(intervalRuns::incrementAndGet, 0, 30);
        List<Task> all = new ArrayList<>();
        long end = System.currentTimeMillis() + 3000;
        int round = 0;
        while (System.currentTimeMillis() < end) {
            int burst = 1 + (round++ % 20);
            for (int i = 0; i < burst; i++) {
                Task[] self = new Task[1];
                self[0] = s.createUnscheduledTask(() -> {
                    runs.merge(self[0], 1, Integer::sum);
                    sleep(5);
                });
                self[0].schedule();
                all.add(self[0]);
            }
            Thread.sleep(25 + round % 40);
        }
        for (Task t : all) {
            t.get(5000);
        }
        long twice = runs.values().stream().filter(n -> n > 1).count();
        long missing = all.stream().filter(t -> !runs.containsKey(t)).count();
        interval.cancel();
        System.out.println("     churn: " + all.size() + " tasks in bursts, interval ran " + intervalRuns + " times");
        check(missing == 0, missing + " task(s) never ran");
        check(twice == 0, twice + " task(s) ran twice");
        check(intervalRuns.get() >= 50, "the interval task should keep running during the churn, ran " + intervalRuns);
        Thread.sleep(300);
        check(s.getExecutors().length == 1, "after the churn only the permanent executor should remain, found " + s.getExecutors().length);
        s.shutdown();
        System.out.println("OK   " + all.size() + " tasks while executors were added and retired: none lost or run twice");
    }

    /**
     * Runs {@code n} tasks of {@code work} ms at the same time and waits for
     * them.
     *
     * @return {maximum number running at once}
     */
    static int[] runBurst(Scheduler s, int n, long work) throws InterruptedException {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            tasks.add(s.execute(() -> {
                max.accumulateAndGet(running.incrementAndGet(), Math::max);
                sleep(work);
                running.decrementAndGet();
            }));
        }
        for (Task t : tasks) {
            t.get(10_000);
        }
        return new int[]{max.get()};
    }

    static int temporaryCount(Scheduler s) {
        int n = 0;
        for (int i = 0; i < s.toJson().getAsJsonArray("executors").size(); i++) {
            if (s.toJson().getAsJsonArray("executors").get(i).getAsJsonObject().get("is_temporary").getAsBoolean()) {
                n++;
            }
        }
        return n;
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
