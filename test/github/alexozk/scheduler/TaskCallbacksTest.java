package github.alexozk.scheduler;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link Task#onCatch(TaskException)} and {@link Task#onFinally(Runnable)}.
 * <ul>
 * <li>an interval task that always throws calls onCatch and onFinally on every
 * run and keeps running until canceled;</li>
 * <li>canceling it with {@code setShutdownOnCompleteAllTasks(true)} makes the
 * scheduler shut itself down;</li>
 * <li>callbacks registered after a task completed run immediately.</li>
 * </ul>
 */
public class TaskCallbacksTest {

    public static void main(String[] args) throws Exception {
        intervalErrorsAndCancel();
        callbacksAfterCompletion();
        System.out.println("PASS");
    }

    static void intervalErrorsAndCancel() throws Exception {
        Scheduler s = new Scheduler("Callbacks", 1);
        s.start();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger catches = new AtomicInteger();
        AtomicInteger finallies = new AtomicInteger();
        AtomicReference<Exception> lastError = new AtomicReference<>();

        // create, attach the callbacks, then schedule, so no run can happen before them
        Task t = s.createUnscheduledTask(() -> {
            runs.incrementAndGet();
            System.out.println(10 / zero());
        }, 100, 100).onCatch((Exception ex) -> {
            catches.incrementAndGet();
            lastError.set(ex);
        }).onFinally(() -> {
            finallies.incrementAndGet();
        });
        t.schedule();

        s.schedule("cancel", () -> {
            t.cancel();
        }, 650);
        s.setShutdownOnCompleteAllTasks(true);

        long deadline = System.currentTimeMillis() + 3000;
        while (!s.isShutdown() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        s.join(2000);

        System.out.println("runs=" + runs + " onCatch=" + catches + " onFinally=" + finallies + " error=" + lastError.get());
        check(runs.get() >= 4, "the interval task should have run ~6 times, got " + runs);
        check(catches.get() == runs.get(), "onCatch should run once per failed run: runs=" + runs + " onCatch=" + catches);
        check(finallies.get() == runs.get(), "onFinally should run once per run: runs=" + runs + " onFinally=" + finallies);
        check(lastError.get() instanceof ArithmeticException, "onCatch should receive the ArithmeticException, got " + lastError.get());
        check(t.getError() instanceof ArithmeticException, "getError() should return the last exception, got " + t.getError());
        check(t.isCanceled(), "the task should be canceled");
        check(s.isShutdown(), "the scheduler should shut down after the last task was canceled");
    }

    static void callbacksAfterCompletion() throws Exception {
        Scheduler s = new Scheduler("Late callbacks", 1);
        s.start();
        Task failing = s.execute((Runnable) () -> {
            throw new IllegalStateException("boom");
        }).onCatch(ex -> { });
        failing.get();

        AtomicReference<Exception> lateCatch = new AtomicReference<>();
        AtomicInteger lateFinally = new AtomicInteger();
        failing.onCatch(lateCatch::set);
        failing.onFinally(lateFinally::incrementAndGet);
        s.shutdown();

        check(failing.isCompleted(), "the one-shot task should be completed");
        check(lateCatch.get() instanceof IllegalStateException, "onCatch registered after completion should run at once, got " + lateCatch.get());
        check(lateFinally.get() == 1, "onFinally registered after completion should run at once, ran " + lateFinally + " times");
    }

    private static int zero() {
        return 0;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
