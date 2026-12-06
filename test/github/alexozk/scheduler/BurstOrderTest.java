package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/**
 * Order inside a large backlog of due tasks: 30,000 tasks with priorities 0 to
 * 4 queue up behind a blocked single executor, then run.
 * <ul>
 * <li>within the same priority, tasks run in the order they were scheduled
 * (the earliest due is always the most urgent of its priority);</li>
 * <li>a higher priority is served first on average;</li>
 * <li>no task is lost or run twice.</li>
 * </ul>
 */
public class BurstOrderTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("BurstOrder", 1);
        s.start();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        s.execute(() -> {
            blocked.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        blocked.await();

        int n = 30_000;
        Random random = new Random(11);
        List<int[]> order = new CopyOnWriteArrayList<>(); // {sequence, priority}
        List<Task> tasks = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final int sequence = i;
            final int priority = random.nextInt(5);
            tasks.add(s.execute("b" + i, () -> {
                order.add(new int[]{sequence, priority});
            }, priority));
        }
        Thread.sleep(100);
        release.countDown();
        for (Task t : tasks) {
            t.get(30_000);
        }
        s.shutdown();

        check(order.size() == n, "every task should run exactly once: " + order.size() + "/" + n);
        int[] lastSequence = {-1, -1, -1, -1, -1};
        long[] positionSum = new long[5];
        int[] count = new int[5];
        for (int pos = 0; pos < order.size(); pos++) {
            int[] run = order.get(pos);
            int p = run[1];
            check(run[0] > lastSequence[p], "priority " + p + ": task " + run[0] + " ran after task " + lastSequence[p] + " (scheduling order broken)");
            lastSequence[p] = run[0];
            positionSum[p] += pos;
            count[p]++;
        }
        StringBuilder avg = new StringBuilder();
        double previous = -1;
        for (int p = 4; p >= 0; p--) {
            double mean = positionSum[p] / (double) count[p];
            avg.append(String.format(" p%d=%.0f", p, mean));
            check(previous < 0 || mean > previous, "higher priorities should run earlier on average:" + avg);
            previous = mean;
        }
        System.out.println("average run position by priority:" + avg);
        System.out.println("OK   30,000 queued tasks: scheduling order kept within each priority, higher priorities first on average");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
