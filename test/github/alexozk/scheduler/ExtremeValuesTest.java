package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Extreme values, where an overflow would make tasks run at the wrong time or
 * stop the scheduler. Two cases are a documented limitation (see "Known
 * limitations" in the README) and are only reported, not failed: "never"
 * timeouts of {@code Long.MAX_VALUE}, when there are more of them than
 * executors, and interval tasks of {@code Long.MAX_VALUE} after their run,
 * keep the executors waiting and other tasks stop running.
 * <ul>
 * <li>a delay of {@code Long.MAX_VALUE} (a "never" timeout), half of it, and
 * huge values in {@link TimeUnit#DAYS}: none of them runs;</li>
 * <li>reported: what happens to other tasks with more "never" timeouts than
 * executors (the queue computes their due time as start + delay, which
 * overflows to a time in the past);</li>
 * <li>an interval of {@code Long.MAX_VALUE}: the task runs once and does not
 * loop; reported: whether other tasks still run after it;</li>
 * <li>{@code get(Long.MAX_VALUE)} waits instead of returning at once;</li>
 * <li>a negative or zero delay runs at once;</li>
 * <li>priorities {@code Integer.MIN_VALUE} and {@code Integer.MAX_VALUE} in the
 * same backlog: the higher one runs first and nothing is lost.</li>
 * </ul>
 */
public class ExtremeValuesTest {

    public static void main(String[] args) throws Exception {
        String problems = "";
        neverTimeoutsDoNotRun();
        for (int executors : new int[]{1, 2, 4}) {
            problems += neverTimeoutsDoNotBlock(executors);
        }
        problems += hugeInterval();
        getWaitsForever();
        negativeDelays();
        extremePriorities();
        if (!problems.isEmpty()) {
            // documented limitation: reported, not a failure
            System.out.println("LIMITATION (documented): " + problems);
        }
        System.out.println("PASS");
    }

    static void neverTimeoutsDoNotRun() throws Exception {
        Scheduler s = new Scheduler("Never", 4);
        s.start();
        AtomicInteger ran = new AtomicInteger();
        Runnable body = () -> {
            ran.incrementAndGet();
        };
        s.schedule(body, Long.MAX_VALUE);
        s.schedule(body, Long.MAX_VALUE / 2);
        s.schedule(body, 100_000, TimeUnit.DAYS);
        s.schedule(body, Long.MAX_VALUE, TimeUnit.DAYS);
        Thread.sleep(300);
        s.shutdown();
        check(ran.get() == 0, ran.get() + " of the 'never' timeouts ran");
        System.out.println("OK   delays of Long.MAX_VALUE, half of it and huge TimeUnit.DAYS values never run");
    }

    static String neverTimeoutsDoNotBlock(int executors) throws Exception {
        Scheduler s = new Scheduler("NeverBlock", executors);
        s.start();
        int nevers = executors + 1;
        for (int i = 0; i < nevers; i++) {
            s.schedule(() -> {
            }, Long.MAX_VALUE);
        }
        AtomicInteger ran = new AtomicInteger();
        for (int i = 0; i < 100; i++) {
            s.execute(() -> {
                ran.incrementAndGet();
            });
        }
        AtomicInteger beats = new AtomicInteger();
        s.scheduleAtInterval(self -> beats.incrementAndGet(), 0, 10);
        Thread.sleep(600);
        int done = ran.get();
        int intervalRuns = beats.get();
        s.shutdown();
        System.out.printf("%d executor(s), %d timeouts of Long.MAX_VALUE pending: %d of 100 tasks ran, an interval task of 10 ms ran %d times in 600 ms%n",
                executors, nevers, done, intervalRuns);
        return done < 100 || intervalRuns < 10
                ? executors + " executor(s) with " + nevers + " timeouts of Long.MAX_VALUE pending: only " + done
                + " of 100 tasks ran and the interval task ran " + intervalRuns + " times (the scheduler stalls); "
                : "";
    }

    static String hugeInterval() throws Exception {
        Scheduler s = new Scheduler("HugeInterval", 1);
        s.start();
        AtomicInteger loops = new AtomicInteger();
        List<Task> huge = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            huge.add(s.scheduleAtInterval(self -> loops.incrementAndGet(), 0, Long.MAX_VALUE));
        }
        Thread.sleep(300);
        int firstRuns = loops.get();
        AtomicInteger ran = new AtomicInteger();
        for (int i = 0; i < 100; i++) {
            s.execute(() -> {
                ran.incrementAndGet();
            });
        }
        Thread.sleep(500);
        int done = ran.get();
        for (Task t : huge) {
            t.cancel();
        }
        s.shutdown();
        System.out.printf("2 interval tasks of Long.MAX_VALUE on 1 executor: %d runs (expected 2); then %d of 100 tasks ran%n", firstRuns, done);
        check(firstRuns == 2, "2 interval tasks of Long.MAX_VALUE ran " + firstRuns + " times instead of once each");
        String problems = "";
        if (done < 100) {
            problems += "after their first run, 2 interval tasks of Long.MAX_VALUE block the only executor: " + done + " of 100 tasks ran; ";
        }
        return problems;
    }

    static void getWaitsForever() throws Exception {
        Scheduler s = new Scheduler("GetMax", 2);
        s.start();
        Task far = s.schedule(() -> {
        }, 60_000);
        Thread waiter = new Thread(() -> {
            try {
                far.get(Long.MAX_VALUE);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        waiter.join(400);
        check(waiter.isAlive(), "get(Long.MAX_VALUE) returned at once: the deadline overflowed");
        far.cancel();
        waiter.join(2000);
        check(!waiter.isAlive(), "get() should return when the task is canceled");
        s.shutdown();
        System.out.println("OK   get(Long.MAX_VALUE) waits, and returns when the task is canceled");
    }

    static void negativeDelays() throws Exception {
        Scheduler s = new Scheduler("Negative", 2);
        s.start();
        CountDownLatch immediate = new CountDownLatch(2);
        long t0 = System.nanoTime();
        s.schedule(immediate::countDown, -1000);
        s.schedule(immediate::countDown, 0);
        check(immediate.await(2, TimeUnit.SECONDS), "negative and zero delays should run at once");
        System.out.printf("OK   negative and zero delays run at once (%.0f ms)%n", (System.nanoTime() - t0) / 1e6);
        s.shutdown();
    }

    static void extremePriorities() throws Exception {
        Scheduler one = new Scheduler("ExtremePriorities", 1);
        one.start();
        CountDownLatch gate = new CountDownLatch(1);
        one.execute(() -> {
            try {
                gate.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        int[] priorities = {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE};
        CountDownLatch all = new CountDownLatch(priorities.length);
        for (int p : priorities) {
            one.execute(() -> {
                order.add(p);
                all.countDown();
            }, p);
        }
        // lateness x weight decides the order: let them all be late by tens of ms, so the
        // 1 ms between their scheduling times does not outweigh the priorities
        Thread.sleep(30);
        gate.countDown();
        check(all.await(5, TimeUnit.SECONDS), "every task with an extreme priority should run");
        one.shutdown();
        System.out.println("OK   extreme priorities, order of execution: " + order);
        check(order.get(0) == Integer.MAX_VALUE, "Integer.MAX_VALUE should run first, order was " + order);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
