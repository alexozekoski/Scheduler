package github.alexozk.scheduler;

/**
 * A thread blocked in {@link Task#get()} on a task that has not run yet must be
 * released when the scheduler is shut down from inside another task, and the
 * waiting task must end up canceled.
 */
public class ShutdownReleasesGetTest {

    public static void main(String[] args) throws Exception {
        Scheduler scheduler = new Scheduler("ShutdownGet");
        Task stopper = scheduler.schedule("stopper", () -> {
            scheduler.shutdown();
        }, 300);
        scheduler.start();

        Task waiting = scheduler.createUnscheduledTask(() -> {
            System.out.println("this task should never run");
        }, 5000);
        waiting.schedule();

        long t0 = System.currentTimeMillis();
        waiting.get(4000);
        long waited = System.currentTimeMillis() - t0;
        System.out.println("get() returned after " + waited + " ms");

        check(waited < 2000, "get() should return right after the shutdown (~300 ms), waited " + waited + " ms");
        check(waiting.isCanceled(), "the waiting task should be canceled by the shutdown");
        check(!waiting.isCompleted() && waiting.getExecutions() == 0, "the waiting task must not run");
        check(stopper.isCompleted(), "the task that called shutdown() should complete");
        check(scheduler.isShutdown(), "the scheduler should be shut down");
        scheduler.join(2000);
        System.out.println("PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
