package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A dynamic scheduler with a single permanent executor that cannot take tasks
 * back, because it is busy:
 * <ul>
 * <li>the permanent executor is stuck in a long task: interval tasks and
 * delayed tasks keep running on time on temporary executors, the pool stays
 * bounded, timeouts due later are neither run nor lost, and while it stays stuck
 * exactly one temporary executor remains as the free one; once it is released
 * it takes the timeouts back and the pool shrinks to 1;</li>
 * <li>with {@code setMaxExecutor(1)} no executor can be added: tasks wait for
 * the permanent executor and run when it is free, late but exactly once, and
 * an interval task does not catch up with a burst of runs;</li>
 * <li>a task callback that blocks counts as busy: while one executor is in a
 * blocking callback and another runs a long task, a task that becomes due
 * meanwhile still starts on time.</li>
 * </ul>
 */
public class DynamicSinglePermanentTest {

    public static void main(String[] args) throws Exception {
        stuckPermanent();
        noRoomToGrow();
        blockingCallback();
        System.out.println("PASS");
    }

    static void stuckPermanent() throws Exception {
        Scheduler s = new Scheduler("Stuck", 1);
        s.setDynamic(true);
        s.setDynamicIdleTimeout(200);
        s.start();
        CountDownLatch stuck = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Task blocker = s.execute(self -> {
            stuck.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        stuck.await();

        AtomicInteger timeoutRuns = new AtomicInteger();
        List<Task> timeouts = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            timeouts.add(s.schedule(self -> timeoutRuns.incrementAndGet(), 3_600_000 + i));
        }
        int intervals = 20;
        AtomicIntegerArray intervalRuns = new AtomicIntegerArray(intervals);
        AtomicInteger early = new AtomicInteger();
        List<Task> periodic = new ArrayList<>();
        for (int i = 0; i < intervals; i++) {
            final int id = i;
            Task t = s.createUnscheduledTask(self -> {
                if (intervalRuns.incrementAndGet(id) > 1 && TimeSource.now() - self.getStart() < 50) {
                    early.incrementAndGet();
                }
            }, 0, 50);
            t.schedule();
            periodic.add(t);
        }
        int oneShots = 10;
        AtomicLongArray late = new AtomicLongArray(oneShots);
        AtomicIntegerArray oneShotRuns = new AtomicIntegerArray(oneShots);
        for (int i = 0; i < oneShots; i++) {
            final int id = i;
            final long delay = 100L * (i + 1);
            s.schedule(self -> {
                late.set(id, TimeSource.now() - self.getStart() - delay);
                oneShotRuns.incrementAndGet(id);
            }, delay);
        }
        int maxExecutors = 0;
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end) {
            maxExecutors = Math.max(maxExecutors, s.getExecutors().length);
            Thread.sleep(10);
        }
        int minRuns = Integer.MAX_VALUE;
        for (int i = 0; i < intervals; i++) {
            minRuns = Math.min(minRuns, intervalRuns.get(i));
        }
        long maxLate = 0;
        int oneShotsRan = 0;
        for (int i = 0; i < oneShots; i++) {
            maxLate = Math.max(maxLate, late.get(i));
            oneShotsRan += oneShotRuns.get(i);
        }
        for (Task t : periodic) {
            t.cancel();
        }
        Thread.sleep(800); // longer than the idle timeout: extra temporary executors retire
        int whileStuck = s.getExecutors().length;
        System.out.printf("permanent stuck: interval tasks min %d runs (ideal ~40), early %d; delayed tasks %d/%d, at most %d ms late;"
                + " at most %d executors; %d executors while it stays stuck; %d timeouts run%n",
                minRuns, early.get(), oneShotsRan, oneShots, maxLate, maxExecutors, whileStuck, timeoutRuns.get());
        check(minRuns >= 28, "interval tasks should keep running while the permanent executor is stuck, one ran " + minRuns + " times");
        check(early.get() == 0, early.get() + " interval runs started early");
        check(oneShotsRan == oneShots, "every delayed task should run once, " + oneShotsRan + " runs of " + oneShots);
        check(maxLate <= 60, "delayed tasks should run on time while the permanent executor is stuck, one was " + maxLate + " ms late");
        // the 20 interval tasks are due at the same instants: never more executors than that,
        // plus the stuck one and a free one
        check(maxExecutors <= intervals + 2, "the pool should stay bounded, it reached " + maxExecutors);
        check(whileStuck == 2, "while the permanent executor is stuck, one temporary executor stays as the free one; found "
                + whileStuck + " executors");
        check(timeoutRuns.get() == 0, "timeouts due in an hour must not run");

        release.countDown();
        blocker.get(2000);
        long t1 = System.currentTimeMillis();
        while (s.getExecutors().length > 1 && System.currentTimeMillis() - t1 < 2000) {
            Thread.sleep(10);
        }
        System.out.printf("permanent released: back to %d executor in %d ms, %d timeouts pending%n",
                s.getExecutors().length, System.currentTimeMillis() - t1, s.getTasksSize());
        check(s.getExecutors().length == 1, "once released, the permanent executor takes the timeouts back and the pool shrinks to 1, found "
                + s.getExecutors().length);
        check(s.getTasksSize() == 300, "all 300 timeouts should still be pending, found " + s.getTasksSize());
        for (Task t : timeouts) {
            t.cancel();
        }
        check(s.getTasksSize() == 0, "the queue should be empty after canceling the timeouts");
        s.shutdown();
        System.out.println("OK   a stuck permanent executor does not stop tasks, and nothing stays stuck once it is free");
    }

