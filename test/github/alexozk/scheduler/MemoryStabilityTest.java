package github.alexozk.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Memory stays bounded under heavy use: 300,000 timeouts added and canceled,
 * 100 interval tasks re-inserted tens of thousands of times, a burst of
 * 100,000 tasks, a completed-task log of 1,000 snapshots filled many times
 * over, and 20 cycles of dynamic growth and shrink. Afterwards the queue is
 * empty and, after garbage collection, the heap is back near where it started
 * (nothing is retained by canceled or finished tasks).
 */
public class MemoryStabilityTest {

    public static void main(String[] args) throws Exception {
        long baseline = usedHeapAfterGc();
        Scheduler s = new Scheduler("Memory", 2, 1000);
        s.setDynamic(true);
        s.setDynamicIdleTimeout(20);
        s.start();

        for (int round = 0; round < 3; round++) {
            List<Task> timeouts = new ArrayList<>(100_000);
            for (int i = 0; i < 100_000; i++) {
                timeouts.add(s.schedule(() -> { }, 3_600_000 + i));
            }
            for (Task t : timeouts) {
                t.cancel();
            }
        }
        check(s.getTasksSize() == 0, "the queue should be empty after canceling every timeout, has " + s.getTasksSize());

        List<Task> intervals = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            intervals.add(s.scheduleAtInterval(() -> { }, 0, 1));
        }
        Thread.sleep(2000);
        long reinsertions = 0;
        for (Task t : intervals) {
            reinsertions += t.getExecutions();
            t.cancel();
        }

        List<Task> burst = new ArrayList<>(100_000);
        for (int i = 0; i < 100_000; i++) {
            burst.add(s.execute(() -> { }));
        }
        for (Task t : burst) {
            t.get(30_000);
        }
        burst.clear();

        for (int cycle = 0; cycle < 20; cycle++) {
            CountDownLatch release = new CountDownLatch(1);
            List<Task> blockers = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                blockers.add(s.execute(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            Thread.sleep(20);
            release.countDown();
            for (Task t : blockers) {
                t.get(3000);
            }
            Thread.sleep(60);
        }
        Thread.sleep(300);
        long during = usedHeapAfterGc();
        int logged = s.toJson().getAsJsonArray("tasks_completed").size();
        check(s.getTasksSize() == 0, "the queue should be empty at the end, has " + s.getTasksSize());
        check(logged == 1000, "the completed-task log should hold exactly its size (1000), holds " + logged);
        s.shutdown();
        long after = usedHeapAfterGc();

        System.out.printf("heap: baseline %.1f MB, after the workload (scheduler alive, log full) %.1f MB, after shutdown %.1f MB "
                + "| %,d interval re-insertions, %,d tasks completed, %d temporary executors started%n",
                baseline / 1e6, during / 1e6, after / 1e6, reinsertions, s.getTotalTasksCompleted(), s.getTemporaryExecutorsStarted());
        check(during - baseline < 40_000_000, String.format("memory grew by %.1f MB while the scheduler was alive (only a 1000-entry log should remain)", (during - baseline) / 1e6));
        check(after - baseline < 25_000_000, String.format("memory grew by %.1f MB after shutdown", (after - baseline) / 1e6));
        System.out.println("PASS");
    }

    /**
     * {@return used heap in bytes after a few garbage collections}
     */
    private static long usedHeapAfterGc() throws InterruptedException {
        Runtime rt = Runtime.getRuntime();
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            System.gc();
            Thread.sleep(100);
            best = Math.min(best, rt.totalMemory() - rt.freeMemory());
        }
        return best;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
