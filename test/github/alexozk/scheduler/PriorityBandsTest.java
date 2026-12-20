package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Due tasks are grouped in bands of 1% of the priority weight instead of one
 * group per priority value (see {@code TaskQueue}):
 * <ul>
 * <li>the band function: priorities up to 0 share band 0, priorities 0 to 28
 * each have their own band (their weights differ by more than 1%), bands never
 * go down as the priority grows, two priorities whose weights differ by 1% or
 * more are never in the same band, and {@code Integer.MAX_VALUE} is in band
 * 312;</li>
 * <li>tasks due at the same moment still run strictly by priority, with 300
 * random priorities over the whole {@code int} range (many of them sharing a
 * band);</li>
 * <li>inside a band, the task that became due first runs first.</li>
 * </ul>
 */
public class PriorityBandsTest {

    public static void main(String[] args) throws Exception {
        bandFunction();
        equalDueRunsByPriority();
        earlierDueFirstInsideABand();
        System.out.println("PASS");
    }

    static void bandFunction() {
        check(TaskQueue.bandOf(Integer.MIN_VALUE) == 0 && TaskQueue.bandOf(-1) == 0 && TaskQueue.bandOf(0) == 0,
                "priorities up to 0 should be in band 0");
        for (int p = 1; p <= 28; p++) {
            check(TaskQueue.bandOf(p) > TaskQueue.bandOf(p - 1), "priorities " + (p - 1) + " and " + p + " should be in different bands");
        }
        check(TaskQueue.bandOf(Integer.MAX_VALUE) == 312, "Integer.MAX_VALUE should be in band 312, got " + TaskQueue.bandOf(Integer.MAX_VALUE));
        Random r = new Random(1);
        int checked = 0;
        for (int i = 0; i < 200_000; i++) {
            int a = r.nextInt(Integer.MAX_VALUE);
            int b = i % 2 == 0 ? a + 1 + r.nextInt(1000) : r.nextInt(Integer.MAX_VALUE);
            if (b < 0) {
                continue;
            }
            int lo = Math.min(a, b);
            int hi = Math.max(a, b);
            check(TaskQueue.bandOf(lo) <= TaskQueue.bandOf(hi), "bands must not go down: " + lo + " -> " + hi);
            if (Task.priorityWeight(hi) >= Task.priorityWeight(lo) * 1.01) {
                check(TaskQueue.bandOf(lo) != TaskQueue.bandOf(hi), "weights 1% apart must be in different bands: " + lo + ", " + hi);
                checked++;
            }
        }
        System.out.println("OK   band function: 0..28 exact, never decreasing, 1% apart always split (" + checked + " pairs), MAX in band 312");
    }

    static void equalDueRunsByPriority() throws Exception {
        Scheduler s = new Scheduler("Bands", 1);
        s.start();
        CountDownLatch gate = new CountDownLatch(1);
        s.execute(() -> {
            try {
                gate.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        Random r = new Random(7);
        int n = 300;
        List<Integer> priorities = new ArrayList<>();
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch all = new CountDownLatch(n);
        long due = TimeSource.now() + 50;
        for (int i = 0; i < n; i++) {
            int p = i % 10 == 0 ? -r.nextInt(1000) : r.nextInt(Integer.MAX_VALUE);
            priorities.add(p);
            Task t = s.createUnscheduledTask(self -> {
                order.add(p);
                all.countDown();
            }, 0, 0, p);
            t.schedule();
            t.setDelay(due - t.getStart()); // every task due at the same millisecond
        }
        Thread.sleep(150); // all due and late by the same amount
        gate.countDown();
        check(all.await(10, TimeUnit.SECONDS), "every task should run");
        s.shutdown();
        List<Integer> expected = new ArrayList<>(priorities);
        expected.sort(Collections.reverseOrder());
        int bands = (int) priorities.stream().map(TaskQueue::bandOf).distinct().count();
        System.out.printf("OK   %d tasks due at the same moment, %d distinct bands: ran strictly by priority: %b%n", n, bands, order.equals(expected));
        check(order.equals(expected), "tasks due at the same moment should run by priority");
    }

    static void earlierDueFirstInsideABand() throws Exception {
        int low = 100_000;
        int high = 100_050;
        check(TaskQueue.bandOf(low) == TaskQueue.bandOf(high), low + " and " + high + " should share a band");
        Scheduler s = new Scheduler("SameBand", 1);
        s.start();
        CountDownLatch gate = new CountDownLatch(1);
        s.execute(() -> {
            try {
                gate.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch both = new CountDownLatch(2);
        long now = TimeSource.now();
        Task earlier = s.createUnscheduledTask(self -> {
            order.add(low);
            both.countDown();
        }, 0, 0, low);
        Task later = s.createUnscheduledTask(self -> {
            order.add(high);
            both.countDown();
        }, 0, 0, high);
        earlier.schedule();
        later.schedule();
        earlier.setDelay(now + 20 - earlier.getStart());
        later.setDelay(now + 40 - later.getStart());
        Thread.sleep(100);
        gate.countDown();
        check(both.await(5, TimeUnit.SECONDS), "both tasks should run");
        s.shutdown();
        System.out.println("OK   inside a band the task due first runs first: " + order);
        check(order.get(0) == low, "the task due first should run first inside its band");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
