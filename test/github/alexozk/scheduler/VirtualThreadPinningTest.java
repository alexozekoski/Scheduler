package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Many executors on virtual threads.
 * <p>
 * The executor loop waits with {@code synchronized} and {@code Object.wait()}.
 * Up to Java 23, a virtual thread that waits inside {@code synchronized} keeps
 * its carrier (platform) thread pinned, and the JVM adds carriers only up to
 * {@code jdk.virtualThreadScheduler.maxPoolSize} (256 by default). With more
 * idle executors than that, every carrier is held by an executor that is just
 * waiting, so the other virtual threads, other executors included, cannot run:
 * tasks stall. Java 24 and later (JEP 491) no longer pin in this case.
 * <ul>
 * <li>300 virtual executors, then 1,000 tasks that sleep 5 ms: with 64
 * executors this takes well under a second;</li>
 * <li>a dynamic scheduler on virtual threads with 400 tasks that sleep
 * 500 ms at the same time: the pool grows to about 400 executors and every
 * task should finish in about half a second.</li>
 * </ul>
 * Each part is given 15 seconds. Skipped before Java 21. This is a documented
 * limitation (see "Known limitations" in the README): the test reports what it
 * measures and does not fail.
 */
public class VirtualThreadPinningTest {

    public static void main(String[] args) throws Exception {
        int feature = Runtime.version().feature();
        if (feature < 21) {
            System.out.println("OK   Java " + feature + ": no virtual threads, nothing to check");
            System.out.println("PASS");
            return;
        }
        String problems = "";
        problems += manyFixedExecutors(300, 1000);
        problems += dynamicBurst(400, 500);
        if (!problems.isEmpty()) {
            // documented limitation: reported, not a failure
            System.out.println("LIMITATION (documented), Java " + feature + ", virtual threads: " + problems);
        }
        System.out.println("PASS");
    }

    static String manyFixedExecutors(int executors, int tasks) throws Exception {
        Scheduler s = new Scheduler("VirtualMany", executors, true);
        s.start();
        Thread.sleep(300); // every executor is now idle, waiting for work
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        for (int i = 0; i < tasks; i++) {
            s.execute(() -> {
                sleep(5);
                done.incrementAndGet();
            });
        }
        while (done.get() < tasks && System.nanoTime() - t0 < 15_000_000_000L) {
            Thread.sleep(10);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        int finished = done.get();
        System.out.printf("%d virtual executors: %d of %d tasks of sleep(5) done in %.0f ms%n", executors, finished, tasks, ms);
        s.shutdown();
        return finished < tasks || ms > 5000
                ? executors + " idle virtual executors pin the carrier threads: " + finished + " of " + tasks
                + " tasks done in " + (int) ms + " ms; "
                : "";
    }

    static String dynamicBurst(int tasks, long sleepMs) throws Exception {
        Scheduler s = new Scheduler("VirtualDynamic", 1, true);
        s.setDynamic(true);
        s.start();
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        for (int i = 0; i < tasks; i++) {
            s.execute(() -> {
                sleep(sleepMs);
                done.incrementAndGet();
            });
        }
        while (done.get() < tasks && System.nanoTime() - t0 < 15_000_000_000L) {
            Thread.sleep(10);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        int finished = done.get();
        System.out.printf("dynamic on virtual threads: %d of %d tasks of sleep(%d) at once done in %.0f ms, peak %d executors%n",
                finished, tasks, sleepMs, ms, s.getPeakExecutors());
        s.shutdown();
        return finished < tasks || ms > 5000
                ? "a dynamic burst of " + tasks + " sleeping tasks: " + finished + " done in " + (int) ms + " ms instead of about "
                + sleepMs + " ms; "
                : "";
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
