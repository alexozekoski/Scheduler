package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Performance of adding and canceling tasks with many tasks waiting (the
 * "global timeouts" pattern). Measures {@code schedule()} and
 * {@link Task#cancel()} (in random order) with 10,000 and 100,000 pending
 * tasks and prints the cost per operation.
 * <p>
 * The queue is a tree, so the cost per operation must grow only
 * logarithmically: going from 10,000 to 100,000 tasks may make each operation
 * a little slower, never ~10 times slower as a list would. Absolute limits are
 * generous so the test does not depend on the machine.
 */
public class QueuePerformanceTest {

    public static void main(String[] args) throws Exception {
        measure(20_000, false); // warm-up (JIT)
        double[] small = measure(10_000, true);
        double[] large = measure(100_000, true);

        double addRatio = large[0] / small[0];
        double cancelRatio = large[1] / small[1];
        System.out.printf("cost growth from 10k to 100k pending tasks: add x%.2f, cancel x%.2f (a list would be ~x10)%n", addRatio, cancelRatio);
        check(large[0] < 50 && large[1] < 50, String.format("with 100k pending tasks, add and cancel should cost microseconds, got %.1f / %.1f us", large[0], large[1]));
        check(addRatio < 4 && cancelRatio < 4, String.format("cost per operation should grow ~logarithmically, grew x%.1f (add) and x%.1f (cancel)", addRatio, cancelRatio));
        System.out.println("PASS");
    }

    /**
     * @return {microseconds per add, microseconds per cancel}
     */
    private static double[] measure(int n, boolean print) throws Exception {
        Scheduler s = new Scheduler("Perf", 2);
        s.start();
        Random random = new Random(n);
        List<Task> tasks = new ArrayList<>(n);
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            tasks.add(s.schedule(() -> { }, 3_600_000 + random.nextInt(600_000))); // timeouts due in ~1 h
        }
        long t1 = System.nanoTime();
        check(s.getTasksSize() == n, "all " + n + " tasks should be pending, found " + s.getTasksSize());
        Collections.shuffle(tasks, random);
        long t2 = System.nanoTime();
        for (Task t : tasks) {
            t.cancel();
        }
        long t3 = System.nanoTime();
        check(s.getTasksSize() == 0, "all tasks should be canceled, " + s.getTasksSize() + " left");
        s.shutdown();
        double add = (t1 - t0) / 1000.0 / n;
        double cancel = (t3 - t2) / 1000.0 / n;
        if (print) {
            System.out.printf("%,8d pending: add %,7.1f ms total (%.2f us each) | cancel in random order %,7.1f ms total (%.2f us each)%n",
                    n, (t1 - t0) / 1e6, add, (t3 - t2) / 1e6, cancel);
        }
        return new double[]{add, cancel};
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
