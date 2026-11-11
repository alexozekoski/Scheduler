package github.alexozk.scheduler;

/**
 * Repeats the scenario of the original bug: scheduling an interval task right
 * while an executor is switching tasks. No task may be lost.
 * <p>
 * Every task should run within 80 ms. One that does not is given 3 more
 * seconds: if it runs, it was only late (a pause of the machine) and is
 * reported but does not fail the test; if it never runs, it was lost.
 * <p>
 * Usage: {@code java github.alexozk.scheduler.LostOnSwapStressTest [iterations]}
 * (default 300).
 */
public class LostOnSwapStressTest {

    public static void main(String[] args) throws Exception {
        int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        int lost = 0;
        int late = 0;
        long worstLate = 0;
        for (int i = 0; i < iterations; i++) {
            int executors = 1 + (i % 3);
            Scheduler s = new Scheduler("Swap-" + i, executors);
            s.start();
            Task[] tasks = new Task[4];
            long[] scheduledAt = new long[tasks.length];
            for (int k = 0; k < tasks.length; k++) {
                long until = System.nanoTime() + (long) (Math.random() * 300_000);
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
                scheduledAt[k] = System.currentTimeMillis();
                tasks[k] = s.scheduleAtInterval("T" + k, () -> { }, 0, 10);
            }
            Thread.sleep(80);
            for (int k = 0; k < tasks.length; k++) {
                Task t = tasks[k];
                if (t.getExecutions() > 0) {
                    continue;
                }
                // not run within 80 ms: wait longer to tell a task that is only late (the
                // machine paused: GC, antivirus, timer resolution) from one that is really lost
                long deadline = System.currentTimeMillis() + 3000;
                while (t.getExecutions() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(5);
                }
                long delay = System.currentTimeMillis() - scheduledAt[k];
                if (t.getExecutions() == 0) {
                    lost++;
                    System.out.println("FAIL lost in iteration " + i + " (executors=" + executors + "): " + t.toJson());
                    System.out.println("FAIL scheduler state: " + s.toJson());
                } else {
                    late++;
                    worstLate = Math.max(worstLate, delay);
                    System.out.println("late in iteration " + i + ": " + t + " first ran after ~" + delay + " ms (not lost)");
                }
            }
            s.shutdown();
        }
        System.out.println("iterations=" + iterations + " lost tasks=" + lost + " late tasks=" + late
                + (late > 0 ? " (worst ~" + worstLate + " ms)" : ""));
        if (lost > 0) {
            throw new AssertionError(lost + " interval task(s) never ran");
        }
        System.out.println("PASS");
    }
}
