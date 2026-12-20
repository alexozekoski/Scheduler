package github.alexozk.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Throughput of short tasks when the scheduler has many executors, most of
 * them busy with long tasks: the situation the dynamic mode is made for (many
 * tasks blocking at once, new work still arriving).
 * <p>
 * Dispatching looks at the executors one by one (to find a free one, to check
 * whether one is free, to count them), so each task costs more as the pool
 * grows. The test blocks 0, 100, 300 and 1,000 executors of a dynamic
 * scheduler, then sends 100,000 tiny tasks, and does the same with 4, 100 and
 * 300 fixed executors. A documented limitation (see "Known limitations" in
 * the README): the test reports the cost and fails only if a task is lost.
 */
public class ManyExecutorsPerformanceTest {

    public static void main(String[] args) throws Exception {
        int n = 100_000;
        double base = 0;
        double worst = 0;
        int worstBlocked = 0;
        for (int blocked : new int[]{0, 100, 300, 1000}) {
            Scheduler d = new Scheduler("ManyDynamic", 1);
            d.setDynamic(true);
            d.start();
            CountDownLatch release = new CountDownLatch(1);
            for (int i = 0; i < blocked; i++) {
                d.execute(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            long wait = System.currentTimeMillis();
            while (d.getExecutors().length < blocked + 1 && System.currentTimeMillis() - wait < 30_000) {
                Thread.sleep(10);
            }
            burst(d, 10_000); // warm-up
            double ms = burst(d, n);
            System.out.printf("dynamic, %4d executors blocked (%4d in all): %,d tiny tasks in %5.0f ms (%.1f us per task)%n",
                    blocked, d.getExecutors().length, n, ms, ms * 1000 / n);
            if (blocked == 0) {
                base = ms;
            } else if (ms > worst) {
                worst = ms;
                worstBlocked = blocked;
            }
            release.countDown();
            d.shutdown();
        }
        for (int executors : new int[]{4, 100, 300}) {
            Scheduler f = new Scheduler("ManyFixed", executors);
            f.start();
            burst(f, 10_000);
            double ms = burst(f, n);
            System.out.printf("fixed, %3d executors: %,d tiny tasks in %5.0f ms (%.1f us per task)%n", executors, n, ms, ms * 1000 / n);
            f.shutdown();
        }
        if (worst > base * 4 + 300) {
            // documented limitation: reported, not a failure
            System.out.println("LIMITATION (documented): with " + worstBlocked + " executors blocked, each short task costs "
                    + String.format("%.0f", worst / base) + " times more (" + (int) worst + " ms instead of " + (int) base
                    + " ms for " + n + " tasks): dispatching looks at every executor");
        }
        System.out.println("PASS");
    }

    static double burst(Scheduler s, int n) throws Exception {
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            s.execute(() -> {
                done.incrementAndGet();
            });
        }
        while (done.get() < n && System.nanoTime() - t0 < 120_000_000_000L) {
            Thread.sleep(1);
        }
        check(done.get() == n, "only " + done.get() + " of " + n + " tasks ran");
        return (System.nanoTime() - t0) / 1e6;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
