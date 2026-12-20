package github.alexozk.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cost of a backlog of due tasks when their priorities are spread over many
 * values. The queue keeps one group of due tasks per priority value and, to
 * pick the next task, compares the first task of every group, so the cost of
 * each pick grows with the number of distinct priorities waiting. With few
 * values (0 to 10, as in the other tests) this does not show; with a wide
 * range (for example a priority taken from an id, a timestamp or a score) the
 * drain becomes quadratic.
 * <p>
 * The test drains 10,000 due tasks behind a blocked executor with 1, 10, 1,000
 * and 10,000 distinct priorities and fails if many distinct priorities make
 * the drain more than 5 times slower than a single priority (plus 300 ms of
 * margin).
 */
public class PriorityRangePerformanceTest {

    public static void main(String[] args) throws Exception {
        int n = 10_000;
        drain(n, 1); // warm-up
        double single = drain(n, 1);
        double ten = drain(n, 10);
        double thousand = drain(n, 1000);
        double all = drain(n, n);
        System.out.printf("%,d due tasks: 1 priority %.0f ms, 10 priorities %.0f ms, 1,000 priorities %.0f ms, %,d priorities %.0f ms%n",
                n, single, ten, thousand, n, all);
        System.out.printf("cost per task with %,d distinct priorities: %.1f us (1 priority: %.1f us), %.0f times slower%n",
                n, all * 1000 / n, single * 1000 / n, all / single);
        check(ten <= single * 5 + 300, "10 distinct priorities make the drain " + (int) (ten / single) + " times slower");
        check(thousand <= single * 5 + 300, "1,000 distinct priorities make the drain " + (int) (thousand / single)
                + " times slower (" + (int) thousand + " ms instead of " + (int) single + " ms): picking the next task"
                + " compares every priority group");
        check(all <= single * 5 + 300, n + " distinct priorities make the drain " + (int) (all / single) + " times slower ("
                + (int) all + " ms instead of " + (int) single + " ms): picking the next task compares every priority group");
        System.out.println("PASS");
    }

    static double drain(int n, int distinct) throws Exception {
        Scheduler s = new Scheduler("Priorities", 1);
        s.start();
        CountDownLatch gate = new CountDownLatch(1);
        s.execute(() -> {
            try {
                gate.await(); // keeps the only executor busy while the backlog builds up
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        AtomicInteger done = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            s.execute(() -> {
                done.incrementAndGet();
            }, i % distinct);
        }
        long t0 = System.nanoTime();
        gate.countDown();
        while (done.get() < n && System.nanoTime() - t0 < 120_000_000_000L) {
            Thread.sleep(1);
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        check(done.get() == n, "only " + done.get() + " of " + n + " tasks ran");
        s.shutdown();
        return ms;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
