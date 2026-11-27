package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Scheduling latency: the time between when a task is due and when it starts,
 * for 300 one-shot tasks with random delays on two executors.
 * <p>
 * The strict property is that no task ever starts early. The test also
 * reports the average, median, p99 and maximum latency, and fails only on
 * values that are clearly broken, so it does not depend on the machine's
 * speed.
 */
public class SchedulingLatencyTest {

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Latency", 2);
        s.start();
        Random random = new Random(42);
        int n = 300;
        long[] late = new long[n];
        boolean[] ran = new boolean[n];
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int index = i;
            long delay = random.nextInt(1500);
            Task[] self = new Task[1];
            self[0] = s.createUnscheduledTask("t" + i, () -> {
                late[index] = TimeSource.now() - (self[0].getStart() + delay);
                ran[index] = true;
            }, delay);
            self[0].schedule();
            tasks.add(self[0]);
            if (i % 20 == 0) {
                Thread.sleep(random.nextInt(20));
            }
        }
        for (Task t : tasks) {
            t.get(5000);
        }
        s.shutdown();

        List<Long> values = new ArrayList<>();
        long early = 0;
        for (int i = 0; i < n; i++) {
            check(ran[i], "task t" + i + " never ran");
            values.add(late[i]);
            if (late[i] < 0) {
                early++;
            }
        }
        Collections.sort(values);
        double avg = values.stream().mapToLong(Long::longValue).average().orElse(0);
        long p50 = values.get(n / 2);
        long p99 = values.get((int) (n * 0.99) - 1);
        long max = values.get(n - 1);
        System.out.printf("latency of %d tasks: min %d ms, avg %.1f ms, p50 %d ms, p99 %d ms, max %d ms%n", n, values.get(0), avg, p50, p99, max);

        check(early == 0, early + " task(s) started before they were due (min latency " + values.get(0) + " ms)");
        check(p99 < 200, "p99 latency is too high: " + p99 + " ms");
        check(max < 1000, "max latency is too high: " + max + " ms");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
