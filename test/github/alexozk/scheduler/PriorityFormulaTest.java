package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/**
 * The ordering formula end to end: eight overdue tasks with different lateness
 * and priority run in the order given by
 * {@code lateness x (1 + ln(1 + priority))}. The values are chosen so that
 * neighbors differ by at least 8%, well above the timing noise.
 */
public class PriorityFormulaTest {

    /**
     * {lateness in ms, priority}
     */
    static final int[][] CASES = {
        {700, 4}, {1000, 1}, {1500, 0}, {320, 20}, {1200, 0}, {500, 2}, {250, 8}, {120, 50}
    };

    public static void main(String[] args) throws Exception {
        Scheduler s = new Scheduler("Formula", 1);
        s.start();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        s.execute("blocker", () -> {
            blocked.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        blocked.await();

        List<String> order = new CopyOnWriteArrayList<>();
        long releaseAt = TimeSource.now() + 2000;
        List<String> expected = new ArrayList<>();
        List<double[]> urgency = new ArrayList<>();
        for (int i = 0; i < CASES.length; i++) {
            int lateness = CASES[i][0];
            int priority = CASES[i][1];
            String name = "late" + lateness + "-p" + priority;
            Task t = s.schedule(name, () -> {
                order.add(name);
            }, 60_000, priority);
            t.setDelay(releaseAt - lateness - t.getStart()); // due exactly 'lateness' ms before the release
            urgency.add(new double[]{lateness * (1 + Math.log1p(priority)), i});
        }
        urgency.sort(Comparator.comparingDouble((double[] u) -> -u[0]));
        StringBuilder table = new StringBuilder();
        for (double[] u : urgency) {
            int[] c = CASES[(int) u[1]];
            expected.add("late" + c[0] + "-p" + c[1]);
            table.append(String.format("%n  %-14s urgency %6.0f", "late" + c[0] + "-p" + c[1], u[0]));
        }

        long wait = releaseAt - TimeSource.now();
        Thread.sleep(Math.max(0, wait));
        release.countDown();
        Thread.sleep(500);
        s.shutdown();

        System.out.println("expected order by formula:" + table);
        System.out.println("actual order: " + order);
        check(order.equals(expected), "tasks should run in the order of lateness x (1 + ln(1 + priority))");
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
