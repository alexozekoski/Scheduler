package github.alexozk.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A task that ends with its thread's interrupt status set must not pass it on
 * to the next task that runs on the same executor. Restoring the interrupt
 * status ({@code catch (InterruptedException e) { Thread.currentThread().interrupt(); }})
 * is the usual Java practice, so this happens in normal code.
 * <p>
 * If the status leaks, the next task starts "interrupted": its first
 * {@code sleep}, {@code wait}, {@code get()} or blocking I/O call fails at once
 * with {@link InterruptedException}, although nobody interrupted it. The
 * executor's own wait clears the status only when there is no task ready, so
 * the leak shows when tasks are queued back to back.
 * <p>
 * Checked in every configuration: 500 pairs where the first task sets the
 * interrupt status and the second one, already due, checks it and sleeps 1 ms.
 */
public class InterruptStatusLeakTest {

    public static void main(String[] args) throws Exception {
        int totalLeaks = 0;
        for (String config : TestConfigs.ALL) {
            totalLeaks += run(config, 500);
        }
        check(totalLeaks == 0, totalLeaks + " tasks started with the interrupt status of the previous task on the same executor");
        System.out.println("PASS");
    }

    static int run(String config, int pairs) throws Exception {
        Scheduler s = TestConfigs.create(config, "InterruptLeak");
        AtomicInteger startedInterrupted = new AtomicInteger();
        AtomicInteger sleepFailed = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        // one task blocks every executor, so the pairs queue up and run back to back
        int executors = Math.max(1, s.getExecutors().length);
        CountDownLatch gate = new CountDownLatch(1);
        for (int i = 0; i < executors; i++) {
            s.execute(() -> {
                try {
                    gate.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        Thread.sleep(50);
        for (int i = 0; i < pairs; i++) {
            s.execute(() -> {
                try {
                    throw new InterruptedException("simulated: the task was interrupted while waiting");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt(); // restore the status, as usual
                }
            }, 1);
            s.execute(() -> {
                if (Thread.currentThread().isInterrupted()) {
                    startedInterrupted.incrementAndGet();
                }
                try {
                    Thread.sleep(1);
                } catch (InterruptedException ex) {
                    sleepFailed.incrementAndGet();
                }
                checked.incrementAndGet();
            }, 0);
        }
        gate.countDown();
        long deadline = System.currentTimeMillis() + 30_000;
        while (checked.get() < pairs && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        System.out.printf("%-21s %d tasks ran after a task that restored its interrupt status: %d started interrupted,"
                + " %d had sleep(1) fail with InterruptedException%n", config, checked.get(), startedInterrupted.get(), sleepFailed.get());
        s.shutdown();
        return startedInterrupted.get();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
