package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scheduling the same task again: from its own {@code onFinally}, after it was
 * canceled, and the error when it is already scheduled.
 */
public class TaskRescheduleTest {

    public static void main(String[] args) throws Exception {
        Scheduler scheduler = new Scheduler("Reschedule");
        scheduler.start();

        // 1) a one-shot task that schedules itself again from onFinally, 5 times
        AtomicInteger runs = new AtomicInteger();
        Task task = scheduler.createUnscheduledTask("self", () -> {
            runs.incrementAndGet();
        }, 100);
        task.onFinally(() -> {
            if (runs.get() < 5) {
                task.schedule();
            }
        });
        long t0 = System.currentTimeMillis();
        task.schedule();
        long deadline = t0 + 3000;
        while (runs.get() < 5 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        long elapsed = System.currentTimeMillis() - t0;
        Thread.sleep(300);
        System.out.println("rescheduled from onFinally: runs=" + runs + " in " + elapsed + " ms");
        check(runs.get() == 5, "the task should run exactly 5 times, got " + runs);
        check(elapsed >= 450 && elapsed < 1500, "each run should wait its 100 ms delay; 5 runs took " + elapsed + " ms");
        check(task.isCompleted() && !task.isScheduled(), "after the last run the task should be completed and not scheduled");
        check(task.toJson().get("executions").getAsLong() == 5, "toJson() should report 5 executions");

        // 2) scheduling a task that is already scheduled is rejected
        Task waiting = scheduler.schedule("waiting", () -> { }, 10_000);
        try {
            waiting.schedule();
            throw new AssertionError("schedule() on an already scheduled task should throw IllegalStateException");
        } catch (IllegalStateException expected) {
            System.out.println("schedule() twice: " + expected.getMessage());
        }

        // 3) a canceled task can be scheduled again and runs
        check(waiting.cancel(), "cancel() should succeed on a waiting task");
        check(waiting.isCanceled() && !waiting.isScheduled(), "a canceled task should not be scheduled");
        waiting.setDelay(50);
        waiting.schedule();
        waiting.get(2000);
        check(waiting.isCompleted() && !waiting.isCanceled(), "the rescheduled task should run and complete");

        scheduler.shutdown();
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