    static void noRoomToGrow() throws Exception {
        Scheduler s = new Scheduler("NoRoom", 1);
        s.setDynamic(true);
        s.setMaxExecutor(1);
        s.start();
        CountDownLatch busy = new CountDownLatch(1);
        Task blocker = s.execute(self -> {
            busy.countDown();
            sleep(500);
        });
        busy.await();
        long t0 = TimeSource.now();
        AtomicInteger oneShots = new AtomicInteger();
        AtomicInteger intervalRuns = new AtomicInteger();
        AtomicLongArray ranAt = new AtomicLongArray(100);
        s.schedule(self -> oneShots.incrementAndGet(), 100);
        s.schedule(self -> oneShots.incrementAndGet(), 200);
        Task periodic = s.createUnscheduledTask(self -> {
            int n = intervalRuns.incrementAndGet();
            if (n <= 100) {
                ranAt.set(n - 1, TimeSource.now() - t0);
            }
        }, 0, 50);
        periodic.schedule();
        Thread.sleep(300);
        int duringBusy = oneShots.get() + intervalRuns.get();
        blocker.get(2000);
        long freedAt = TimeSource.now() - t0;
        Thread.sleep(300);
        periodic.cancel();
        int burst = 0;
        for (int i = 0; i < Math.min(100, intervalRuns.get()); i++) {
            if (ranAt.get(i) >= freedAt && ranAt.get(i) < freedAt + 40) {
                burst++;
            }
        }
        System.out.printf("max 1 executor: %d runs while busy; after it is free: %d delayed tasks ran, %d interval runs,"
                + " %d of them in the first 40 ms; %d temporary executors started%n",
                duringBusy, oneShots.get(), intervalRuns.get(), burst, s.getTemporaryExecutorsStarted());
        check(duringBusy == 0, "with no room to grow, nothing can run while the only executor is busy");
        check(oneShots.get() == 2, "both delayed tasks should run once the executor is free, ran " + oneShots.get());
        check(intervalRuns.get() >= 3, "the interval task should run again after the executor is free, ran " + intervalRuns.get());
        check(burst <= 1, "the interval task must not catch up with a burst of runs, " + burst + " runs in 40 ms");
        check(s.getTemporaryExecutorsStarted() == 0, "max 1 executor: no temporary executor may start");
        s.shutdown();
        System.out.println("OK   with no room to grow, tasks wait for the only executor and run once it is free, without bursts");
    }

    static void blockingCallback() throws Exception {
        Scheduler s = new Scheduler("Callback", 1);
        s.setDynamic(true);
        s.start();
        CountDownLatch inCallback = new CountDownLatch(1);
        Task slow = s.createUnscheduledTask(self -> {
        });
        slow.onFinally(() -> {
            inCallback.countDown();
            sleep(600);
        });
        slow.schedule();
        inCallback.await();
        // the free executor now takes a long task: the executor still in the callback must
        // count as busy, otherwise no new free executor is added for the next task
        CountDownLatch longStarted = new CountDownLatch(1);
        s.execute(self -> {
            longStarted.countDown();
            sleep(600);
        });
        longStarted.await();
        long t0 = TimeSource.now();
        AtomicLongArray ranAt = new AtomicLongArray(1);
        Task due = s.schedule(self -> ranAt.set(0, TimeSource.now() - t0), 100);
        due.get(2000);
        System.out.printf("callback blocking: a task due in 100 ms ran at %d ms%n", ranAt.get(0));
        check(ranAt.get(0) >= 100 && ranAt.get(0) < 160, "a task due while a callback blocks should start on time, ran at " + ranAt.get(0) + " ms");
        s.shutdown();
        System.out.println("OK   a blocking callback counts as busy: a task due meanwhile starts on time");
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
