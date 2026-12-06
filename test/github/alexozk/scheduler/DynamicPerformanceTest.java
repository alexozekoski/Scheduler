package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Cost of the dynamic mode:
 * <ul>
 * <li>the check that decides whether to add an executor must not slow down
 * scheduling: adding and canceling 100,000 timeouts costs about the same with
 * dynamic on and off;</li>
 * <li>adding an executor (starting a thread) is measured: growing from 1 to 64
 * executors for a burst of 64 blocking tasks;</li>
 * <li>a second burst within the idle timeout reuses the executors and starts
 * no new thread.</li>
 * </ul>
 */
public class DynamicPerformanceTest {

    public static void main(String[] args) throws Exception {
        measureTimeouts(false, 20_000); // warm-up
        measureTimeouts(true, 20_000);
        double off = measureTimeouts(false, 100_000);
        double on = measureTimeouts(true, 100_000);
        System.out.printf("100k timeouts add+cancel: dynamic off %.2f us/op, dynamic on %.2f us/op%n", off, on);
        check(on < off * 2 + 1, String.format("the dynamic check should not slow scheduling down: %.2f vs %.2f us/op", on, off));
        System.out.println("OK   the dynamic check does not slow down scheduling");

        Scheduler s = new Scheduler("GrowCost");
        s.setDynamic(true);
        s.start();
        CountDownLatch allRunning = new CountDownLatch(64);
        CountDownLatch release = new CountDownLatch(1);
        List<Task> tasks = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int i = 0; i < 64; i++) {
            tasks.add(s.execute(() -> {
                allRunning.countDown();
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        allRunning.await();
        long grow = System.nanoTime() - t0;
        release.countDown();
        for (Task t : tasks) {
            t.get(5000);
        }
        Thread[] first = s.getExecutors();
        System.out.printf("growing from 1 to %d executors for 64 blocking tasks: %.1f ms (%.0f us per executor added)%n",
                first.length, grow / 1e6, grow / 1e3 / 63);
        check(first.length >= 64 && first.length <= 65, "64 executors (+1 free) expected, got " + first.length);
        check(grow / 1e6 < 5000, "growing to 64 executors took far too long: " + grow / 1e6 + " ms");

        CountDownLatch again = new CountDownLatch(64);
        CountDownLatch release2 = new CountDownLatch(1);
        tasks.clear();
        for (int i = 0; i < 64; i++) {
            tasks.add(s.execute(() -> {
                again.countDown();
                try {
                    release2.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        again.await();
        Thread[] second = s.getExecutors();
        release2.countDown();
        for (Task t : tasks) {
            t.get(5000);
        }
        int reused = 0;
        for (Thread a : second) {
            for (Thread b : first) {
                if (a == b) {
                    reused++;
                }
            }
        }
        check(second.length == first.length && reused == first.length, "a second burst within the idle timeout should reuse the "
                + first.length + " threads, reused " + reused + " of " + second.length);
        System.out.println("OK   a second burst within the idle timeout reused all " + reused + " threads (no new thread started)");
        s.shutdown();
        System.out.println("PASS");
    }

    /**
     * @return microseconds per add+cancel with 'n' timeouts pending
     */
    private static double measureTimeouts(boolean dynamic, int n) throws Exception {
        Scheduler s = new Scheduler("Timeouts");
        s.setDynamic(dynamic);
        s.start();
        List<Task> tasks = new ArrayList<>(n);
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            tasks.add(s.schedule(() -> { }, 3_600_000 + i));
        }
        for (Task t : tasks) {
            t.cancel();
        }
        long elapsed = System.nanoTime() - t0;
        check(s.getExecutors().length == 1, "timeouts due later must not add executors, found " + s.getExecutors().length);
        s.shutdown();
        return elapsed / 1000.0 / n;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
