package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Throughput of tiny tasks submitted with {@code execute()}: bursts of 10,000
 * and 100,000 tasks due at once, on 1 executor, 4 executors and a dynamic
 * scheduler, plus four threads submitting at the same time.
 * <p>
 * Tasks due at once all wait in the queue's ready area, so this guards against
 * a queue whose cost grows with the number of waiting tasks (a burst of 50,000
 * tasks once took about a minute). The cost per task must stay roughly flat
 * from 10,000 to 100,000 tasks; absolute limits are generous so the test does
 * not depend on the machine.
 */
public class ThroughputTest {

    public static void main(String[] args) throws Exception {
        burst(new Scheduler("Warmup", 2), 50_000); // JIT warm-up

        double small = perTaskMicros("1 executor", new Scheduler("One", 1), 10_000);
        double large = perTaskMicros("1 executor", new Scheduler("One", 1), 100_000);
        perTaskMicros("4 executors", new Scheduler("Four", 4), 100_000);
        Scheduler dynamic = new Scheduler("Dynamic");
        dynamic.setDynamic(true);
        dynamic.setMaxExecutor(8);
        perTaskMicros("dynamic (max 8)", dynamic, 100_000);
        check(large < small * 4 + 2, String.format("cost per task should stay ~flat from 10k to 100k tasks: %.2f -> %.2f us", small, large));
        check(large < 50, String.format("100k tiny tasks should cost microseconds each, got %.2f us", large));
        System.out.printf("OK   cost per task from 10k to 100k: %.2f -> %.2f us (x%.2f)%n", small, large, large / small);

        Scheduler shared = new Scheduler("Producers", 4);
        shared.start();
        AtomicInteger done = new AtomicInteger();
        int perProducer = 50_000;
        List<Thread> producers = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int p = 0; p < 4; p++) {
            Thread t = new Thread(() -> {
                for (int i = 0; i < perProducer; i++) {
                    shared.execute(() -> {
                        done.incrementAndGet();
                    });
                }
            });
            producers.add(t);
            t.start();
        }
        for (Thread t : producers) {
            t.join();
        }
        long deadline = System.currentTimeMillis() + 30_000;
        while (done.get() < 4 * perProducer && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        shared.shutdown();
        System.out.printf("4 producer threads, 200,000 tasks on 4 executors: %,d ms (%,.0f tasks/s)%n", ms, 200_000 * 1000.0 / Math.max(1, ms));
        check(done.get() == 200_000, "every task should run exactly once, ran " + done.get());
        System.out.println("OK   concurrent producers: all 200,000 tasks ran");
        System.out.println("PASS");
    }

    /**
     * @return microseconds per task for a burst of {@code n} tiny tasks
     */
    private static double perTaskMicros(String label, Scheduler s, int n) throws Exception {
        long nanos = burst(s, n);
        double perTask = nanos / 1000.0 / n;
        System.out.printf("%-16s %,7d tasks due at once: %,6d ms (%,9.0f tasks/s, %.2f us each)%n",
                label, n, nanos / 1_000_000, n * 1e9 / nanos, perTask);
        return perTask;
    }

    /**
     * Submits {@code n} tiny tasks at once, waits for all of them and shuts the
     * scheduler down.
     *
     * @return elapsed nanoseconds
     */
    private static long burst(Scheduler s, int n) throws Exception {
        s.start();
        AtomicInteger done = new AtomicInteger();
        List<Task> tasks = new ArrayList<>(n);
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            tasks.add(s.execute(() -> {
                done.incrementAndGet();
            }));
        }
        for (Task t : tasks) {
            t.get(60_000);
        }
        long elapsed = System.nanoTime() - t0;
        s.shutdown();
        check(done.get() == n, "every task should run exactly once: " + done.get() + "/" + n);
        return elapsed;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
