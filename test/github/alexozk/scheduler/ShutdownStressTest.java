package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shutdown under load:
 * <ul>
 * <li>{@code setShutdownOnCompleteAllTasks(true)} with 1 to 4 executors never
 * hangs, and every one-shot task runs before the automatic shutdown;</li>
 * <li>a manual {@link Scheduler#shutdown()} releases every thread waiting in
 * {@link Task#get()}.</li>
 * </ul>
 */
public class ShutdownStressTest {

    public static void main(String[] args) throws Exception {
        int fails = 0;
        for (int i = 0; i < 60; i++) {
            int executors = 1 + (i % 4);
            Scheduler s = new Scheduler("AutoSD-" + i, executors);
            s.setShutdownOnCompleteAllTasks(true);
            AtomicInteger done = new AtomicInteger();
            int n = 50 + (i * 7) % 100;
            for (int k = 0; k < n; k++) {
                s.schedule((Runnable) () -> done.incrementAndGet(), (k * 13) % 40);
            }
            s.start();
            long deadline = System.currentTimeMillis() + 5000;
            while (!s.isShutdown() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            Thread joiner = new Thread(() -> {
                try {
                    s.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            joiner.start();
            joiner.join(5000);
            if (!s.isShutdown() || joiner.isAlive() || done.get() != n) {
                fails++;
                System.out.println("FAIL auto shutdown iteration=" + i + " executors=" + executors + " isShutdown=" + s.isShutdown()
                        + " threadsStuck=" + joiner.isAlive() + " executed=" + done.get() + "/" + n);
            }
        }
        System.out.println((fails == 0 ? "OK   " : "FAIL ") + "automatic shutdown: 60 runs with 1-4 executors");

        int manualFails = 0;
        for (int i = 0; i < 30; i++) {
            Scheduler s = new Scheduler("ManualSD-" + i, 1 + (i % 3));
            s.start();
            List<Task> tasks = new ArrayList<>();
            for (int k = 0; k < 20; k++) {
                tasks.add(s.schedule(() -> { }, 60_000));
                tasks.add(s.scheduleAtInterval(() -> { }, 5, 5));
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
            Thread.sleep(30);
            Thread shutdown = new Thread(s::shutdown);
            shutdown.start();
            shutdown.join(5000);
            int stuck = 0;
            for (Thread w : waiters) {
                w.join(2000);
                if (w.isAlive()) {
                    stuck++;
                }
            }
            if (shutdown.isAlive() || stuck > 0) {
                manualFails++;
                System.out.println("FAIL manual shutdown iteration=" + i + " shutdownHung=" + shutdown.isAlive() + " get()Stuck=" + stuck);
            }
        }
        System.out.println((manualFails == 0 ? "OK   " : "FAIL ") + "manual shutdown releases get(): 30 runs");
        fails += manualFails;
        System.out.println(fails == 0 ? "PASS" : fails + " run(s) failed");
        // exit explicitly: a failed run may leave threads behind
        System.exit(fails == 0 ? 0 : 1);
    }
}
