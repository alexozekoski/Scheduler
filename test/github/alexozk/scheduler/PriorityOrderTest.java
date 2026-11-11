package github.alexozk.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/**
 * Execution order on a single executor. The order weighs how late each task is
 * by its priority: {@code lateness x (1 + ln(1 + priority))}.
 * <ul>
 * <li>tasks due at the same moment run by priority; equal priorities run in
 * scheduling order;</li>
 * <li>a low-priority task that has waited much longer runs before a
 * high-priority task that just became due (no starvation);</li>
 * <li>a task that is due runs before a higher-priority task that is not due
 * yet;</li>
 * <li>with one executor, tasks never run at the same time.</li>
 * </ul>
 * Due times are set with {@link Task#setDelay(long)} relative to
 * {@link Task#getStart()}, so they are exact to the millisecond even when the
 * machine is slow.
 */
public class PriorityOrderTest {

    public static void main(String[] args) throws Exception {
        sameDueTimeByPriority();
        longerWaitBeatsPriority();
        dueBeforeNotDue();
        System.out.println("PASS");
    }

    static void sameDueTimeByPriority() throws Exception {
        Scheduler s = new Scheduler("Priority", 1);
        s.start();
        CountDownLatch release = block(s);
        List<String> order = new CopyOnWriteArrayList<>();
        int[] concurrent = {0, 0};
        long due = System.currentTimeMillis() + 300;
        String[] names = {"p1", "p5", "zeroA", "p3", "zeroB", "p10"};
        int[] priorities = {1, 5, 0, 3, 0, 10};
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            Task t = s.schedule(name, () -> {
                synchronized (concurrent) {
                    concurrent[0]++;
                    concurrent[1] = Math.max(concurrent[1], concurrent[0]);
                }
                order.add(name);
                sleep(5);
                synchronized (concurrent) {
                    concurrent[0]--;
                }
            }, 60_000, priorities[i]);
            t.setDelay(due - t.getStart()); // every task is due at exactly the same millisecond
        }
        sleepUntil(due + 200);
        release.countDown();
        Thread.sleep(400);
        s.shutdown();

        System.out.println("same due time: order=" + order);
        check(order.equals(List.of("p10", "p5", "p3", "p1", "zeroA", "zeroB")),
                "tasks due together should run by priority, then in scheduling order: " + order);
        check(concurrent[1] == 1, "with one executor, tasks must not run at the same time (max " + concurrent[1] + ")");
        System.out.println("OK   tasks due together run by priority, ties in scheduling order");
    }

    static void longerWaitBeatsPriority() throws Exception {
        Scheduler s = new Scheduler("Aging", 1);
        s.start();
        CountDownLatch release = block(s);
        List<String> order = new CopyOnWriteArrayList<>();
        long now = System.currentTimeMillis();
        Task old = s.schedule("old-low", () -> {
            order.add("old-low");
        }, 60_000, 0);
        Task fresh = s.schedule("fresh-high", () -> {
            order.add("fresh-high");
        }, 60_000, 5);
        old.setDelay(now + 100 - old.getStart());       // due at now + 100
        fresh.setDelay(now + 1000 - fresh.getStart());  // due at now + 1000
        sleepUntil(now + 1100);
        release.countDown();
        Thread.sleep(300);
        s.shutdown();

        // at release: old-low is 1000 ms late x 1.0 = 1000; fresh-high is 100 ms late x 2.79 = 279
        check(order.equals(List.of("old-low", "fresh-high")),
                "a task that waited 1000 ms should beat a priority-5 task that waited 100 ms: " + order);
        System.out.println("OK   a long-waiting low-priority task runs before a fresh high-priority one");
    }

    static void dueBeforeNotDue() throws Exception {
        Scheduler s = new Scheduler("DueFirst", 1);
        s.start();
        CountDownLatch release = block(s);
        List<String> order = new CopyOnWriteArrayList<>();
        // block bodies: "() -> order.add(...)" returns a value and would pick the blocking Callable overload
        s.schedule("urgent-but-later", () -> {
            order.add("urgent-but-later");
        }, 400, 100);
        s.schedule("normal-now", () -> {
            order.add("normal-now");
        }, 0, 0);
        Thread.sleep(100);
        release.countDown();
        Thread.sleep(600);
        s.shutdown();

        check(order.equals(List.of("normal-now", "urgent-but-later")),
                "a due task should run before a higher-priority task that is not due yet: " + order);
        System.out.println("OK   a due task runs before a not-yet-due higher-priority task");
    }

    /**
     * Keeps the only executor busy until the returned latch is released.
     */
    private static CountDownLatch block(Scheduler s) throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        s.execute("blocker", () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        started.await();
        return release;
    }

    private static void sleepUntil(long time) {
        long wait = time - System.currentTimeMillis();
        if (wait > 0) {
            sleep(wait);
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
