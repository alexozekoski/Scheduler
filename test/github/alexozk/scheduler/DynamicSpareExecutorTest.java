package github.alexozk.scheduler;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The dynamic mode keeps one executor free, so many tasks can run without a
 * bottleneck:
 * <ul>
 * <li>a task that becomes due while every other executor is busy starts on
 * time (a normal scheduler makes it wait);</li>
 * <li>with the executor limit reached there is no free executor, and the task
 * waits (the limit wins);</li>
 * <li>long tasks starting every 100 ms all start on time;</li>
 * <li>the growth is recorded: temporary executors started and retired and
 * the peak, in the getters and in {@code toJson()}.</li>
 * </ul>
 */
public class DynamicSpareExecutorTest {

    public static void main(String[] args) throws Exception {
        long dynamicStart = dueWhileBusy(true, -1);
        long normalStart = dueWhileBusy(false, -1);
        long limitedStart = dueWhileBusy(true, 1);
        System.out.println("task due at 300 ms while the only executor runs a 1500 ms task: dynamic started it at " + dynamicStart
                + " ms, normal at " + normalStart + " ms, dynamic with maxExecutor 1 at " + limitedStart + " ms");
        check(dynamicStart >= 300 && dynamicStart < 600, "dynamic: the task should start on time (~300 ms), started at " + dynamicStart);
        check(normalStart >= 1400, "a normal scheduler keeps its behavior: the task waits for the busy executor (~1500 ms), started at " + normalStart);
        check(limitedStart >= 1400, "with maxExecutor 1 no free executor may be added, so the task waits, started at " + limitedStart);
        System.out.println("OK   a free executor is always kept: the due task starts on time; normal and limited schedulers wait");

        staggeredLongTasks();
        growthIsRecorded();
        System.out.println("PASS");
    }

    /**
     * One executor runs a 1500 ms task; another task is due at 300 ms.
     *
     * @return when the second task started, in ms
     */
    static long dueWhileBusy(boolean dynamic, int maxExecutor) throws Exception {
        Scheduler s = new Scheduler("Spare");
        s.setDynamic(dynamic);
        if (dynamic) {
            s.setMaxExecutor(maxExecutor);
        }
        s.start();
        CountDownLatch longStarted = new CountDownLatch(1);
        Task longTask = s.execute(() -> {
            longStarted.countDown();
            sleep(1500);
        });
        longStarted.await();
        long t0 = TimeSource.now();
        AtomicLong startedAt = new AtomicLong();
        Task due = s.schedule(() -> startedAt.set(TimeSource.now() - t0), 300);
        due.get(5000);
        longTask.get(5000);
        s.shutdown();
        return startedAt.get();
    }

    static void staggeredLongTasks() throws Exception {
        Scheduler s = new Scheduler("Staggered");
        s.setDynamic(true);
        s.start();
        List<Task> tasks = new ArrayList<>();
        long[] late = new long[20];
        long t0 = TimeSource.now();
        for (int i = 0; i < 20; i++) {
            final int index = i;
            final long dueAt = 100L * (i + 1);
            tasks.add(s.schedule(() -> {
                late[index] = TimeSource.now() - t0 - dueAt;
                sleep(1000);
            }, dueAt));
        }
        for (Task t : tasks) {
            t.get(10_000);
        }
        long worst = 0;
        for (long l : late) {
            worst = Math.max(worst, l);
        }
        System.out.println("20 tasks of 1 s starting every 100 ms: worst start delay " + worst + " ms, peak " + s.getPeakExecutors() + " executors");
        check(worst < 250, "every task should start on time even though they overlap, worst delay " + worst + " ms");
        check(s.getPeakExecutors() >= 10 && s.getPeakExecutors() <= 13, "about 10 overlapping tasks (+1 free) expected at the peak, got " + s.getPeakExecutors());
        s.shutdown();
        System.out.println("OK   overlapping long tasks all start on time");
    }

    static void growthIsRecorded() throws Exception {
        Scheduler s = new Scheduler("Recorded");
        s.setDynamic(true);
        s.setDynamicIdleTimeout(200);
        s.start();
        CountDownLatch release = new CountDownLatch(1);
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tasks.add(s.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        Thread.sleep(300);
        release.countDown();
        for (Task t : tasks) {
            t.get(2000);
        }
        long t0 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t0 < 3000) {
            Thread.sleep(20);
        }
        JsonObject json = s.toJson();
        System.out.println("recorded: started=" + json.get("temporary_executors_started") + " retired=" + json.get("temporary_executors_retired")
                + " peak=" + json.get("peak_executors") + " now=" + s.getExecutors().length);
        check(s.getTemporaryExecutorsStarted() >= 4, "at least 4 temporary executors should have been started, got " + s.getTemporaryExecutorsStarted());
        check(s.getTemporaryExecutorsRetired() == s.getTemporaryExecutorsStarted(), "all temporary executors should be recorded as retired: started="
                + s.getTemporaryExecutorsStarted() + " retired=" + s.getTemporaryExecutorsRetired());
        check(s.getPeakExecutors() >= 5, "the peak should record at least the 5 busy executors, got " + s.getPeakExecutors());
        check(json.get("temporary_executors_started").getAsLong() == s.getTemporaryExecutorsStarted()
                && json.get("peak_executors").getAsInt() == s.getPeakExecutors(), "toJson() should report the same values as the getters");
        s.shutdown();
        System.out.println("OK   growth recorded in getters and toJson()");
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
