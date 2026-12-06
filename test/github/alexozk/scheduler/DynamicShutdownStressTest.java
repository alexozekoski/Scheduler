package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shutdown of dynamic schedulers under stress:
 * <ul>
 * <li>{@code shutdown()} called from another thread at a random moment, while
 * the pool is growing for a burst, never hangs, stops every executor
 * (temporary ones included) and releases every thread waiting in
 * {@code get()};</li>
 * <li>{@code setShutdownOnCompleteAllTasks(true)} with dynamic growth runs every
 * task and then shuts down cleanly.</li>
 * </ul>
 */
public class DynamicShutdownStressTest {

    public static void main(String[] args) throws Exception {
        Scheduler.SHOW_WARNINGS = false;
        int fails = 0;
        for (int i = 0; i < 40; i++) {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            Scheduler s = new Scheduler("DynSD-" + i, 1 + i % 2);
            s.setDynamic(true);
            s.setMaxExecutor(r.nextBoolean() ? -1 : 2 + r.nextInt(10));
            s.setDynamicIdleTimeout(r.nextInt(100));
            s.start();
            List<Task> tasks = new ArrayList<>();
            for (int k = 0; k < 30; k++) {
                tasks.add(s.execute(() -> sleep(ThreadLocalRandom.current().nextInt(20))));
                tasks.add(s.schedule(() -> { }, 60_000));
            }
            List<Thread> waiters = new ArrayList<>();
            for (Task t : tasks) {
                Thread w = new Thread(() -> {
                    try {
                        t.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                w.start();
                waiters.add(w);
            }
            Thread.sleep(r.nextInt(30));
            Thread stopper = new Thread(s::shutdown);
            stopper.start();
            stopper.join(5000);
            int stuck = 0;
            for (Thread w : waiters) {
                w.join(2000);
                if (w.isAlive()) {
                    stuck++;
                }
            }
            int alive = 0;
            for (Thread t : s.getExecutors()) {
                if (t.isAlive()) {
                    alive++;
                }
            }
            if (stopper.isAlive() || stuck > 0 || alive > 0) {
                fails++;
                System.out.println("FAIL iteration " + i + ": shutdown hung=" + stopper.isAlive() + " get() stuck=" + stuck + " executors alive=" + alive);
            }
        }
        System.out.println((fails == 0 ? "OK   " : "FAIL ") + "shutdown during growth: 40 runs");

        int autoFails = 0;
        for (int i = 0; i < 20; i++) {
            Scheduler s = new Scheduler("DynAuto-" + i);
            s.setDynamic(true);
            s.setDynamicIdleTimeout(20);
            s.setShutdownOnCompleteAllTasks(true);
            AtomicInteger done = new AtomicInteger();
            int n = 100 + i * 10;
            for (int k = 0; k < n; k++) {
                s.schedule((Runnable) () -> {
                    sleep(ThreadLocalRandom.current().nextInt(3));
                    done.incrementAndGet();
                }, k % 30);
            }
            s.start();
            long deadline = System.currentTimeMillis() + 5000;
            while (!s.isShutdown() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            s.join(3000);
            int alive = 0;
            for (Thread t : s.getExecutors()) {
                if (t.isAlive()) {
                    alive++;
                }
            }
            if (!s.isShutdown() || done.get() != n || alive > 0) {
                autoFails++;
                System.out.println("FAIL auto shutdown " + i + ": isShutdown=" + s.isShutdown() + " executed=" + done.get() + "/" + n + " alive=" + alive);
            }
        }
        System.out.println((autoFails == 0 ? "OK   " : "FAIL ") + "automatic shutdown with dynamic growth: 20 runs");
        fails += autoFails;
        System.out.println(fails == 0 ? "PASS" : fails + " run(s) failed");
        System.exit(fails == 0 ? 0 : 1);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
